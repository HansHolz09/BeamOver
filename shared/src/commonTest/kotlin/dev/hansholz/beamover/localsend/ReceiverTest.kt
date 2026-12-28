package dev.hansholz.beamover.localsend

import kotlin.test.*

class ReceiverTest {
    private val self = DeviceInfo.local("BeamOver", "Pixel", DeviceType.MOBILE, "AAAA", 53317, https = true)
    private val peerInfo = DeviceInfo.local("Laptop", "Linux", DeviceType.DESKTOP, "BBBB", 53317, https = true)
    private val sender = "192.168.1.20"
    private var counter = 0
    private val receiver = LocalSendReceiver(self) { "id-${++counter}" }

    private val photo = FileDto("p", "photo.jpg", 100, "image/jpeg", "ABCDEF", null, null)
    private val doc = FileDto("d", "doc.pdf", 200, "application/pdf")

    private fun offerBody(vararg files: FileDto, info: DeviceInfo = peerInfo): ByteArray = LocalSendSender.fileOffer(info, files.toList())
    private fun prepare(vararg files: FileDto, from: String = sender, pin: String? = null, certificate: String? = "BBBB", now: Long = 0): PrepareResult =
        receiver.prepareUpload(if (pin == null) emptyMap() else mapOf("pin" to pin), offerBody(*files), from, certificate, now)

    private fun acceptAll(now: Long = 0): PrepareUploadResponse {
        val offer = assertNotNull(prepare(photo, doc, now = now).offer)
        val reply = receiver.accept(offer.sessionId, now)
        assertEquals(200, reply.status)
        return LocalSendWire.decodePrepareUploadResponse(reply.body)!!
    }

    private fun uploadQuery(session: PrepareUploadResponse, fileId: String, token: String? = session.files[fileId]) =
        buildMap {
            put("sessionId", session.sessionId)
            put("fileId", fileId)
            if (token != null) put("token", token)
        }

    @Test fun routes() {
        assertEquals(LocalSendRoute.INFO, LocalSendReceiver.route("GET", "/api/localsend/v2/info"))
        assertEquals(LocalSendRoute.INFO, LocalSendReceiver.route("get", "/api/localsend/v1/info"))
        assertEquals(LocalSendRoute.REGISTER, LocalSendReceiver.route("POST", "/api/localsend/v2/register"))
        assertEquals(LocalSendRoute.REGISTER, LocalSendReceiver.route("POST", "/api/localsend/v1/register/"))
        assertEquals(LocalSendRoute.PREPARE_UPLOAD, LocalSendReceiver.route("POST", "/api/localsend/v2/prepare-upload"))
        assertEquals(LocalSendRoute.UPLOAD, LocalSendReceiver.route("POST", "/api/localsend/v2/upload"))
        assertEquals(LocalSendRoute.CANCEL, LocalSendReceiver.route("POST", "/api/localsend/v2/cancel"))
        assertEquals(LocalSendRoute.NOT_FOUND, LocalSendReceiver.route("GET", "/api/localsend/v2/upload"))
        assertEquals(LocalSendRoute.NOT_FOUND, LocalSendReceiver.route("POST", "/api/localsend/v2/prepare-download"))
        assertEquals(LocalSendRoute.NOT_FOUND, LocalSendReceiver.route("POST", "/api/localsend/v1/send-request"))
        assertEquals(LocalSendRoute.NOT_FOUND, LocalSendReceiver.route("GET", "/"))
        assertEquals(404, LocalSendReceiver.notFound().status)
        assertTrue(LocalSendReceiver.notFound().close)
        assertEquals(400, LocalSendReceiver.badRequest().status)
    }

    @Test fun infoAnswersWithOwnDescriptionAndDetectsItself() {
        val reply = receiver.info(emptyMap())
        assertEquals(200, reply.status)
        val info = LocalSendWire.decodeDeviceInfo(reply.body)!!
        assertEquals("BeamOver", info.alias)
        assertEquals("AAAA", info.fingerprint)
        assertNull(info.port)
        assertEquals(200, receiver.info(mapOf("fingerprint" to "CCCC")).status)
        // LocalSend ≤ 1.17 scans with its own fingerprint in the query.
        val me = receiver.info(mapOf("fingerprint" to "aaaa"))
        assertEquals(412, me.status)
        assertEquals("Self-discovered", me.message)
    }

