package dev.hansholz.beamover.localsend

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.crypto.Hex
import dev.hansholz.beamover.files.FileLostException
import dev.hansholz.beamover.files.FileSource
import dev.hansholz.beamover.files.OpenedFile
import dev.hansholz.beamover.files.OutgoingFiles
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSocket
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

/** Over real TLS on the loopback interface, with JDK TLS standing in for Conscrypt. */
class LocalSendLoopbackTest {
    private val serverIdentity = identities.first
    private val clientIdentity = identities.second
    private lateinit var scope: CoroutineScope
    private lateinit var host: TestHost
    private lateinit var desk: ReceiveDesk
    private lateinit var server: LsServer
    private lateinit var peer: LocalSendPeer
    private val clientTls = LsTls(clientIdentity)
    private val clientInfo = DeviceInfo.local("Client", "Test", DeviceType.MOBILE, clientIdentity.fingerprint, LocalSend.DEFAULT_PORT, https = true)

    @BeforeTest
    fun start() {
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        host = TestHost()
        val tls = LsTls(serverIdentity)
        val listener = tls.serverSocket(InetAddress.getLoopbackAddress(), 0)
        desk = ReceiveDesk(DeviceInfo.local("Server", "Test", DeviceType.DESKTOP, serverIdentity.fingerprint, listener.localPort, https = true), host)
        host.desk = desk
        server = LsServer(listener, tls, desk, host, scope)
        peer = LocalSendPeer(serverIdentity.fingerprint, "Server", null, DeviceType.DESKTOP, "127.0.0.1", server.port, true, "2.2", true, 0)
    }

    @AfterTest
    fun stop() {
        server.close()
        scope.cancel()
    }

    private fun connect(expected: String? = serverIdentity.fingerprint, timeout: Int = 5_000) =
        clientTls.connect("127.0.0.1", server.port, true, expected, timeout, SocketFactory.getDefault(), null)

    private fun sender(listener: SendListener = TestListener()) = LsSend(clientInfo, peer, { connect(timeout = it) }, listener)

    @Test
    fun textArrivesWithTheClientCertificateAsIdentity() = runBlocking {
        val outcome = withTimeout(10_000.milliseconds) { sender().text("Hallo von BeamOver") }
        assertEquals(SendOutcome.Delivered, outcome)
        val text = host.texts.single()
        assertEquals("Hallo von BeamOver", text.text)
        assertTrue(text.verified)
        assertEquals(clientIdentity.fingerprint, text.senderFingerprint)
    }

    @Test
    fun acceptedFilesAreStoredCompletely() = runBlocking<Unit> {
        val first = ByteArray(700_000) { (it * 31).toByte() }
        val second = "zweite Datei".encodeToByteArray()
        val files = listOf(
            SendFile(FileDto("a", "ordner/eins.bin", first.size.toLong(), "application/octet-stream")) { first.inputStream() },
            SendFile(FileDto("b", "zwei.txt", second.size.toLong(), "text/plain")) { second.inputStream() },
        )
        val listener = TestListener()
        val outcome = withTimeout(10_000.milliseconds) { sender(listener).files { files } }
        assertEquals(SendOutcome.Delivered, outcome)
        val end = withTimeout(5_000.milliseconds) { host.ended.await() }
        assertEquals(SessionEndReason.FINISHED, end.reason)
        assertTrue(end.missing.isEmpty())
        assertContentEquals(first, host.stored.getValue("ordner/eins.bin").toByteArray())
        assertContentEquals(second, host.stored.getValue("zwei.txt").toByteArray())
        assertEquals(listOf("ordner/eins.bin", "zwei.txt"), host.saved.sorted())
        assertEquals(first.size.toLong() + second.size, listener.lastProgress)
        assertNotNull(listener.session)
    }

    private fun offerOf(files: Int, nameLength: Int = 5) = LocalSendSender.fileOffer(
        clientInfo, List(files) { FileDto("$it", "$it".padEnd(nameLength, 'x'), 0, "text/plain") },
    )

    private fun prepare(body: ByteArray): HttpResult = connect().use { it.exchange(LocalSendSender.prepareUploadRequest(peer, body, null)) }

    @Test
    fun onlyOneLargeOfferIsHeldInMemory() = runBlocking {
        val large = offerOf(files = 3_000, nameLength = 500)
        assertTrue(large.size > LocalSendReceiver.LARGE_BODY_BYTES)
        val request = LocalSendSender.prepareUploadRequest(peer, large, null)
        withTimeout(20_000.milliseconds) {
            val first = connect()
            first.output.write(request, 0, request.size / 2)
            first.output.flush()
            delay(300.milliseconds)
            assertEquals(409, runInterruptible(Dispatchers.IO) { prepare(large) }.status)
            host.answer = false
            assertEquals(403, runInterruptible(Dispatchers.IO) { prepare(offerOf(files = 10)) }.status, "small ones are not held up")
            first.close()
            delay(300.milliseconds)
            assertEquals(403, runInterruptible(Dispatchers.IO) { prepare(large) }.status)
            assertEquals(403, runInterruptible(Dispatchers.IO) { prepare(large) }.status, "free again after each")
        }
    }

