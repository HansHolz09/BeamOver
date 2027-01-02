package dev.hansholz.beamover.localsend

import android.util.Log
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.core.Consent
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.core.Ids
import dev.hansholz.beamover.core.KnownDevices
import dev.hansholz.beamover.core.PeerDirectory
import dev.hansholz.beamover.core.TextAlerts
import dev.hansholz.beamover.files.Downloads
import dev.hansholz.beamover.files.History
import dev.hansholz.beamover.files.IncomingSpace
import dev.hansholz.beamover.files.ReceivedFile
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.identity.Answer
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.lan.Lan
import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.transfer.TransferState
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withTimeout

/** What LocalSend devices send here: the rules, the question, the cards, the history. */
internal class LocalSendInbox(
    private val scope: CoroutineScope,
    private val history: History,
    private val policy: ReceivePolicy,
    private val space: IncomingSpace,
    private val desk: () -> ReceiveDesk?,
    private val tls: () -> LsTls?,
    private val lan: () -> Lan?,
    private val onChange: () -> Unit,
    /** A question or a session may time out. */
    private val wakeTicker: () -> Unit,
    /** It also belongs into the history. */
    private val textArrived: (ReceivedItem) -> Unit,
) {
    private val _incoming = MutableStateFlow<List<IncomingTransfer>>(emptyList())
    val incoming: StateFlow<List<IncomingTransfer>> = _incoming

    private class Receive(val offer: IncomingOffer) {
        val decision = CompletableDeferred<Answer>()
        val fileBytes = ConcurrentHashMap<String, Long>()
        val saved = CopyOnWriteArrayList<ReceivedFile>()
        @Volatile var accepted = false
        @Volatile var shownAt = 0L
        val senderKeys = senderKeys(offer.sender, offer.senderFingerprint, offer.remoteAddress)
        val files = offer.files.map { FileMeta(LocalSendFiles.safeRelativePath(it.fileName).substringAfterLast('/'), it.size, it.fileType) }
        val deviceKey = KnownDevices.localSendKey(offer.senderFingerprint)
        @Volatile var isNamesake = false
        @Volatile var isQuiet = false
        @Volatile var asking = false
    }

    private val receives = ConcurrentHashMap<String, Receive>()
    /** An offer ends with its connection, so a stranger could ask again every second. */
    private val questions = TextAlerts()

    val isActive: Boolean get() = receives.isNotEmpty()
    val isReceiving: Boolean get() = receives.values.any { it.accepted }

    fun answer(sessionId: String, answer: Answer) {
        receives[sessionId]?.decision?.complete(answer)
    }

    fun cancelIncoming(sessionId: String) {
        val entry = receives[sessionId] ?: return
        if (!entry.accepted) entry.decision.complete(Answer.DECLINE)
        else runCatching { desk()?.end(sessionId, SessionEndReason.CANCELLED_BY_RECEIVER) }.onFailure { Log.w(LS_TAG, "cancel", it) }
    }

    fun onText(text: ReceivedText): Boolean {
        val key = KnownDevices.localSendKey(text.senderFingerprint)
        // What the sender says it is only ever counts against it.
        if (policy.known.value.blocksBeamOver(text.sender.beamOverId) || !policy.receivesText(key)) {
            Log.i(LS_TAG, "text from ${text.sender.displayName} (${text.remoteAddress}) turned away by the receive rules")
            return false
        }
        Log.i(LS_TAG, "text from ${text.sender.displayName} (${text.remoteAddress}), ${text.text.length} chars")
        if (text.verified) policy.seen(key, text.sender.displayName)
        val item = ReceivedItem(
            Ids.session(), System.currentTimeMillis(), text.sender.displayName, plain = text.text,
            // Without a certificate the fingerprint is a claim, and could be another one each time.
            stranger = if (text.verified) key.takeIf(policy::isStranger) else text.remoteAddress,
        )
        textArrived(item)
        return true
    }

    fun onOversized(offer: OversizedOffer) {
        Log.w(LS_TAG, "offer from ${offer.sender.displayName} (${offer.remoteAddress}) refused: ${offer.fileCount} files")
        val key = KnownDevices.localSendKey(offer.senderFingerprint)
        if (policy.known.value.blocksBeamOver(offer.sender.beamOverId) || policy.consent(key, offer.verified, 0) == Consent.DECLINE) return
        // Whoever repeats such an offer does not get a card for each.
        val id = "oversized-${offer.remoteAddress}"
        val card = IncomingTransfer(
            id, offer.sender.displayName, Collections.nCopies(offer.fileCount, FileMeta("", 0)),
            TransferState(Phase.FAILED, Texts.get(R.string.failure_too_many_files)), senderKeys(offer.sender, offer.senderFingerprint, offer.remoteAddress),
        )
        _incoming.update { list -> if (list.any { it.sessionId == id }) return else list + card }
        finish(id, card.state)
    }

    suspend fun decide(offer: IncomingOffer): HttpReply {
        wakeTicker()
        val desk = desk() ?: return HttpReply.error(500, "Not ready")
        val entry = Receive(offer)
        val id = offer.sessionId
        val name = offer.sender.displayName
        // Only a client certificate proves who sends; a claimed fingerprint is never trusted.
        val consent = if (policy.known.value.blocksBeamOver(offer.sender.beamOverId)) Consent.DECLINE
        else policy.consent(entry.deviceKey, offer.verified, offer.totalBytes)
        if (consent == Consent.DECLINE) {
            Log.i(LS_TAG, "offer $id from $name declined by the receive rules")
            return desk.reject(id)
        }
        receives[id] = entry
        onChange()
        // Files that do not fit are turned away before anyone is asked, with a card that says why.
        fun noRoom(): HttpReply {
            Log.w(LS_TAG, "offer $id: ${offer.totalBytes} bytes do not fit into the storage")
            val reply = desk.rejectForSpace(id)
            val failed = TransferState(Phase.FAILED, Texts.text(FailureCode.NO_SPACE))
            show(entry, failed)
            if (receives.remove(id, entry)) finish(id, failed)
            return reply
        }
        if (!space.fits(offer.totalBytes)) return noRoom()
        if (consent == Consent.ACCEPT) {
            Log.i(LS_TAG, "offer $id accepted by the receive rules")
            if (offer.verified) policy.seen(entry.deviceKey, name)
        } else {
            entry.asking = true
            entry.isNamesake = policy.isNamesake(entry.deviceKey, name)
            val stranger = offer.remoteAddress.takeUnless { offer.verified && !policy.isStranger(entry.deviceKey) }
            entry.isQuiet = !synchronized(questions) { questions.admits(monotonicMillis(), stranger) }
            val warning = if (entry.isNamesake) Texts.get(R.string.ls_namesake) else null
            show(entry, TransferState(Phase.ASK, Texts.get(R.string.state_waiting_for_answer), note = warning))
            val answer = entry.decision.await()
            entry.asking = false
            if (!policy.answered(entry.deviceKey, name, answer, canTrust = offer.verified && !entry.isNamesake, proven = offer.verified)) {
                val reply = desk.reject(id)
                if (receives.remove(id, entry)) finish(id, TransferState(Phase.FAILED, Texts.get(R.string.failure_declined)))
                Log.i(LS_TAG, "offer $id declined ($answer)")
                return reply
            }
        }
        // The storage may have filled up while the question was open, or another offer been accepted.
        if (!space.reserve(id, offer.totalBytes)) return noRoom()
        val reply = desk.accept(id)
        if (reply.status == 200) {
            entry.accepted = true
            show(entry, TransferState(Phase.TRANSFERRING, Texts.get(R.string.state_receiving), 0f))
            onChange()
            Log.i(LS_TAG, "offer $id accepted")
        } else {
            space.release(id)
            if (receives.remove(id, entry)) finish(id, TransferState(Phase.FAILED, Texts.get(R.string.state_cancelled)))
        }
        return reply
    }

    fun onProgress(ticket: UploadTicket, bytes: Long) {
        val entry = receives[ticket.sessionId] ?: return
        entry.fileBytes[ticket.fileId] = bytes
        val now = monotonicMillis()
        if (now - entry.shownAt < PROGRESS_INTERVAL_MS) return
        entry.shownAt = now
        val done = entry.fileBytes.values.sum()
        space.missing(ticket.sessionId, entry.offer.totalBytes - done)
        val fraction = Format.fraction(done, entry.offer.totalBytes)
        show(entry, TransferState(Phase.TRANSFERRING, Texts.percent(fraction), fraction.toFloat()))
    }

    fun onFileSaved(ticket: UploadTicket, handle: String, name: String) {
        val entry = receives[ticket.sessionId] ?: return
        // By the extension: the sender's type may lie ("photo.jpg" as an APK).
        entry.saved += ReceivedFile(name, ticket.expectedSize, Downloads.safeMime(name, ticket.file.fileType), handle)
    }

    fun onSessionEnd(end: SessionEnd) {
        space.release(end.sessionId)
        val entry = receives.remove(end.sessionId) ?: return
        entry.decision.complete(Answer.DECLINE)
        Log.i(LS_TAG, "session ${end.sessionId} ended: ${end.reason}, saved ${end.saved.size}, missing ${end.missing.size}")
        val saved = entry.saved.toList()
        if (saved.isNotEmpty()) {
            history.add(ReceivedItem(end.sessionId, System.currentTimeMillis(), end.sender.displayName, files = saved))
        }
        finish(end.sessionId, when (end.reason) {
            SessionEndReason.FINISHED -> when {
                end.missing.isEmpty() -> TransferState(Phase.DONE, if (saved.size == 1) Texts.get(R.string.state_saved_downloads) else Texts.plural(R.plurals.files_saved_downloads, saved.size, saved.size))
                saved.isEmpty() -> TransferState(Phase.FAILED, Texts.get(R.string.ls_receive_failed))
                else -> (saved.size + end.missing.size).let { all ->
                    TransferState(Phase.FAILED, Texts.plural(R.plurals.ls_files_partially_saved, all, saved.size, all))
                }
            }
            SessionEndReason.CANCELLED_BY_SENDER -> TransferState(Phase.FAILED, Texts.get(R.string.failure_cancelled_by_sender))
            SessionEndReason.CANCELLED_BY_RECEIVER -> TransferState(Phase.FAILED, Texts.get(R.string.state_cancelled))
            SessionEndReason.SENDER_GONE -> TransferState(Phase.FAILED, Texts.get(R.string.failure_connection_lost))
            SessionEndReason.TIMED_OUT -> TransferState(Phase.FAILED, Texts.get(R.string.state_timed_out))
        })
        if (end.reason == SessionEndReason.CANCELLED_BY_RECEIVER) tellSender(end)
    }

    /** LocalSend expects a cancel request at the sender's own server. */
    private fun tellSender(end: SessionEnd) {
        val call = LocalSendSender.cancelNotice(end)
        val tls = tls() ?: return
        val lan = lan() ?: return
        scope.launch(Dispatchers.IO) {
            runCatching {
                withTimeout(CANCEL_NOTICE_MS.milliseconds) {
                    val connection = runInterruptible { tls.connect(call.address, call.port, call.https, call.expectedFingerprint, CANCEL_NOTICE_MS.toInt(), lan.socket(), lan.address) }
                    closingOnCancel(connection) { connection.exchange(call.request) }
                }
            }.onFailure { Log.d(LS_TAG, "cancel notice to ${call.address} failed: ${it.message}") }
        }
    }

    private fun show(entry: Receive, state: TransferState) {
        val id = entry.offer.sessionId
        val recognizable = entry.asking && entry.deviceKey.isNotEmpty()
        val card = IncomingTransfer(
            id, entry.offer.sender.displayName, entry.files, state, entry.senderKeys,
            // Accepting trusts nobody who is known by a claim only, or has the name of another device.
            trustable = recognizable && entry.offer.verified && !entry.isNamesake, blockable = recognizable,
            isQuiet = entry.isQuiet,
        )
        _incoming.update { list ->
            // Stale progress after the end must not resurrect a finished card.
            if (receives[id] !== entry) return@update list
            if (list.any { it.sessionId == id }) list.map { if (it.sessionId == id) card else it } else list + card
        }
    }

    private fun finish(sessionId: String, state: TransferState) {
        onChange()
        _incoming.update { list -> list.map { if (it.sessionId == sessionId) it.copy(state = state) else it } }
        scope.launch {
            delay(CARD_LINGER_MS.milliseconds)
            _incoming.update { list -> list.filterNot { it.sessionId == sessionId && it.state.isFinished } }
        }
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 150L
        const val CARD_LINGER_MS = 5_000L

        fun senderKeys(sender: DeviceInfo, fingerprint: String, address: String) =
            listOfNotNull("ls:" + fingerprint.ifEmpty { "$address:${sender.port}" }, PeerDirectory.keyOf(sender.beamOverId))
    }
}