    @Test fun registerRecordsThePeer() {
        val result = receiver.register(LocalSendWire.encodeRegister(peerInfo), "/192.168.1.20", "bbbb", 77)
        assertEquals(200, result.reply.status)
        assertEquals("BeamOver", LocalSendWire.decodeDeviceInfo(result.reply.body)!!.alias)
        val peer = assertNotNull(result.peer)
        assertEquals("BBBB", peer.fingerprint)
        assertEquals("192.168.1.20", peer.address)
        assertEquals(53317, peer.port)
        assertTrue(peer.https)
        assertTrue(peer.verified)
        assertEquals(77, peer.lastSeenMillis)
        assertEquals("Laptop", peer.alias)
    }

    @Test fun registerWithoutClientCertificateIsUnverified() {
        // LocalSend ≤ 1.17 servers never asked for client certificates; old clients may send none.
        val custom = peerInfo.copy(port = 40000, scheme = "http")
        val peer = assertNotNull(receiver.register(LocalSendWire.encodeRegister(custom), sender, null, 0).peer)
        assertFalse(peer.verified)
        assertEquals(40000, peer.port)
        assertFalse(peer.https)
    }

    @Test fun registerEdgeCases() {
        assertEquals(400, receiver.register("nope".encodeToByteArray(), sender, null, 0).reply.status)

        val me = receiver.register(LocalSendWire.encodeRegister(self), sender, null, 0)
        assertEquals(412, me.reply.status)
        assertNull(me.peer)
        assertEquals(412, receiver.register(LocalSendWire.encodeRegister(peerInfo), sender, "AAAA", 0).reply.status)

        // The claimed fingerprint is not the certificate's: answered, but not listed (as LocalSend 1.18).
        val spoofed = receiver.register(LocalSendWire.encodeRegister(peerInfo), sender, "CCCC", 0)
        assertEquals(200, spoofed.reply.status)
        assertNull(spoofed.peer)

        // Protocol 1 devices cannot be talked to.
        val v1 = receiver.register("""{"alias":"Old","fingerprint":"DDDD"}""".encodeToByteArray(), sender, null, 0)
        assertEquals(200, v1.reply.status)
        assertNull(v1.peer)
    }

    @Test fun acceptedOfferGetsSessionAndTokens() {
        val result = prepare(photo, doc)
        assertNull(result.reply)
        assertNull(result.text)
        val offer = assertNotNull(result.offer)
        assertEquals("id-1", offer.sessionId)
        assertEquals("Laptop", offer.sender.alias)
        assertEquals(sender, offer.remoteAddress)
        assertEquals("BBBB", offer.senderFingerprint)
        assertTrue(offer.verified)
        assertEquals(listOf("p", "d"), offer.files.map { it.id })
        assertEquals(300, offer.totalBytes)
        assertEquals("id-1", receiver.activeSessionId)

        val reply = receiver.accept(offer.sessionId, 0)
        assertEquals(200, reply.status)
        assertFalse(reply.close)
        val response = LocalSendWire.decodePrepareUploadResponse(reply.body)!!
        assertEquals("id-1", response.sessionId)
        assertEquals(mapOf("p" to "id-2", "d" to "id-3"), response.files)
    }

    @Test fun partialAcceptOnlyIssuesTokensForChosenFiles() {
        val offer = prepare(photo, doc).offer!!
        val response = LocalSendWire.decodePrepareUploadResponse(receiver.accept(offer.sessionId, listOf("d", "unknown"), 0).body)!!
        assertEquals(setOf("d"), response.files.keys)
        assertEquals(403, receiver.beginUpload(mapOf("sessionId" to response.sessionId, "fileId" to "p", "token" to "x"), sender, 0).reply?.status)
        val ticket = assertNotNull(receiver.beginUpload(uploadQuery(response, "d"), sender, 0).ticket)
        val end = receiver.finishUpload(ticket, UploadStatus.SAVED, 0)
        assertEquals(listOf("d"), end.session?.saved?.map { it.id }, "the session ends when the accepted files are done")
    }

    @Test fun acceptingNothingAnswers204AndFreesTheReceiver() {
        val offer = prepare(photo).offer!!
        val reply = receiver.accept(offer.sessionId, emptyList(), 0)
        assertEquals(204, reply.status)
        assertEquals(0, reply.body.size)
        assertNull(receiver.activeSessionId)
    }

    @Test fun rejectAnswers403AndFreesTheReceiver() {
        val offer = prepare(photo).offer!!
        val reply = receiver.reject(offer.sessionId)
        assertEquals(403, reply.status)
        assertNull(receiver.activeSessionId)
        assertNotNull(prepare(photo).offer)
    }