    @Test
    fun anOfferWithTooManyFilesIsReported() = runBlocking {
        val body = offerOf(files = LocalSendReceiver.MAX_FILES + 1)
        assertEquals(400, withTimeout(20_000.milliseconds) { runInterruptible(Dispatchers.IO) { prepare(body) } }.status)
        val offer = host.oversized.single()
        assertEquals(LocalSendReceiver.MAX_FILES + 1, offer.fileCount)
        assertTrue(offer.verified)
        assertEquals(0, host.offers.get())
    }

    @Test
    fun anAnswerForManyFilesIsRead() = runBlocking {
        val files = List(12_000) { SendFile(FileDto("a-rather-long-id-of-a-file-$it", "$it.txt", 0, "text/plain")) { byteArrayOf().inputStream() } }
        host.answer = true
        val response = withTimeout(20_000.milliseconds) {
            runInterruptible(Dispatchers.IO) {
                connect().use { it.exchange(LocalSendSender.prepareUploadRequest(peer, LocalSendSender.fileOffer(clientInfo, files.map(SendFile::dto)), null), maxBody = LocalSendSender.maxPrepareResponseBytes(files.size)) }
            }
        }
        assertEquals(200, response.status)
        assertTrue(response.body.size > 1024 * 1024 / 2, "${response.body.size}")
    }

    @Test
    fun turnedAwayTextIsDeclined() = runBlocking {
        host.takeTexts = false
        assertEquals(SendOutcome.Declined, withTimeout(10_000.milliseconds) { sender().text("Hallo") })
        assertTrue(host.texts.isEmpty())
    }

    @Test
    fun declinedOfferEndsTheSend() = runBlocking {
        host.answer = false
        val file = SendFile(FileDto("a", "x.bin", 3, "application/octet-stream")) { byteArrayOf(1, 2, 3).inputStream() }
        assertEquals(SendOutcome.Declined, withTimeout(10_000.milliseconds) { sender().files { listOf(file) } })
    }

    @Test
    fun offerThatDoesNotFitSaysSo() = runBlocking {
        host.noSpace = true
        val file = SendFile(FileDto("a", "x.bin", 3, "application/octet-stream")) { byteArrayOf(1, 2, 3).inputStream() }
        val outcome = withTimeout(10_000.milliseconds) { sender().files { listOf(file) } }
        assertEquals(SendOutcome.Failed(Texts.text(FailureCode.NO_SPACE)), outcome)
        assertEquals(0, host.opened.get())
    }

    @Test
    fun pinIsAskedAgainAfterAWrongOne() = runBlocking {
        desk.pin = "1234"
        val listener = TestListener(pins = mutableListOf("0000", "1234"))
        assertEquals(SendOutcome.Delivered, withTimeout(10_000.milliseconds) { sender(listener).text("geheim") })
        assertEquals(listOf(false, true), listener.pinAsked)
    }

    @Test
    fun wrongChecksumIsRetriedThenGivenUp() = runBlocking {
        val content = byteArrayOf(9, 8, 7)
        val file = SendFile(FileDto("a", "x.bin", 3, "application/octet-stream", "00".repeat(32), null, null)) { content.inputStream() }
        val outcome = withTimeout(10_000.milliseconds) { sender().files { listOf(file) } }
        assertTrue(outcome is SendOutcome.Failed, "outcome $outcome")
        val end = withTimeout(5_000.milliseconds) { host.ended.await() }
        assertEquals(listOf("x.bin"), end.missing.map { it.fileName })
        assertTrue(host.discarded.get() >= LocalSendReceiver.MAX_UPLOAD_ATTEMPTS)
    }

    private suspend fun sendChecked(listener: SendListener, vararg entries: OutgoingFiles.Entry) = OutgoingFiles(entries.toList()).use { outgoing ->
        withTimeout(10_000.milliseconds) {
            sender(listener).files {
                outgoing.check().mapIndexed { i, file -> SendFile(FileDto("$i", file.name, file.size, "application/octet-stream"), file.open) }
            }
        }
    }

