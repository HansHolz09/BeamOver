package dev.hansholz.beamover.localsend

import android.util.Log
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.UserFacing
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.files.FileCopy
import dev.hansholz.beamover.files.FileLease
import dev.hansholz.beamover.files.PickedFile
import dev.hansholz.beamover.files.PickedFiles
import dev.hansholz.beamover.net.lan.Lan
import dev.hansholz.beamover.net.monotonicMillis
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.transfer.TransferState
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout

class PinRequest internal constructor(
    val peerName: String,
    val wrong: Boolean,
    private val answer: CompletableDeferred<String?>,
) {
    fun submit(pin: String) {
        answer.complete(pin)
    }

    fun dismiss() {
        answer.complete(null)
    }
}

internal const val CANCEL_NOTICE_MS = 3_000L

/** The sends to LocalSend devices, one per device. */
internal class LocalSendOutbox(
    private val scope: CoroutineScope,
    private val tls: () -> LsTls?,
    private val local: () -> DeviceInfo?,
    private val lan: () -> Lan?,
    private val onChange: () -> Unit,
    private val fileLost: () -> Unit,
) {
    private val _outgoing = MutableStateFlow<Map<String, TransferState>>(emptyMap())
    val outgoing: StateFlow<Map<String, TransferState>> = _outgoing

    private val _pinRequest = MutableStateFlow<PinRequest?>(null)
    val pinRequest: StateFlow<PinRequest?> = _pinRequest
    private val pinPrompt = Mutex()

    private class Send(val peer: LocalSendPeer) {
        @Volatile var sessionId: String? = null
        @Volatile var offered = false
        @Volatile var stoppedByReceiver = false
        @Volatile var shownAt = 0L
        lateinit var job: Job
        /** Complete once the receiver knows how it ended; [job] lingers a little longer. */
        val over = Job()
    }

    private val sends = ConcurrentHashMap<String, Send>()

    val isActive: Boolean get() = sends.isNotEmpty()

    fun sendText(peer: LocalSendPeer, text: String) {
        launchSend(peer) { it.text(text) to Texts.get(R.string.state_sent) }
    }

    fun sendFiles(peer: LocalSendPeer, picked: List<PickedFile>) {
        // Held from the tap on: the user may remove the files, or share others, while they are sent.
        val lease = FileLease(picked)
        val job = launchSend(peer) { send ->
            val outcome = PickedFiles.outgoing(picked).use { outgoing ->
                send.files {
                    outgoing.check().map { file ->
                        SendFile(FileDto(UUID.randomUUID().toString(), file.name, file.size, file.mime ?: LocalSendFiles.DEFAULT_MIME, file.modified), file.open)
                    }
                }
            }
            outcome to if (picked.size == 1) Texts.get(R.string.state_sent) else Texts.plural(R.plurals.files_sent, picked.size, picked.size)
        }
        if (job == null) lease.close() else job.invokeOnCompletion { lease.close() }
    }

    fun sendTargetName(peerKey: String): String? = sends[peerKey]?.peer?.displayName

    fun cancel(peerKey: String) {
        val send = sends[peerKey] ?: return
        _outgoing.update { map -> map[peerKey]?.takeIf { !it.isFinished }?.let { map + (peerKey to it.copy(detail = Texts.get(R.string.state_cancelling))) } ?: map }
        send.job.cancel()
    }

    private fun launchSend(peer: LocalSendPeer, block: suspend (LsSend) -> Pair<SendOutcome, String>): Job? {
        val key = LocalSendHub.key(peer)
        val previous = sends[key]?.takeIf { it.job.isActive }
        // The next send waits for the notice of a failed one: a cancel that names no session would end the new offer
        // instead.
        if (previous != null && _outgoing.value[key]?.isFinished != true) return null
        val entry = Send(peer)
        val update: (TransferState) -> Unit = { state -> _outgoing.update { it + (key to state) } }
        entry.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val tls = tls() ?: throw UserFacingException(Texts.get(R.string.ls_not_ready))
                val local = local() ?: throw UserFacingException(Texts.get(R.string.ls_not_ready))
                val lan = lan() ?: throw UserFacingException(Texts.get(R.string.ls_not_on_wifi))
                update(TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting)))
                previous?.over?.join()
                Log.i(LS_TAG, "send to ${peer.displayName} at ${peer.address}:${peer.port} (${if (peer.https) "https" else "http"}, v${peer.version})")
                val send = LsSend(local, peer, { timeout ->
                    tls.connect(peer.address, peer.port, peer.https, peer.fingerprint.takeIf { peer.https && it.isNotEmpty() }, timeout, lan.socketFactory, lan.address)
                }, listener(entry, update))
                val (outcome, delivered) = block(send)
                Log.i(LS_TAG, "send to ${peer.displayName}: $outcome")
                update(when (outcome) {
                    SendOutcome.Delivered -> TransferState(Phase.DONE, delivered)
                    is SendOutcome.Partial -> Texts.plural(R.plurals.ls_files_partially_sent, outcome.offered, outcome.sent, outcome.offered).let { text ->
                        // Fewer because the receiver chose so is no failure; files it could not save are.
                        outcome.failure?.let { TransferState(Phase.FAILED, "$text · $it") } ?: TransferState(Phase.DONE, text)
                    }
                    SendOutcome.Declined -> TransferState(Phase.FAILED, Texts.get(R.string.failure_declined))
                    SendOutcome.Busy -> TransferState(Phase.FAILED, Texts.get(R.string.ls_peer_busy, peer.displayName))
                    SendOutcome.TooManyAttempts -> TransferState(Phase.FAILED, Texts.get(R.string.ls_too_many_pins))
                    SendOutcome.NothingAccepted -> TransferState(Phase.FAILED, Texts.get(R.string.ls_nothing_accepted))
                    SendOutcome.PinCancelled -> TransferState(Phase.FAILED, Texts.get(R.string.state_cancelled))
                    SendOutcome.StoppedByReceiver -> TransferState(Phase.FAILED, Texts.get(R.string.failure_cancelled_by_receiver))
                    is SendOutcome.Failed -> TransferState(Phase.FAILED, outcome.message)
                })
                if (outcome != SendOutcome.Delivered && outcome !is SendOutcome.Partial && outcome != SendOutcome.StoppedByReceiver) tellReceiver(entry)
            } catch (e: CancellationException) {
                update(TransferState(Phase.FAILED, Texts.get(if (entry.stoppedByReceiver) R.string.failure_cancelled_by_receiver else R.string.state_cancelled)))
                withContext(NonCancellable) { tellReceiver(entry) }
            } catch (e: Exception) {
                Log.w(LS_TAG, "send to ${peer.displayName} failed", e)
                update(TransferState(Phase.FAILED, if (e is UserFacing || e is CodedException) Texts.message(e) else Texts.error(e, Texts.get(R.string.ls_connection_failed))))
                if (FileCopy.isLostAccess(e)) fileLost()
                withContext(NonCancellable) { tellReceiver(entry) }
            } finally {
                sends.remove(key, entry)
                entry.over.complete()
                onChange()
            }
            withContext(NonCancellable) {
                delay(RESULT_LINGER_MS.milliseconds)
                _outgoing.update { map -> if (map[key]?.isFinished == true) map - key else map }
            }
        }
        sends[key] = entry
        onChange()
        entry.job.start()
        return entry.job
    }

    private fun listener(entry: Send, update: (TransferState) -> Unit) = object : SendListener {
        override fun waiting() {
            entry.offered = true
            update(TransferState(Phase.WAITING, Texts.get(R.string.state_waiting_for, entry.peer.displayName)))
        }

        override fun answered(sessionId: String?) {
            entry.sessionId = sessionId
            entry.offered = false
        }

        override fun progress(sent: Long, total: Long) {
            val now = monotonicMillis()
            if (sent < total && now - entry.shownAt < PROGRESS_INTERVAL_MS) return
            entry.shownAt = now
            val fraction = Format.fraction(sent, total)
            update(TransferState(Phase.TRANSFERRING, Texts.percent(fraction), fraction.toFloat()))
        }

        override suspend fun pin(wrong: Boolean): String? = pinPrompt.withLock {
            val answer = CompletableDeferred<String?>()
            val request = PinRequest(entry.peer.displayName, wrong, answer)
            update(TransferState(Phase.WAITING, Texts.get(if (wrong) R.string.state_pin_wrong else R.string.state_pin_required)))
            _pinRequest.value = request
            try {
                answer.await()
            } finally {
                _pinRequest.compareAndSet(request, null)
            }
        }
    }

    /** Without a cancel request LocalSend answers every other sender 409. */
    private suspend fun tellReceiver(send: Send) {
        if (send.stoppedByReceiver) return
        val peer = send.peer
        val request = send.sessionId?.let { LocalSendSender.cancelRequest(peer, it) }
            ?: if (send.offered) LocalSendSender.cancelOfferRequest(peer) else return
        val tls = tls() ?: return
        val lan = lan() ?: return
        runCatching {
            withTimeout(CANCEL_NOTICE_MS.milliseconds) {
                val connection = runInterruptible(Dispatchers.IO) {
                    tls.connect(peer.address, peer.port, peer.https, peer.fingerprint.takeIf { peer.https && it.isNotEmpty() }, CANCEL_NOTICE_MS.toInt(), lan.socketFactory, lan.address)
                }
                closingOnCancel(connection) { connection.exchange(request) }
            }
        }.onFailure { Log.d(LS_TAG, "cancel to ${peer.address} failed: ${it.message}") }
    }

    fun stoppedByReceiver(sessionId: String, remoteAddress: String) {
        val send = sends.values.firstOrNull { it.sessionId == sessionId && it.peer.address == remoteAddress } ?: return
        Log.i(LS_TAG, "receiver cancelled send $sessionId")
        send.stoppedByReceiver = true
        send.job.cancel()
    }

    private companion object {
        const val PROGRESS_INTERVAL_MS = 150L
        const val RESULT_LINGER_MS = 4_000L
    }
}