    @Test fun rejectForSpaceAnswers507AndFreesTheReceiver() {
        val offer = prepare(photo).offer!!
        val reply = receiver.rejectForSpace(offer.sessionId)
        assertEquals(507, reply.status)
        assertEquals(PrepareOutcomeKind.NO_SPACE, LocalSendSender.prepareOutcome(reply.status, reply.body).kind)
        assertNull(receiver.activeSessionId)
        assertNotNull(prepare(photo).offer)
    }

    @Test fun decisionForVanishedOfferIs403() {
        assertEquals(403, receiver.accept("nope", 0).status)
        assertEquals(403, receiver.reject("nope").status)
        val session = acceptAll()
        assertEquals(403, receiver.accept(session.sessionId, 0).status, "already decided")
        assertEquals(session.sessionId, receiver.activeSessionId, "a late decision does not disturb the running session")
        assertEquals(403, receiver.reject(session.sessionId).status)
        assertEquals(session.sessionId, receiver.activeSessionId)
    }

    @Test fun malformedOffersAre400() {
        fun status(body: String) = receiver.prepareUpload(emptyMap(), body.encodeToByteArray(), sender, null, 0).reply?.status
        assertEquals(400, status("not json"))
        assertEquals(400, status("""{"info":{"alias":"A"},"files":{}}"""))
        assertEquals(400, status("""{"info":{"alias":"A"}}"""))
        assertEquals(400, status("""{"info":{"alias":"A"},"files":{"a":{"id":"a","fileName":"x","size":-1,"fileType":"a/b"}}}"""))
        assertEquals(400, status("""{"info":{"alias":"A"},"files":{"a":{"id":"a","fileName":"x","size":4611686018427387904,"fileType":"a/b"},"b":{"id":"b","fileName":"y","size":4611686018427387904,"fileType":"a/b"}}}"""))
        assertEquals(400, status("""{"info":{"alias":"A"},"files":{"a":{"id":"a","fileName":"  ","size":1,"fileType":"a/b"}}}"""))
        assertEquals(400, status("""{"info":{"alias":"A"},"files":{"":{"fileName":"x","size":1,"fileType":"a/b"}}}"""))
        assertNull(receiver.activeSessionId)
    }

    @Test fun secondSessionIsBlockedWith409() {
        val offer = prepare(photo).offer!!
        val blocked = prepare(doc, from = "192.168.1.30")
        assertEquals(409, blocked.reply?.status)
        assertEquals("Blocked by another session", blocked.reply?.message)
        assertNull(blocked.offer)
        receiver.accept(offer.sessionId, 0)
        assertEquals(409, prepare(doc, from = sender).reply?.status, "also for the same sender and while uploading")
    }

    @Test fun textMessageIsDeliveredWith204AndNeedsNoSession() {
        val body = LocalSendSender.textOffer(peerInfo, "Hallo BeamOver ✓", "m1")
        val result = receiver.prepareUpload(emptyMap(), body, sender, "BBBB", 0)
        assertEquals(204, result.reply?.status)
        assertNull(result.offer)
        val text = assertNotNull(result.text)
        assertEquals("Hallo BeamOver ✓", text.text)
        assertEquals("Laptop", text.sender.alias)
        assertEquals("BBBB", text.senderFingerprint)
        assertTrue(text.verified)
        assertEquals(sender, text.remoteAddress)
        assertNull(receiver.activeSessionId)

        // Even while a transfer occupies the receiver.
        acceptAll()
        assertNotNull(receiver.prepareUpload(emptyMap(), body, "192.168.1.31", null, 0).text)
    }

    @Test fun pinIsRequiredAndWrongPinsLockTheAddress() {
        receiver.pin = "123456"
        val missing = prepare(photo)
        assertEquals(401, missing.reply?.status)
        assertEquals("PIN required", missing.reply?.message)
        assertNull(receiver.activeSessionId)

        repeat(LocalSendReceiver.MAX_PIN_ATTEMPTS) {
            val wrong = prepare(photo, pin = "000000", now = it.toLong())
            assertEquals(401, wrong.reply?.status)
            assertEquals("Invalid PIN", wrong.reply?.message)
        }
        assertEquals(429, prepare(photo, pin = "000000", now = 10).reply?.status)
        assertEquals(429, prepare(photo, pin = "123456", now = 11).reply?.status, "locked even with the right PIN")
        assertEquals(429, prepare(photo, now = 12).reply?.status)

        // Other addresses are unaffected, and the lock is per address after normalisation.
        assertEquals(429, prepare(photo, from = "::ffff:192.168.1.20", pin = "123456", now = 13).reply?.status)
        val other = prepare(photo, from = "192.168.1.99", pin = "123456", now = 14)
        assertNotNull(other.offer)
        receiver.reject(other.offer.sessionId)

        // The lock is lifted after the lock time.
        val later = LocalSendReceiver.PIN_LOCK_MILLIS + 20
        assertNotNull(prepare(photo, pin = "123456", now = later).offer)
    }