    @Test
    fun unreadableFileIsNeverOffered() = runBlocking {
        val good = OutgoingFiles.Entry("gut.bin", null) { OpenedFile(byteArrayOf(1).inputStream(), 1) }
        val lost = OutgoingFiles.Entry("weg.bin", null) { throw SecurityException("Permission Denial") }
        val error = assertFailsWith<FileLostException> { sendChecked(TestListener(), good, lost) }
        assertEquals(listOf("weg.bin"), error.fileNames)
        assertEquals(0, host.offers.get(), "the other user is not asked")
        assertEquals(0, host.opened.get())
    }

    @Test
    fun fileThatFailsOnItsFirstReadLeavesNothingAtTheReceiver() = runBlocking {
        val listener = TestListener()
        val broken = object : InputStream() { override fun read(): Int = throw IOException("EIO") }
        val file = SendFile(FileDto("a", "x.bin", 3, "application/octet-stream")) { broken }
        assertFailsWith<IOException> { withTimeout(10_000.milliseconds) { sender(listener).files { listOf(file) } } }
        assertEquals(0, host.opened.get(), "no head without bytes, so no empty file")
        connect().use { it.exchange(LocalSendSender.cancelRequest(peer, assertNotNull(listener.session))) }
        assertEquals(SessionEndReason.CANCELLED_BY_SENDER, withTimeout(5_000.milliseconds) { host.ended.await() }.reason)
    }

    @Test
    fun realSizesAreOfferedAndEmptyFilesArrive() = runBlocking {
        val content = ByteArray(300_000) { it.toByte() }
        val real = OutgoingFiles.Entry("echt.bin", null, FileSource({ OpenedFile(content.inputStream(), content.size.toLong()) }, statedSize = 5)::open)
        val empty = OutgoingFiles.Entry("leer.txt", null) { OpenedFile(ByteArray(0).inputStream(), 0) }
        assertEquals(SendOutcome.Delivered, sendChecked(TestListener(), real, empty))
        assertContentEquals(content, host.stored.getValue("echt.bin").toByteArray())
        assertEquals(0, host.stored.getValue("leer.txt").size())
    }

    @Test
    fun offerWaitsForTheFilesWhileTheConnectionIsUp() = runBlocking {
        val connected = CompletableDeferred<Unit>()
        val send = LsSend(clientInfo, peer, { timeout -> connect(timeout = timeout).also { connected.complete(Unit) } }, TestListener())
        val outcome = withTimeout(10_000.milliseconds) {
            send.files {
                connected.await() // would never come if connecting waited for the files
                listOf(SendFile(FileDto("a", "x.bin", 1, "application/octet-stream")) { byteArrayOf(1).inputStream() })
            }
        }
        assertEquals(SendOutcome.Delivered, outcome)
    }

    @Test
    fun longTextIsUploadedWhenTheReceiverWantsIt() = runBlocking {
        val text = "Grüße ".repeat(5_000)
        assertEquals(SendOutcome.Delivered, withTimeout(10_000.milliseconds) { sender().text(text) })
        assertTrue(host.texts.isEmpty(), "it was an offer, not a message")
        assertEquals(text, host.stored.values.single().toString("UTF-8"))
        assertEquals(SessionEndReason.FINISHED, withTimeout(5_000.milliseconds) { host.ended.await() }.reason)
    }

    @Test
    fun tokenForAShortTextIsHonouredToo() = runBlocking {
        scriptedReceiver { request, body ->
            val offered = LocalSendWire.decodePrepareUploadRequest(body)
            if (LocalSendReceiver.route(request.method, request.path) == LocalSendRoute.PREPARE_UPLOAD) {
                HttpReply.json(200, LocalSendWire.encodePrepareUploadResponse(PrepareUploadResponse("s", offered!!.files.mapValues { "t" })))
            } else {
                HttpReply.empty(200)
            }
        }.use { receiver ->
            assertEquals(SendOutcome.Delivered, withTimeout(10_000.milliseconds) { receiver.sender().text("kurz") })
            assertEquals(listOf(LocalSend.PATH_PREPARE_UPLOAD, LocalSend.PATH_UPLOAD), receiver.requests.map { it.first.path })
            assertEquals("kurz", receiver.requests.last().second.decodeToString())
        }
    }

    @Test
    fun refusedLongTextIsNotCalledDelivered() = runBlocking {
        scriptedReceiver { _, _ -> HttpReply.empty(204) }.use { receiver ->
            assertEquals(SendOutcome.NothingAccepted, withTimeout(10_000.milliseconds) { receiver.sender().text("x".repeat(20_000)) })
            assertEquals(SendOutcome.Delivered, withTimeout(10_000.milliseconds) { receiver.sender().text("x") })
        }
    }

