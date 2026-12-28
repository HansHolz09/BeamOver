package dev.hansholz.beamover.localsend

import kotlinx.serialization.json.jsonObject
import kotlin.test.*

class LocalSendSenderTest {
    private fun bytes(text: String) = text.encodeToByteArray()
    private val self = DeviceInfo.local("BeamOver", "iPhone", DeviceType.MOBILE, "AAAA", 53317, https = true)
    private val other = DeviceInfo.local("Laptop", "Linux", DeviceType.DESKTOP, "BBBB", 53317, https = true)
    private val peer = LocalSendPeer.from(other, "192.168.1.20", "BBBB", verified = true, nowMillis = 0)

    private fun parseRequest(request: ByteArray): Pair<HttpRequestHead, ByteArray> {
        val reader = HttpHeadReader()
        assertEquals(HttpHeadState.COMPLETE, reader.feed(request))
        val head = reader.request()!!
        val decoder = HttpBodyDecoder(HttpBody.ofRequest(head))
        val body = decoder.feed(reader.remainder())
        assertTrue(decoder.finished)
        return head to body
    }

    @Test fun theAnswerMayBeLargerForMoreFiles() {
        assertEquals(1 shl 20, LocalSendSender.maxPrepareResponseBytes(1))
        assertEquals(256 * 50_000, LocalSendSender.maxPrepareResponseBytes(50_000))
        assertEquals(64 shl 20, LocalSendSender.maxPrepareResponseBytes(Int.MAX_VALUE))
    }

    @Test fun decomposedNamesGoOutComposed() {
        // As macOS hands them out; looked up in the raw body, since BeamOver's own decoder repairs them too.
        val body = LocalSendSender.fileOffer(self, listOf(FileDto("a", "Bu\u0308cher.pdf", 1, "application/pdf"))).decodeToString()
        assertTrue("B\u00FCcher.pdf" in body, body)
    }

    @Test fun fileOfferIsWhatAReceiverParses() {
        val files = listOf(FileDto("a", "a.jpg", 10, "image/jpeg", "ff00", null, FileMetadata("2024-01-01T00:00:00Z", null)), FileDto("b", "b.bin", 20, "application/octet-stream"))
        val (head, body) = parseRequest(LocalSendSender.prepareUploadRequest(peer, LocalSendSender.fileOffer(self.copy(announce = true), files), null))
        assertEquals("POST", head.method)
        assertEquals(LocalSend.PATH_PREPARE_UPLOAD, head.path)
        assertTrue(head.query.isEmpty())
        assertEquals("192.168.1.20:53317", head.header("host"))
        assertEquals("application/json", head.header("content-type"))
        val request = LocalSendWire.decodePrepareUploadRequest(body)!!
        assertEquals(self, request.info, "the multicast flag is not part of prepare-upload")
        assertEquals(files, request.files.values.toList())
        val info = LocalSendWire.json.parseToJsonElement(body.decodeToString()).jsonObject["info"]!!.jsonObject
        assertEquals(setOf("alias", "version", "deviceModel", "deviceType", "fingerprint", "port", "protocol", "download"), info.keys)
    }

    @Test fun textOfferIsASingleTextFileWithPreview() {
        val request = LocalSendWire.decodePrepareUploadRequest(LocalSendSender.textOffer(self, "Grüße 👋", "id1"))!!
        val file = request.files.values.single()
        assertEquals("id1", file.id)
        assertEquals("id1.txt", file.fileName)
        assertEquals("text/plain", file.fileType)
        assertEquals("Grüße 👋".encodeToByteArray().size.toLong(), file.size, "size is in bytes, not characters")
        assertEquals("Grüße 👋", LocalSendFiles.messageOf(request.files.values))
    }

    @Test fun longTextIsOfferedLikeAFile() {
        fun fileOf(text: String) = LocalSendWire.decodePrepareUploadRequest(LocalSendSender.textOffer(self, text, "id1"))!!.files.values.single()
        val limit = LocalSendFiles.MAX_INLINE_TEXT_BYTES
        val fits = "x".repeat(limit - 2) + "ä"
        assertEquals(fits, fileOf(fits).preview, "the limit counts bytes and is inclusive")
        assertTrue(LocalSendFiles.isInlineText(fits))
        val long = "x".repeat(limit - 1) + "ä"
        assertNull(fileOf(long).preview)
        assertFalse(LocalSendFiles.isInlineText(long))
        assertEquals(limit + 1L, fileOf(long).size)
        assertNull(LocalSendFiles.messageOf(listOf(fileOf(long))))
    }

    @Test fun offerIsWithdrawnWithoutASession() {
        val (head, _) = parseRequest(LocalSendSender.cancelOfferRequest(peer))
        assertEquals(LocalSendRoute.CANCEL, LocalSendReceiver.route(head.method, head.path))
        assertTrue(head.query.isEmpty())
    }

    @Test fun pinTravelsInTheQuery() {
        val (head, _) = parseRequest(LocalSendSender.prepareUploadRequest(peer, bytes("{}"), "12 34"))
        assertEquals(mapOf("pin" to "12 34"), head.query)
        assertEquals("/api/localsend/v2/prepare-upload", LocalSendSender.prepareUploadTarget(null))
        assertEquals("/api/localsend/v2/prepare-upload", LocalSendSender.prepareUploadTarget(""))
        assertEquals("/api/localsend/v2/prepare-upload?pin=12%2034", LocalSendSender.prepareUploadTarget("12 34"))
    }