    @Test fun correctPinResetsTheCounter() {
        receiver.pin = "42"
        repeat(2) { assertEquals(401, prepare(photo, pin = "x").reply?.status) }
        receiver.reject(prepare(photo, pin = "42").offer!!.sessionId)
        repeat(2) { assertEquals(401, prepare(photo, pin = "x").reply?.status) }
        assertNotNull(prepare(photo, pin = "42").offer, "two new failures are below the limit again")
    }

    @Test fun changingOrRemovingThePinClearsLocks() {
        receiver.pin = "1"
        repeat(3) { prepare(photo, pin = "x") }
        assertEquals(429, prepare(photo, pin = "1").reply?.status)
        receiver.pin = "2"
        receiver.reject(prepare(photo, pin = "2").offer!!.sessionId)
        receiver.pin = ""
        assertNull(receiver.pin, "an empty PIN means none")
        assertNotNull(prepare(photo).offer)
    }

    @Test fun pinAlsoGuardsTextMessages() {
        receiver.pin = "1"
        val result = receiver.prepareUpload(emptyMap(), LocalSendSender.textOffer(peerInfo, "hi", "m"), sender, null, 0)
        assertEquals(401, result.reply?.status)
        assertNull(result.text)
    }

    @Test fun uploadHappyPathEndsTheSession() {
        val session = acceptAll()
        val first = receiver.beginUpload(uploadQuery(session, "p"), sender, 1)
        assertNull(first.reply)
        val ticket = assertNotNull(first.ticket)
        assertEquals(session.sessionId, ticket.sessionId)
        assertEquals("p", ticket.fileId)
        assertEquals(100, ticket.expectedSize)
        assertEquals("abcdef", ticket.expectedSha256)
        assertEquals("photo.jpg", ticket.relativePath)
        assertEquals(UploadStatus.SAVED, ticket.statusFor(100, "ABCDEF"))
        assertEquals(UploadStatus.CHECKSUM_MISMATCH, ticket.statusFor(100, "abcdee"))
        assertEquals(UploadStatus.CHECKSUM_MISMATCH, ticket.statusFor(100, null))
        assertEquals(UploadStatus.FAILED, ticket.statusFor(0, "ABCDEF"), "a request without a body is not the file")

        // Uploads may overlap.
        val second = assertNotNull(receiver.beginUpload(uploadQuery(session, "d"), sender, 2).ticket)
        assertNull(second.expectedSha256)
        assertEquals(UploadStatus.SAVED, second.statusFor(200, null))

        val firstEnd = receiver.finishUpload(ticket, UploadStatus.SAVED, 3)
        assertEquals(200, firstEnd.reply.status)
        assertEquals(0, firstEnd.reply.body.size)
        assertNull(firstEnd.session)

        val secondEnd = receiver.finishUpload(second, UploadStatus.SAVED, 4)
        assertEquals(200, secondEnd.reply.status)
        val end = assertNotNull(secondEnd.session)
        assertEquals(SessionEndReason.FINISHED, end.reason)
        assertEquals(session.sessionId, end.sessionId)
        assertTrue(end.accepted)
        assertEquals(listOf("p", "d"), end.saved.map { it.id })
        assertTrue(end.missing.isEmpty())
        assertNull(receiver.activeSessionId)
        assertNotNull(prepare(photo).offer, "the receiver is free again")
    }

    @Test fun uploadWithMissingParametersIs400() {
        val session = acceptAll()
        for (missing in listOf("sessionId", "fileId", "token")) {
            val reply = assertNotNull(receiver.beginUpload(uploadQuery(session, "p") - missing, sender, 0).reply)
            assertEquals(400, reply.status)
            assertTrue(reply.close, "the body is not read, so the connection cannot be reused")
        }
    }