    @Test
    fun uploadConnectionThatIsDroppedIsTriedAgain() = runBlocking {
        var connections = 0
        val send = LsSend(clientInfo, peer, { timeout ->
            connections++
            if (connections in 2..3) throw IOException("Connection reset") // the offer gets through, two uploads do not
            connect(timeout = timeout)
        }, TestListener())
        val file = SendFile(FileDto("a", "x.bin", 3, "application/octet-stream")) { byteArrayOf(1, 2, 3).inputStream() }
        assertEquals(SendOutcome.Delivered, withTimeout(10_000.milliseconds) { send.files { listOf(file) } })
        assertEquals(4, connections)
    }

    @Test
    fun sessionIsKnownWhenTheCancelMeetsTheAnswer() = runBlocking {
        val listener = TestListener()
        val file = SendFile(FileDto("a", "x.bin", 3, "application/octet-stream")) { byteArrayOf(1, 2, 3).inputStream() }
        val job = scope.launch(start = CoroutineStart.LAZY) { sender(listener).files { listOf(file) } }
        listener.onAnswered = { job.cancel() } // just when the answer was read
        job.start()
        withTimeout(10_000.milliseconds) { job.join() }
        assertEquals(desk.locked { activeSessionId }, assertNotNull(listener.session), "so the receiver can be told")
        assertEquals(0, host.opened.get())
    }

    @Test
    fun oversizedRequestsAreAnsweredBeforeTheConnectionCloses() = runBlocking {
        fun post(target: String, size: Int) = HttpCodec.request("POST", "127.0.0.1", server.port, target, HttpCodec.JSON, ByteArray(size), keepAlive = false)
        assertEquals(413, connect().use { it.exchange(post(LocalSend.PATH_REGISTER, LocalSendReceiver.MAX_SMALL_BODY_BYTES + 1)) }.status)
        assertEquals(400, connect().use { it.exchange(post(LocalSend.PATH_REGISTER, LocalSendReceiver.MAX_SMALL_BODY_BYTES)) }.status, "just malformed")
        assertEquals(413, connect().use { it.exchange(post(LocalSend.PATH_PREPARE_UPLOAD, LocalSendReceiver.MAX_OFFER_BODY_BYTES + 1)) }.status)
        // Chunked, so that the size only shows while it arrives.
        val chunked = HttpCodec.requestHead("POST", "127.0.0.1", server.port, LocalSend.PATH_REGISTER, HttpCodec.JSON, HttpCodec.CHUNKED_LENGTH, keepAlive = false) +
            HttpCodec.chunk(ByteArray(200_000)) + HttpCodec.lastChunk()
        assertEquals(413, connect().use { it.exchange(chunked) }.status)
        val head = "GET ${LocalSend.PATH_INFO} HTTP/1.1\r\nX: ${"x".repeat(200_000)}\r\n\r\n".encodeToByteArray()
        assertEquals(431, connect().use { it.exchange(head, "GET") }.status)
    }

    @Test
    fun failedAcceptsDoNotEndTheServer() = runBlocking {
        val tls = LsTls(serverIdentity)
        val errors = ArrayDeque(listOf("Connection reset", "accept failed: EMFILE (Too many open files)", "Software caused connection abort"))
        val real = tls.serverSocket(InetAddress.getLoopbackAddress(), 0)
        val flaky = object : ServerSocket() {
            override fun accept(): Socket = errors.removeFirstOrNull()?.let { throw SocketException(it) } ?: real.accept()
            override fun isClosed() = real.isClosed
            override fun getLocalPort() = real.localPort
            override fun close() = real.close()
        }
        val failures = AtomicInteger()
        val second = LsServer(flaky, tls, desk, host, scope) { failures.incrementAndGet() }
        val info = HttpCodec.request("GET", "127.0.0.1", second.port, LocalSend.PATH_INFO, null, ByteArray(0), keepAlive = false)
        val reply = clientTls.connect("127.0.0.1", second.port, true, serverIdentity.fingerprint, 5_000, SocketFactory.getDefault(), null).use { it.exchange(info, "GET") }
        assertEquals(200, reply.status)
        second.close()
        delay(100.milliseconds)
        assertEquals(0, failures.get(), "closing it is no failure")
        assertTrue(!second.failed)
    }

    @Test
    fun brokenListenerIsReportedOnce() = runBlocking {
        val failed = CompletableDeferred<LsServer>()
        val calls = AtomicInteger()
        val dead = object : ServerSocket() {
            override fun accept(): Socket = throw SocketException("Invalid argument").also { calls.incrementAndGet() }
        }
        lateinit var second: LsServer
        second = LsServer(dead, null, desk, host, scope) { failed.complete(second) }
        assertTrue(withTimeout(15_000.milliseconds) { failed.await() }.failed)
        val attempts = calls.get()
        delay(1_200.milliseconds)
        assertEquals(attempts, calls.get(), "it stopped trying")
    }