    @Test fun interpretsEveryPrepareStatus() {
        val accepted = LocalSendSender.prepareOutcome(200, bytes("""{"sessionId":"s","files":{"a":"ta","b":"tb"}}"""))
        assertEquals(PrepareOutcomeKind.ACCEPTED, accepted.kind)
        assertEquals("s", accepted.sessionId)
        assertEquals(mapOf("a" to "ta", "b" to "tb"), accepted.tokens)
        assertNull(accepted.message)

        fun kind(status: Int, body: String = "") = LocalSendSender.prepareOutcome(status, bytes(body)).kind
        assertEquals(PrepareOutcomeKind.NO_UPLOAD_NEEDED, kind(204))
        assertEquals(PrepareOutcomeKind.NO_UPLOAD_NEEDED, kind(200, """{"sessionId":"s","files":{}}"""))
        assertEquals(PrepareOutcomeKind.FAILED, kind(200, "garbage"))
        assertEquals(PrepareOutcomeKind.FAILED, kind(200, """{"files":{"a":"t"}}"""))
        assertEquals(PrepareOutcomeKind.FAILED, kind(400))
        assertEquals(PrepareOutcomeKind.PIN_REQUIRED, kind(401))
        assertEquals(PrepareOutcomeKind.REJECTED, kind(403))
        assertEquals(PrepareOutcomeKind.BUSY, kind(409))
        assertEquals(PrepareOutcomeKind.TOO_MANY_ATTEMPTS, kind(429))
        assertEquals(PrepareOutcomeKind.NO_SPACE, kind(507))
        assertEquals(PrepareOutcomeKind.FAILED, kind(500))
        assertEquals(PrepareOutcomeKind.FAILED, kind(404))

        val wrongPin = LocalSendSender.prepareOutcome(401, bytes("""{"message":"Invalid PIN"}"""))
        assertEquals("Invalid PIN", wrongPin.message)
        assertEquals(401, wrongPin.status)
        assertTrue(wrongPin.tokens.isEmpty())
        assertEquals("", wrongPin.sessionId)
    }

    @Test fun uploadRequestAndOutcome() {
        val head = LocalSendSender.uploadRequestHead(peer, "s 1", "f/1", "t&1", "image/jpeg", 1234)
        val parsed = HttpHeadReader().also { it.feed(head) }.request()!!
        assertEquals(LocalSend.PATH_UPLOAD, parsed.path)
        assertEquals(mapOf("sessionId" to "s 1", "fileId" to "f/1", "token" to "t&1"), parsed.query)
        assertEquals("1234", parsed.header("content-length"))
        assertEquals("image/jpeg", parsed.header("content-type"))
        assertEquals(HttpBodyKind.CHUNKED, HttpBody.ofRequest(HttpHeadReader().also {
            it.feed(LocalSendSender.uploadRequestHead(peer, "s", "f", "t", HttpCodec.BINARY, HttpCodec.CHUNKED_LENGTH))
        }.request()!!).kind)

        assertEquals(UploadOutcome.SAVED, LocalSendSender.uploadOutcome(200))
        assertEquals(UploadOutcome.CHECKSUM_MISMATCH, LocalSendSender.uploadOutcome(422))
        assertEquals(UploadOutcome.REFUSED, LocalSendSender.uploadOutcome(403))
        assertEquals(UploadOutcome.FAILED, LocalSendSender.uploadOutcome(500))
        assertEquals(UploadOutcome.FAILED, LocalSendSender.uploadOutcome(409))
    }

    @Test fun cancelRequestAndUrls() {
        val (head, body) = parseRequest(LocalSendSender.cancelRequest(peer, "s1"))
        assertEquals(LocalSend.PATH_CANCEL, head.path)
        assertEquals(mapOf("sessionId" to "s1"), head.query)
        assertEquals("0", head.header("content-length"))
        assertEquals(0, body.size)
        assertEquals("https://192.168.1.20:53317/api/localsend/v2/upload?sessionId=s&fileId=f&token=t", LocalSendSender.url(peer, LocalSendSender.uploadTarget("s", "f", "t")))
        val plainV6 = peer.copy(address = "fe80::1", https = false, port = 8080)
        assertEquals("http://[fe80::1]:8080/api/localsend/v2/cancel?sessionId=s", LocalSendSender.url(plainV6, LocalSendSender.cancelTarget("s")))
    }

    @Test fun senderAndReceiverAgreeEndToEnd() {
        var n = 0
        val receiver = LocalSendReceiver(other) { "tok-${++n}" }
        val file = FileDto("f", "x.bin", 3, HttpCodec.BINARY)
        val (prepareHead, prepareBody) = parseRequest(LocalSendSender.prepareUploadRequest(peer, LocalSendSender.fileOffer(self, listOf(file)), null))
        assertEquals(LocalSendRoute.PREPARE_UPLOAD, LocalSendReceiver.route(prepareHead.method, prepareHead.path))
        val offer = receiver.prepareUpload(prepareHead.query, prepareBody, "192.168.1.7", "AAAA", 0).offer!!
        val reply = receiver.accept(offer.sessionId, 0)
        val outcome = LocalSendSender.prepareOutcome(reply.status, reply.body)
        assertEquals(PrepareOutcomeKind.ACCEPTED, outcome.kind)

        val uploadHead = HttpHeadReader().also { it.feed(LocalSendSender.uploadRequestHead(peer, outcome.sessionId, "f", outcome.tokens.getValue("f"), file.fileType, 3)) }.request()!!
        assertEquals(LocalSendRoute.UPLOAD, LocalSendReceiver.route(uploadHead.method, uploadHead.path))
        val ticket = receiver.beginUpload(uploadHead.query, "192.168.1.7", 0).ticket!!
        val end = receiver.finishUpload(ticket, ticket.statusFor(3, null), 0)
        assertEquals(UploadOutcome.SAVED, LocalSendSender.uploadOutcome(end.reply.status))
        assertEquals(SessionEndReason.FINISHED, end.session?.reason)
    }
}