    @Test fun uploadWithWrongCredentialsIs403() {
        val session = acceptAll()
        fun status(query: Map<String, String>, from: String = sender) = receiver.beginUpload(query, from, 0).let {
            assertNull(it.ticket)
            it.reply!!.status
        }
        assertEquals(403, status(uploadQuery(session, "p", token = "wrong")))
        assertEquals(403, status(uploadQuery(session, "p", token = session.files["d"])), "token of another file")
        assertEquals(403, status(uploadQuery(session, "nope", token = session.files["p"])))
        assertEquals(403, status(uploadQuery(session, "p") + ("sessionId" to "other")))
        assertEquals(403, status(uploadQuery(session, "p"), from = "192.168.1.21"), "address differs from prepare-upload")
        assertTrue(receiver.beginUpload(uploadQuery(session, "p", token = "wrong"), sender, 0).reply!!.close)
        // None of that consumed the file's single start.
        assertNotNull(receiver.beginUpload(uploadQuery(session, "p"), "::ffff:192.168.1.20", 0).ticket, "same address in mapped form")
    }

    @Test fun uploadWithoutSessionOrBeforeDecisionIs403() {
        assertEquals(403, receiver.beginUpload(mapOf("sessionId" to "s", "fileId" to "f", "token" to "t"), sender, 0).reply?.status)
        val offer = prepare(photo).offer!!
        assertEquals(403, receiver.beginUpload(mapOf("sessionId" to offer.sessionId, "fileId" to "p", "token" to "t"), sender, 0).reply?.status)
    }

    @Test fun fileCannotBeUploadedTwice() {
        val session = acceptAll()
        val ticket = receiver.beginUpload(uploadQuery(session, "p"), sender, 0).ticket!!
        assertEquals(403, receiver.beginUpload(uploadQuery(session, "p"), sender, 0).reply?.status, "while in progress")
        receiver.finishUpload(ticket, UploadStatus.SAVED, 0)
        assertEquals(403, receiver.beginUpload(uploadQuery(session, "p"), sender, 0).reply?.status, "after it was saved")
    }

    @Test fun failedUploadIs500AndSessionEndsWithMissingFile() {
        val session = acceptAll()
        val failed = receiver.finishUpload(receiver.beginUpload(uploadQuery(session, "p"), sender, 0).ticket!!, UploadStatus.FAILED, 0)
        assertEquals(500, failed.reply.status)
        assertTrue(failed.reply.close)
        assertNull(failed.session)
        assertEquals(403, receiver.beginUpload(uploadQuery(session, "p"), sender, 0).reply?.status, "a failed file is final")
        val end = receiver.finishUpload(receiver.beginUpload(uploadQuery(session, "d"), sender, 0).ticket!!, UploadStatus.SAVED, 0).session!!
        assertEquals(SessionEndReason.FINISHED, end.reason)
        assertEquals(listOf("d"), end.saved.map { it.id })
        assertEquals(listOf("p"), end.missing.map { it.id })
    }

    @Test fun checksumMismatchIs422AndAllowsThreeAttempts() {
        val session = acceptAll()
        receiver.finishUpload(receiver.beginUpload(uploadQuery(session, "d"), sender, 0).ticket!!, UploadStatus.SAVED, 0)
        repeat(LocalSendReceiver.MAX_UPLOAD_ATTEMPTS) { attempt ->
            val ticket = assertNotNull(receiver.beginUpload(uploadQuery(session, "p"), sender, 0).ticket, "attempt ${attempt + 1}")
            val end = receiver.finishUpload(ticket, ticket.statusFor(100, "00"), 0)
            assertEquals(422, end.reply.status)
            assertEquals("Checksum mismatch", end.reply.message)
            assertFalse(end.reply.close)
            if (attempt < LocalSendReceiver.MAX_UPLOAD_ATTEMPTS - 1) {
                assertNull(end.session, "the sender may retry")
            } else {
                assertEquals(listOf("p"), end.session?.missing?.map { it.id }, "the third mismatch is final")
            }
        }
        assertNull(receiver.activeSessionId)
    }

    @Test fun retryAfterMismatchCanSucceed() {
        val session = acceptAll()
        receiver.finishUpload(receiver.beginUpload(uploadQuery(session, "p"), sender, 0).ticket!!, UploadStatus.CHECKSUM_MISMATCH, 0)
        val retry = receiver.beginUpload(uploadQuery(session, "p"), sender, 0).ticket!!
        assertEquals(200, receiver.finishUpload(retry, UploadStatus.SAVED, 0).reply.status)
    }