    private fun files(count: Int, size: (Int) -> Int) = List(count) { i ->
        val bytes = Random.nextBytes(size(i))
        SendFile(FileDto("id$i", "$i.bin", bytes.size.toLong(), "application/octet-stream", sha256(bytes), null, null)) { bytes.inputStream() } to bytes
    }

    private fun sha256(bytes: ByteArray) = Hex.lower(MessageDigest.getInstance("SHA-256").digest(bytes))

    @Test
    fun smallFilesGoSideBySideAndLargeOnesAlone() = runBlocking {
        val files = files(40) { if (it == 20) 5_000_003 else 1 + it * 100 }
        host.commitMs = 20
        val listener = TestListener()
        assertEquals(SendOutcome.Delivered, withTimeout(30_000.milliseconds) { sender(listener).files { files.map { it.first } } })
        for ((file, bytes) in files) assertContentEquals(bytes, host.stored.getValue(file.dto.fileName).toByteArray(), file.dto.fileName)
        assertEquals(3, host.mostOpen.get())
        assertTrue(listener.steps.zipWithNext().all { (a, b) -> a <= b }, "progress never goes back")
        assertEquals(files.sumOf { it.second.size.toLong() }, listener.lastProgress)
        assertEquals(SessionEndReason.FINISHED, withTimeout(5_000.milliseconds) { host.ended.await() }.reason)
    }

    private fun receiver(upload: (running: Int, input: HttpIn, head: HttpRequestHead) -> HttpReply?) = object : AutoCloseable {
        private val tls = LsTls(serverIdentity)
        private val listener = tls.serverSocket(InetAddress.getLoopbackAddress(), 0)
        private val running = AtomicInteger()
        val saved = CopyOnWriteArrayList<String>()
        private val serving = scope.launch {
            while (true) {
                val socket = listener.accept()
                launch {
                    socket.use {
                        tls.handshakeAccepted(socket as SSLSocket)
                        val input = HttpIn(socket.getInputStream())
                        val head = input.head()!!.request()!!
                        val reply = if (LocalSendReceiver.route(head.method, head.path) == LocalSendRoute.UPLOAD) {
                            try { upload(running.incrementAndGet(), input, head) } finally { running.decrementAndGet() }
                        } else {
                            val offer = LocalSendWire.decodePrepareUploadRequest(input.collect(HttpBodyDecoder(HttpBody.ofRequest(head)), 1 shl 20))!!
                            HttpReply.json(200, LocalSendWire.encodePrepareUploadResponse(PrepareUploadResponse("s", offer.files.mapValues { "t" })))
                        }
                        if (reply?.status == 200 && head.query["fileId"] != null) saved += head.query.getValue("fileId")
                        if (reply != null) socket.getOutputStream().write(HttpCodec.response(reply, keepAlive = false))
                    }
                }
            }
        }

        suspend fun send(files: List<SendFile>, stallMs: Int = 30_000) = LsSend(clientInfo, peer.copy(port = listener.localPort), { timeout ->
            clientTls.connect("127.0.0.1", listener.localPort, true, serverIdentity.fingerprint, timeout, SocketFactory.getDefault(), null)
        }, TestListener(), stallMs).files { files }

        override fun close() {
            listener.close()
            serving.cancel()
        }
    }

    private fun takeBody(input: HttpIn, head: HttpRequestHead): HttpReply {
        input.collect(HttpBodyDecoder(HttpBody.ofRequest(head)), 1 shl 24)
        Thread.sleep(30)
        return HttpReply.empty(200)
    }

    @Test
    fun receiverThatTakesOneUploadAtATimeGetsThemAll() = runBlocking {
        val files = files(12) { 2_000 }.map { it.first }
        for (refusal in listOf(HttpReply.error(409, "Busy"), HttpReply.errorAndClose(403, "No"), HttpReply.error(500, "Oops"), null)) {
            receiver { running, input, head -> if (running > 1) refusal else takeBody(input, head) }.use { receiver ->
                assertEquals(SendOutcome.Delivered, withTimeout(30_000.milliseconds) { receiver.send(files) }, "refusing with ${refusal?.status}")
                assertEquals(files.map { it.dto.id }.toSet(), receiver.saved.toSet())
                assertEquals(files.size, receiver.saved.size, "none twice")
            }
        }
    }