    @Test fun senderCancelsWhileOfferIsPending() {
        val offer = prepare(photo).offer!!
        // LocalSend senders do not know the session id yet and cancel without it.
        val stranger = receiver.cancel(emptyMap(), "192.168.1.66")
        assertEquals(200, stranger.reply.status)
        assertNull(stranger.session)
        assertNull(stranger.outgoingSessionId)
        assertEquals(offer.sessionId, receiver.activeSessionId)

        val result = receiver.cancel(emptyMap(), sender)
        assertEquals(200, result.reply.status)
        val end = assertNotNull(result.session)
        assertEquals(SessionEndReason.CANCELLED_BY_SENDER, end.reason)
        assertFalse(end.accepted, "the prompt must be dismissed")
        assertEquals(offer.sessionId, end.sessionId)
        assertNull(receiver.activeSessionId)
        assertEquals(403, receiver.accept(offer.sessionId, 0).status, "the held request is answered 403")
    }

    @Test fun senderCancelsRunningSession() {
        val session = acceptAll()
        val ticket = receiver.beginUpload(uploadQuery(session, "p"), sender, 0).ticket!!
        receiver.finishUpload(ticket, UploadStatus.SAVED, 0)
        val running = receiver.beginUpload(uploadQuery(session, "d"), sender, 0).ticket!!

        assertNull(receiver.cancel(emptyMap(), sender).session, "an active session needs its id")
        assertNull(receiver.cancel(mapOf("sessionId" to session.sessionId), "192.168.1.66").session, "and the sender's address")
        assertEquals(session.sessionId, receiver.activeSessionId)

        val end = assertNotNull(receiver.cancel(mapOf("sessionId" to session.sessionId), sender).session)
        assertEquals(SessionEndReason.CANCELLED_BY_SENDER, end.reason)
        assertTrue(end.accepted)
        assertEquals(listOf("p"), end.saved.map { it.id })
        assertEquals(listOf("d"), end.missing.map { it.id })

        val late = receiver.finishUpload(running, UploadStatus.SAVED, 0)
        assertEquals(500, late.reply.status, "the upload that was still running finds no session")
        assertNull(late.session)
    }

    @Test fun cancelOfUnknownSessionIsReportedAsOutgoing() {
        // A LocalSend receiver cancels a transfer BeamOver is sending by calling BeamOver's cancel route.
        val idle = receiver.cancel(mapOf("sessionId" to "their-session"), "/192.168.1.50")
        assertEquals(200, idle.reply.status)
        assertEquals("their-session", idle.outgoingSessionId)
        assertEquals("192.168.1.50", idle.remoteAddress)
        val session = acceptAll()
        assertEquals("their-session", receiver.cancel(mapOf("sessionId" to "their-session"), "192.168.1.50").outgoingSessionId)
        assertNull(receiver.cancel(mapOf("sessionId" to session.sessionId), "192.168.1.50").outgoingSessionId, "our own id from a wrong address is nothing")
        assertEquals(session.sessionId, receiver.activeSessionId)
    }

    @Test fun receiverEndsSessionItself() {
        val session = acceptAll()
        assertNull(receiver.end("other", SessionEndReason.CANCELLED_BY_RECEIVER))
        val end = assertNotNull(receiver.end(session.sessionId, SessionEndReason.CANCELLED_BY_RECEIVER))
        assertEquals(SessionEndReason.CANCELLED_BY_RECEIVER, end.reason)
        assertEquals(2, end.missing.size)
        assertEquals(403, receiver.beginUpload(uploadQuery(session, "p"), sender, 0).reply?.status)

        val notice = LocalSendSender.cancelNotice(end)
        assertEquals(sender, notice.address)
        assertEquals(53317, notice.port)
        assertTrue(notice.https)
        assertTrue(notice.request.decodeToString().startsWith("POST /api/localsend/v2/cancel?sessionId=${session.sessionId} HTTP/1.1\r\n"))

        val pending = prepare(photo).offer!!
        val gone = receiver.end(pending.sessionId, SessionEndReason.SENDER_GONE)!!
        assertFalse(gone.accepted)
        assertEquals(SessionEndReason.SENDER_GONE, gone.reason)
    }

    @Test fun pendingOfferTimesOut() {
        val offer = prepare(photo, now = 1_000).offer!!
        assertNull(receiver.tick(1_000 + LocalSendReceiver.DEFAULT_DECISION_TIMEOUT_MILLIS))
        val end = assertNotNull(receiver.tick(1_001 + LocalSendReceiver.DEFAULT_DECISION_TIMEOUT_MILLIS))
        assertEquals(SessionEndReason.TIMED_OUT, end.reason)
        assertFalse(end.accepted)
        assertEquals(offer.sessionId, end.sessionId)
        assertNull(receiver.tick(Long.MAX_VALUE / 2))
        assertEquals(403, receiver.accept(offer.sessionId, 0).status)
    }

    @Test fun idleSessionTimesOutButNotWhileUploading() {
        receiver.idleTimeoutMillis = 1_000
        val session = acceptAll(now = 0)
        assertNull(receiver.tick(1_000))
        val ticket = receiver.beginUpload(uploadQuery(session, "p"), sender, 900).ticket!!
        assertNull(receiver.tick(60_000), "a running upload keeps the session alive; the socket timeout covers stalls")
        receiver.finishUpload(ticket, UploadStatus.SAVED, 60_000)
        assertNull(receiver.tick(61_000))
        val end = assertNotNull(receiver.tick(61_001))
        assertEquals(SessionEndReason.TIMED_OUT, end.reason)
        assertEquals(listOf("p"), end.saved.map { it.id })
        assertEquals(listOf("d"), end.missing.map { it.id })
    }

    @Test fun timeoutsCanBeDisabled() {
        receiver.decisionTimeoutMillis = 0
        receiver.idleTimeoutMillis = 0
        val offer = prepare(photo, now = 0).offer!!
        assertNull(receiver.tick(Long.MAX_VALUE / 2))
        receiver.accept(offer.sessionId, 0)
        assertNull(receiver.tick(Long.MAX_VALUE / 2))
    }

    @Test fun senderIdentityWithoutCertificateIsTheClaim() {
        val offer = prepare(photo, certificate = null).offer!!
        assertEquals("BBBB", offer.senderFingerprint)
        assertFalse(offer.verified)
        receiver.reject(offer.sessionId)
        val proven = prepare(photo, certificate = "bbbb").offer!!
        assertEquals("BBBB", proven.senderFingerprint)
        assertTrue(proven.verified)
    }

    @Test fun claimThatContradictsTheCertificateIs403() {
        val refused = prepare(photo, certificate = "CCCC")
        assertEquals(403, refused.reply?.status)
        assertNull(refused.offer)
        assertNull(receiver.activeSessionId)
        val text = receiver.prepareUpload(emptyMap(), LocalSendSender.textOffer(peerInfo, "hi", "m"), sender, "CCCC", 0)
        assertEquals(403, text.reply?.status)
        assertNull(text.text, "texts too: they go straight into the history")
        // A sender that claims nothing is who its certificate says.
        val anonymous = receiver.prepareUpload(emptyMap(), offerBody(photo, info = peerInfo.copy(fingerprint = "")), sender, "CCCC", 0)
        assertEquals("CCCC", anonymous.offer?.senderFingerprint)
    }

    @Test fun cancelNoticeIsPinnedToTheSender() {
        fun noticeFor(info: DeviceInfo, certificate: String?): CancelCall {
            val offer = receiver.prepareUpload(emptyMap(), offerBody(photo, info = info), sender, certificate, 0).offer!!
            receiver.accept(offer.sessionId, 0)
            return LocalSendSender.cancelNotice(receiver.end(offer.sessionId, SessionEndReason.CANCELLED_BY_RECEIVER)!!)
        }
        assertEquals("BBBB", noticeFor(peerInfo, null).expectedFingerprint)
        assertNull(noticeFor(peerInfo.copy(fingerprint = ""), null).expectedFingerprint)
        assertNull(noticeFor(peerInfo.copy(scheme = "http"), null).expectedFingerprint, "nothing to pin without TLS")
    }

    @Test fun veryLongTextFromOlderSendersIsOfferedAsAFile() {
        // LocalSend ≤ 1.18 puts texts of any length into the preview.
        fun offer(text: String, size: Long = text.encodeToByteArray().size.toLong()) =
            prepare(FileDto("t", "t.txt", size, "text/plain", null, text, null))
        val limit = LocalSendReceiver.MAX_TEXT_BYTES
        assertEquals(limit, offer("x".repeat(limit)).text?.text?.length)
        val long = offer("x".repeat(limit + 1))
        assertNull(long.text)
        assertNull(long.reply)
        val session = receiver.accept(assertNotNull(long.offer).sessionId, 0)
        assertEquals(200, session.status, "it gets a token and is uploaded completely")
        receiver.end(long.offer.sessionId, SessionEndReason.CANCELLED_BY_SENDER)
        assertNotNull(offer("the start", size = limit + 1L).offer, "a preview that is only the start of a long text")
        receiver.end(receiver.activeSessionId!!, SessionEndReason.CANCELLED_BY_SENDER)
        assertNotNull(offer("ä".repeat(limit / 2 + 1), size = 1).offer, "the text itself counts too, in bytes")
    }