    @Test
    fun fileTheReceiverCannotSaveDoesNotStopTheOthers() = runBlocking {
        val files = files(12) { if (it == 7) 2_000_000 else 2_000 }.map { it.first }
        for (bad in listOf("id2", "id7", "id11")) {
            val tries = AtomicInteger()
            receiver { _, input, head ->
                val reply = takeBody(input, head)
                // Like LocalSend, which refuses a file that failed already.
                if (head.query["fileId"] != bad) reply else if (tries.getAndIncrement() == 0) HttpReply.error(500, "Oops") else HttpReply.errorAndClose(403, "No")
            }.use { receiver ->
                val outcome = assertIs<SendOutcome.Partial>(withTimeout(30_000.milliseconds) { receiver.send(files) })
                assertEquals(11 to 12, outcome.sent to outcome.offered)
                assertNotNull(outcome.failure)
                assertEquals(files.map { it.dto.id }.toSet() - bad, receiver.saved.toSet())
            }
        }
    }

    @Test
    fun fullStorageEndsTheSendTheSecondTime() = runBlocking {
        val uploads = AtomicInteger()
        val files = files(12) { 2_000 }.map { it.first }
        receiver { _, input, head -> uploads.incrementAndGet(); takeBody(input, head); HttpReply.error(507, "Full") }.use { receiver ->
            assertEquals(SendOutcome.Failed(Texts.text(FailureCode.NO_SPACE), storageFull = true), withTimeout(30_000.milliseconds) { receiver.send(files) })
            assertTrue(uploads.get() <= 5, "${uploads.get()}")
        }
    }

    @Test
    fun fewerAcceptedFilesAreNotCalledAllSent() = runBlocking {
        scriptedReceiver { request, body ->
            if (LocalSendReceiver.route(request.method, request.path) == LocalSendRoute.PREPARE_UPLOAD) {
                val offered = LocalSendWire.decodePrepareUploadRequest(body)!!.files.keys
                HttpReply.json(200, LocalSendWire.encodePrepareUploadResponse(PrepareUploadResponse("s", offered.take(2).associateWith { "t" })))
            } else {
                HttpReply.empty(200)
            }
        }.use { receiver ->
            val files = files(5) { 100 }.map { it.first }
            assertEquals(SendOutcome.Partial(2, 5, null), withTimeout(10_000.milliseconds) { receiver.sender().files { files } })
        }
    }

    @Test
    fun receiverThatStopsIsNotAskedForever() = runBlocking {
        val uploads = AtomicInteger()
        val files = files(12) { 2_000 }.map { it.first }
        receiver { _, input, head -> if (uploads.incrementAndGet() > 4) HttpReply.errorAndClose(403, "Stopped") else takeBody(input, head) }.use { receiver ->
            assertEquals(SendOutcome.StoppedByReceiver, withTimeout(30_000.milliseconds) { receiver.send(files) })
            assertTrue(uploads.get() <= 8, "$uploads")
        }
    }

    @Test
    fun cancelWhileUploadsConnectLeavesNoConnectionOpen() = runBlocking {
        val connections = CopyOnWriteArrayList<LsConnection>()
        val go = CountDownLatch(1)
        val connecting = CountDownLatch(3)
        val send = LsSend(clientInfo, peer, { timeout ->
            val upload = connections.isNotEmpty() // the first one is for the offer
            connect(timeout = timeout).also {
                connections += it
                if (upload) {
                    connecting.countDown()
                    while (go.count > 0) try { go.await() } catch (_: InterruptedException) {}
                }
            }
        }, TestListener())
        val job = launch(Dispatchers.IO) { send.files { files(6) { 100 }.map { it.first } } }
        withTimeout(10_000.milliseconds) { runInterruptible(Dispatchers.IO) { connecting.await() } }
        job.cancel()
        go.countDown()
        withTimeout(5_000.milliseconds) { job.join() }
        assertEquals(4, connections.size)
        assertTrue(connections.all { it.socket.isClosed })
    }

    @Test
    fun receiverThatVanishesInAnUploadIsNoticed() = runBlocking {
        val gone = CountDownLatch(1)
        receiver { _, _, _ -> gone.await(); null }.use { receiver ->
            val error = assertFailsWith<CodedException> { withTimeout(10_000.milliseconds) { receiver.send(files(1) { 30_000_000 }.map { it.first }, stallMs = 1_000) } }
            assertEquals(FailureCode.CONNECTION_LOST, error.code)
            // A cancel gets through, too, although the write still hangs.
            val job = launch { receiver.send(files(1) { 30_000_000 }.map { it.first }) }
            delay(700.milliseconds)
            withTimeout(3_000.milliseconds) { job.cancelAndJoin() }
            gone.countDown()
        }
    }

    private fun scriptedReceiver(answer: (HttpRequestHead, ByteArray) -> HttpReply) = object : AutoCloseable {
        private val tls = LsTls(serverIdentity)
        private val listener = tls.serverSocket(InetAddress.getLoopbackAddress(), 0)
        val requests = CopyOnWriteArrayList<Pair<HttpRequestHead, ByteArray>>()
        private val serving = scope.launch {
            while (true) listener.accept().use { socket ->
                tls.handshakeAccepted(socket as SSLSocket)
                val input = HttpIn(socket.getInputStream())
                val head = input.head()!!.request()!!
                val body = input.collect(HttpBodyDecoder(HttpBody.ofRequest(head)), 1 shl 20)
                requests += head to body
                socket.getOutputStream().write(HttpCodec.response(answer(head, body), keepAlive = false))
            }
        }

        fun sender() = LsSend(clientInfo, peer.copy(port = listener.localPort), { timeout ->
            clientTls.connect("127.0.0.1", listener.localPort, true, serverIdentity.fingerprint, timeout, SocketFactory.getDefault(), null)
        }, TestListener())

        override fun close() {
            listener.close()
            serving.cancel()
        }
    }

    private suspend fun offerByHand(size: Long): String {
        val file = FileDto("a", "x.bin", size, "application/octet-stream")
        val reply = connect().use { it.exchange(LocalSendSender.prepareUploadRequest(peer, LocalSendSender.fileOffer(clientInfo, listOf(file)), null)) }
        val outcome = LocalSendSender.prepareOutcome(reply.status, reply.body)
        return LocalSendSender.uploadTarget(outcome.sessionId, "a", outcome.tokens.getValue("a"))
    }

    @Test
    fun connectionThatDiesAfterTheHeadLeavesNoFileAndEndsTheSession() = runBlocking {
        val target = offerByHand(1_000)
        connect().use {
            it.output.write(HttpCodec.requestHead("POST", "127.0.0.1", server.port, target, HttpCodec.BINARY, 1_000, keepAlive = false))
            it.output.flush()
            withTimeout(5_000.milliseconds) { while (host.opened.get() == 0) delay(10.milliseconds) }
        }
        val end = withTimeout(5_000.milliseconds) { host.ended.await() }
        assertEquals(listOf("x.bin"), end.missing.map { it.fileName })
        assertEquals(1, host.discarded.get())
        assertTrue(host.stored.isEmpty() && host.saved.isEmpty())
        assertNull(desk.locked { activeSessionId }, "free for the next sender")
    }

    @Test
    fun uploadOfAnotherSizeThanAnnouncedIsDiscarded() = runBlocking {
        for (body in listOf(ByteArray(0), ByteArray(9), ByteArray(11))) {
            host.discarded.set(0)
            val target = offerByHand(10)
            val reply = connect().use { it.exchange(HttpCodec.request("POST", "127.0.0.1", server.port, target, HttpCodec.BINARY, body, keepAlive = false)) }
            assertEquals(500, reply.status, "${body.size} bytes")
            assertEquals(1, host.discarded.get())
            assertTrue(host.stored.isEmpty())
            assertNull(desk.locked { activeSessionId })
        }
    }

    @Test
    fun senderThatGivesUpWhileTheUserDecidesFreesTheReceiver() = runBlocking {
        host.hold = CompletableDeferred()
        val file = FileDto("a", "x.bin", 3, "application/octet-stream")
        val connection = connect()
        connection.output.write(LocalSendSender.prepareUploadRequest(peer, LocalSendSender.fileOffer(clientInfo, listOf(file)), null))
        connection.output.flush()
        withTimeout(5_000.milliseconds) { while (desk.locked { activeSessionId } == null) delay(20.milliseconds) }
        val closedAt = System.nanoTime()
        connection.close()
        val end = withTimeout(3_000.milliseconds) { host.ended.await() }
        assertEquals(SessionEndReason.SENDER_GONE, end.reason)
        assertTrue((System.nanoTime() - closedAt) / 1_000_000 < 2_000, "noticed within the poll interval, not at the decision timeout")
        assertNull(desk.locked { activeSessionId }, "the next sender is not turned away with 409")
    }

    @Test
    fun foreignCertificateIsRefused() {
        assertFailsWith<SSLPeerUnverifiedException> { connect(expected = clientIdentity.fingerprint) }
    }

    @Test
    fun registerProbeLearnsTheVerifiedFingerprint() {
        val call = LocalSendDiscovery.probe(clientInfo, "127.0.0.1", server.port, https = true)
        val result = connect(expected = null).use { it.exchange(call.request) }
        val found = LocalSendDiscovery.onRegisterResponse(clientInfo, call, result.status, result.body, result.peerFingerprint, 0)
        assertNotNull(found)
        assertEquals(serverIdentity.fingerprint, found.fingerprint)
        assertTrue(found.verified)
        assertEquals(clientIdentity.fingerprint, host.peers.single().fingerprint)
    }