    @Test fun namesArriveComposedAndTimesAreRead() {
        val korean = "\u1112\u1161\u11AB\u1100\u1173\u11AF.txt"
        val offer = prepare(FileDto("k", korean, 1, "text/plain", 1_700_000_000_123)).offer!!
        assertEquals("\uD55C\uAE00.txt", offer.files.single().fileName)
        val response = LocalSendWire.decodePrepareUploadResponse(receiver.accept(offer.sessionId, 0).body)!!
        val ticket = receiver.beginUpload(uploadQuery(response, "k"), sender, 0).ticket!!
        assertEquals("\uD55C\uAE00.txt", ticket.relativePath)
        assertEquals(1_700_000_000_123, ticket.modifiedMillis)
    }

    @Test fun bodyLimitsPerRoute() {
        assertEquals(LocalSendReceiver.MAX_OFFER_BODY_BYTES, LocalSendReceiver.maxBodyBytes(LocalSendRoute.PREPARE_UPLOAD))
        for (route in listOf(LocalSendRoute.INFO, LocalSendRoute.REGISTER, LocalSendRoute.CANCEL)) {
            assertEquals(LocalSendReceiver.MAX_SMALL_BODY_BYTES, LocalSendReceiver.maxBodyBytes(route))
        }
        assertEquals(413, LocalSendReceiver.bodyTooLarge().status)
        assertEquals(431, LocalSendReceiver.headTooLarge().status)
        assertTrue(LocalSendReceiver.bodyTooLarge().close && LocalSendReceiver.headTooLarge().close)
    }

    @Test fun tooManyFilesAreRefusedAndTheSenderIsTold() {
        val files = (0..LocalSendReceiver.MAX_FILES).map { FileDto("f$it", "n$it", 1, "a/b") }
        val body = LocalSendSender.fileOffer(peerInfo, files)
        val result = receiver.prepareUpload(emptyMap(), body, "::ffff:$sender", "bbbb", 0)
        assertEquals(400, result.reply?.status)
        val refused = assertNotNull(result.oversized)
        assertEquals(peerInfo.alias, refused.sender.alias)
        assertEquals(sender, refused.remoteAddress)
        assertEquals("BBBB", refused.senderFingerprint)
        assertTrue(refused.verified)
        assertEquals(files.size, refused.fileCount)
        assertNull(receiver.activeSessionId)

        // Only for a sender that would otherwise have been asked about.
        assertNull(receiver.prepareUpload(emptyMap(), body, sender, "CCCC", 0).oversized, "a fingerprint that is not its own")
        receiver.pin = "1234"
        assertNull(receiver.prepareUpload(emptyMap(), body, sender, null, 0).oversized, "no PIN")
    }

    @Test fun theLargestOfferFits() {
        val files = (1..LocalSendReceiver.MAX_FILES).map { FileDto("3F2504E0-4F89-41D3-9A0C-%012d".replace("%012d", it.toString().padStart(12, '0')), "Project/source/module/${"x".repeat(100)}$it.txt", it.toLong(), "text/plain", 1_700_000_000_123) }
        val body = LocalSendSender.fileOffer(peerInfo, files)
        assertTrue(body.size <= LocalSendReceiver.MAX_OFFER_BODY_BYTES, "${body.size}")
        val offer = assertNotNull(receiver.prepareUpload(emptyMap(), body, sender, null, 0).offer)
        val reply = receiver.accept(offer.sessionId, 0)
        assertTrue(reply.body.size <= LocalSendSender.maxPrepareResponseBytes(files.size))
    }

    @Test fun oneLargeBodyAtATime() {
        val slot = LargeBodySlot()
        val first = Any(); val second = Any()
        assertTrue(slot.acquire(first))
        assertTrue(slot.acquire(first))
        assertFalse(slot.acquire(second))
        slot.release(second)
        assertFalse(slot.acquire(second), "only its owner gives it back")
        slot.release(first)
        assertTrue(slot.acquire(second))
        assertEquals(409, LocalSendReceiver.bodySlotTaken().status)
        assertTrue(LocalSendReceiver.bodySlotTaken().close)
    }
}