    @Test
    fun keptAliveConnectionServesPipelinedRequests() {
        val info = HttpCodec.request("GET", "127.0.0.1", server.port, LocalSend.PATH_INFO, null, ByteArray(0), keepAlive = true)
        val register = HttpCodec.request("POST", "127.0.0.1", server.port, LocalSend.PATH_REGISTER, HttpCodec.JSON, LocalSendWire.encodeRegister(clientInfo), keepAlive = false)
        connect().use { connection ->
            connection.output.write(info + register)
            connection.output.flush()
            val first = connection.response("GET", LsConnection.MAX_RESPONSE_BYTES)
            val second = connection.response("POST", LsConnection.MAX_RESPONSE_BYTES)
            assertEquals(200, first.status)
            assertEquals("Server", LocalSendWire.decodeDeviceInfo(first.body)?.alias)
            assertEquals(200, second.status)
        }
    }

    @Test
    fun unknownRoutesAreNotFound() {
        val request = HttpCodec.request("GET", "127.0.0.1", server.port, "/api/localsend/v2/show", null, ByteArray(0), keepAlive = false)
        assertEquals(404, connect().use { it.exchange(request, "GET") }.status)
    }

    private class TestListener(private val pins: MutableList<String> = mutableListOf()) : SendListener {
        @Volatile var session: String? = null
        var onAnswered: () -> Unit = {}
        var lastProgress = 0L
        val steps = CopyOnWriteArrayList<Long>()
        val pinAsked = CopyOnWriteArrayList<Boolean>()
        override fun waiting() = Unit
        override fun answered(sessionId: String?) {
            session = sessionId
            onAnswered()
        }
        override fun progress(sent: Long, total: Long) {
            lastProgress = sent
            steps += sent
        }
        override suspend fun pin(wrong: Boolean): String? {
            pinAsked += wrong
            return pins.removeFirstOrNull()
        }
    }

    private class TestHost : LsReceiverHost {
        lateinit var desk: ReceiveDesk
        @Volatile var answer = true
        @Volatile var noSpace = false
        val texts = CopyOnWriteArrayList<ReceivedText>()
        val peers = CopyOnWriteArrayList<LocalSendPeer>()
        val stored = ConcurrentHashMap<String, ByteArrayOutputStream>()
        val saved = CopyOnWriteArrayList<String>()
        val offers = AtomicInteger()
        val opened = AtomicInteger()
        val discarded = AtomicInteger()
        @Volatile var commitMs = 0L
        private val open = AtomicInteger()
        val mostOpen = AtomicInteger()
        val ended = CompletableDeferred<SessionEnd>()

        override fun onPeer(peer: LocalSendPeer) {
            peers += peer
        }
        @Volatile var takeTexts = true
        override fun onText(text: ReceivedText): Boolean {
            if (!takeTexts) return false
            texts += text
            return true
        }
        val oversized = CopyOnWriteArrayList<OversizedOffer>()
        override fun onOversized(offer: OversizedOffer) {
            oversized += offer
        }

        /** Makes offers wait until the session ends. */
        @Volatile var hold: CompletableDeferred<Unit>? = null

        override suspend fun decide(offer: IncomingOffer): HttpReply {
            offers.incrementAndGet()
            hold?.let {
                it.await()
                return desk.reject(offer.sessionId)
            }
            if (noSpace) return desk.rejectForSpace(offer.sessionId)
            return if (answer) desk.accept(offer.sessionId) else desk.reject(offer.sessionId)
        }

        override fun openFile(ticket: UploadTicket): LsFileTarget = object : LsFileTarget {
            val buffer = ByteArrayOutputStream().also {
                opened.incrementAndGet()
                mostOpen.accumulateAndGet(open.incrementAndGet(), ::maxOf)
            }
            override val output: OutputStream = buffer
            override val name: String = ticket.relativePath.substringAfterLast('/')
            override fun commit(): String {
                Thread.sleep(commitMs)
                stored[ticket.relativePath] = buffer
                open.decrementAndGet()
                return "memory:${ticket.relativePath}"
            }
            override fun discard() {
                open.decrementAndGet()
                discarded.incrementAndGet()
            }
        }
        override fun onProgress(ticket: UploadTicket, bytes: Long) = Unit
        override fun onFileSaved(ticket: UploadTicket, handle: String, name: String) {
            saved += ticket.relativePath
        }
        override fun onSessionEnd(end: SessionEnd) {
            ended.complete(end)
            hold?.complete(Unit)
        }
        override fun onOutgoingCancel(sessionId: String, remoteAddress: String) = Unit
    }

    private companion object {
        /** RSA key generation is slow; one pair of identities serves all tests. */
        val identities by lazy { LsIdentity.create() to LsIdentity.create() }
    }
}
