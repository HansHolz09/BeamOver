package dev.hansholz.beamover.transfer

import android.content.Context
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.BeamOverService
import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.ble.SharedScan
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.Consent
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.core.OfferLimit
import dev.hansholz.beamover.core.OfferValidator
import dev.hansholz.beamover.core.PeerDirectory
import dev.hansholz.beamover.core.PeerInfo
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.failureFor
import dev.hansholz.beamover.failureOf
import dev.hansholz.beamover.files.Downloads
import dev.hansholz.beamover.files.DownloadsSink
import dev.hansholz.beamover.files.History
import dev.hansholz.beamover.files.IncomingSpace
import dev.hansholz.beamover.files.ReceivedFile
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.identity.Answer
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.Capabilities
import dev.hansholz.beamover.net.RouteStore
import dev.hansholz.beamover.net.control.InboundLink
import dev.hansholz.beamover.net.stream.Conduit
import dev.hansholz.beamover.net.stream.PartialReceive
import dev.hansholz.beamover.net.stream.SenderGaveUpException
import dev.hansholz.beamover.net.stream.pullFiles
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

private const val TAG = "BeamOver"
private const val REOFFER_TIMEOUT_MS = 75_000L
/** The sender tries for about as long. */
private const val RESUME_WAIT_MS = 90_000L
private const val OVER_MS = 120_000L
/** The sender may be moving to another link: an offer over that one is on its way while the old one closes. */
private const val LINK_CHANGE_MS = 1_500L
/** Its Bluetooth link rarely survives a transfer over Wi-Fi; it opens a new one after setting up its network. */
private const val AFTER_OURS_MS = 30_000L
/** For the reason to come over a new link, if the sender ended the transfer in the middle of a record. */
private const val REASON_MS = 2_000L

/**
 * Sessions are kept under [sessionKey]: a sender cannot touch those of another one, and its messages count over whatever
 * link they come.
 */
internal class FileReceiver(
    private val app: Context,
    private val scope: CoroutineScope,
    private val policy: ReceivePolicy,
    private val history: History,
    private val capabilities: Capabilities,
    routes: RouteStore,
    scan: SharedScan,
    radio: RadioLock,
    private val space: IncomingSpace,
    /** Tells the sender over a link of our own. */
    private val tell: suspend (PeerInfo, BeamOverMessage.Failure) -> Unit,
) {
    private val _incoming = MutableStateFlow<List<IncomingTransfer>>(emptyList())
    val incoming: StateFlow<List<IncomingTransfer>> = _incoming

    private class Receiving(val offer: BeamOverMessage.Offer, val link: InboundLink) {
        val key = sessionKey(link.peer.id, offer.sessionId)
        val sender: PeerInfo get() = link.peer
        /** The sender chooses its name: it must not carry characters that turn the text around it. */
        val senderName = Format.safeDisplayName(link.peer.name)
        lateinit var job: Job
        /** Files are coming in: the sender hears over that connection that we give up. */
        @Volatile var isPulling = false
        /** Whether we host a Wi-Fi Direct group; null until a network is up. */
        @Volatile var hostedDirect: Boolean? = null
        var check: CodeCheck? = null
    }

    private inner class Partial(private val entry: Receiving) {
        val sink = DownloadsSink(app)
        val received = PartialReceive(sink)
        private val listed = AtomicBoolean(false)

        fun list() {
            val saved = sink.saved
            if (saved.isNotEmpty() && listed.compareAndSet(false, true)) addToHistory(entry, saved)
        }
    }

    private val byRoute = RouteReceiver(app, capabilities, routes, scan, radio)
    private val receiving = ConcurrentHashMap<String, Receiving>()
    private val partials = ConcurrentHashMap<String, Partial>()
    private val answers = ConcurrentHashMap<String, CompletableDeferred<Answer>>()
    /** What the user, or a rule, said yes to: a repeated offer must be for the same. */
    private val accepted = ConcurrentHashMap<String, BeamOverMessage.Offer>()
    /** With the time: a re-offer still in flight must not start them again. */
    private val cancelled = ConcurrentHashMap<String, Long>()
    /**
     * With the time: their sender may only have seen the connection break, and hears why instead of sending everything
     * again. An offer that was changed must not come back as a new one either.
     */
    private val failed = ConcurrentHashMap<String, Pair<BeamOverMessage.Failure, Long>>()

    /** Messages about a session that is over are on their way. */
    private val lastWords = AtomicInteger()

    val isBusy: Boolean get() = receiving.isNotEmpty() || lastWords.get() > 0

    fun uses(link: InboundLink): Boolean = receiving.values.any { it.link === link }

    fun answer(key: String, answer: Answer) { answers[key]?.complete(answer) }

    fun cancelIncoming(key: String) {
        val running = receiving[key] ?: return
        if (!receiving.remove(key, running)) return
        Log.d(TAG, "receive $key: cancelled by user")
        running.job.cancel()
        forget(key, running.job)
        cancelled[key] = System.currentTimeMillis()
        finish(key, TransferState(Phase.FAILED, Texts.get(R.string.state_cancelled)))
        val failure = failureOf(running.offer.sessionId, FailureCode.CANCELLED_BY_RECEIVER)
        if (!running.link.isClosed) reply(running.link, failure)
        else if (!running.isPulling) lastWord {
            runCatching { tell(running.sender, failure) }.onFailure { Log.d(TAG, "receive $key: could not tell the sender: ${it.message}") }
        }
    }

    private fun reply(link: InboundLink, failure: BeamOverMessage.Failure) =
        lastWord { runCatching { withTimeout(2_000.milliseconds) { link.send(failure) } } }

    private fun lastWord(say: suspend () -> Unit) {
        lastWords.incrementAndGet()
        scope.launch { say() }.invokeOnCompletion { lastWords.decrementAndGet() }
    }

    /** Runs on the inbox, one message at a time; the receive itself gets its own job. */
    fun onOffer(link: InboundLink, offer: BeamOverMessage.Offer) {
        val sid = offer.sessionId
        val key = sessionKey(link.peer.id, sid)
        // A re-offer still in flight for a session the user just cancelled must not start it again.
        cancelled.entries.removeIf { System.currentTimeMillis() - it.value > OVER_MS }
        failed.entries.removeIf { System.currentTimeMillis() - it.value.second > OVER_MS }
        if (cancelled.containsKey(key)) return reply(link, failureOf(sid, FailureCode.CANCELLED_BY_RECEIVER))
        failed[key]?.let { (failure, _) -> return reply(link, failure) }
        OfferValidator.check(offer)?.let { error ->
            Log.w(TAG, "offer rejected: $error")
            return reply(link, failureOf(sid, error.failure))
        }
        val previous = receiving[key]
        // Also while the question is open: the user sees, and accepts, the files of the first offer.
        if ((accepted[key] ?: previous?.offer)?.let { repeats(offer, it) } == false) {
            Log.w(TAG, "re-offer rejected")
            if (previous == null) forget(key) else if (receiving.remove(key, previous)) {
                previous.job.cancel()
                forget(key, previous.job)
                finish(key, TransferState(Phase.FAILED, Texts.get(R.string.failure_declined)))
            }
            val failure = failureOf(sid, FailureCode.DECLINED)
            failed[key] = failure to System.currentTimeMillis()
            return reply(link, failure)
        }
        // One that is accepted comes back because our DONE got lost.
        if (previous == null && !accepted.containsKey(key) && !hasRoomFor(link.peer.id)) {
            Log.w(TAG, "receive $key: too many offers are open")
            return reply(link, failureOf(sid, FailureCode.BUSY))
        }
        previous?.job?.cancel()
        val entry = Receiving(offer, link)
        entry.check = if (previous != null) previous.check?.copy(code = link.code) else checkFor(entry)
        entry.job = scope.launch(start = CoroutineStart.LAZY) { run(entry, previous) }
        receiving[key] = entry
        entry.job.start()
    }

    /** For an offer of a new session. */
    private fun hasRoomFor(peerId: String): Boolean {
        fun rule(id: String) = policy.known.value.rule(id)
        val (decided, undecided) = receiving.values.partition { accepted.containsKey(it.key) }
        // A card that says how it ended holds the list of files for a few more seconds.
        val ended = _incoming.value.count { it.state.isFinished }
        return OfferLimit.admits(
            rule(peerId),
            // A sender whose link is gone starts anew; its question goes in a moment.
            undecidedOfPeer = undecided.count { it.sender.id == peerId && !it.link.isClosed },
            open = undecided.size + decided.count { rule(it.sender.id) == null } + ended,
        )
    }

    /** Only for a device without a rule: whoever has one was accepted before, under the same id. */
    private fun checkFor(entry: Receiving): CodeCheck? {
        val sender = entry.sender
        if (policy.known.value.rule(sender.id) != null) return null
        return CodeCheck(entry.link.code, policy.isNamesake(sender.id, sender.name))
    }

    private suspend fun run(entry: Receiving, previous: Receiving?) {
        val key = entry.key
        val link = entry.link
        try {
            previous?.job?.join() // let it release hotspot / Wi-Fi first
            val refusal = consent(entry)
            if (refusal != null) {
                if (receiving.remove(key, entry)) {
                    finish(key, TransferState(Phase.FAILED, Texts.text(refusal)))
                    runCatching { withTimeout(2_000.milliseconds) { link.send(failureOf(entry.offer.sessionId, refusal)) } }
                }
            } else withTransferLocks(app) { BeamOverService.start(app); receiveOrWait(entry) }
        } catch (e: CancellationException) {
            if (e !is TimeoutCancellationException) throw e
            fail(entry, e)
        } catch (e: Throwable) {
            fail(entry, e)
        } finally {
            receiving.remove(key, entry)
        }
        clearLater(key)
        if (receiving[key] == null) {
            val done = partials[key]
            if (done?.received?.complete == true) {
                // Our DONE may have got lost with the connection: a sender that asks again hears it then.
                delay(RESUME_WAIT_MS.milliseconds)
                if (receiving[key] == null && partials[key] === done) forget(key)
            } else forget(key)
        }
    }

    private fun forget(key: String, last: Job? = null) {
        accepted.remove(key)
        space.release(key)
        val partial = partials.remove(key) ?: return
        scope.launch {
            last?.join()
            partial.received.close()
            partial.list()
        }
    }

    private suspend fun receiveOrWait(entry: Receiving) {
        val link = entry.link
        try {
            val graceMs = when (receive(entry)) {
                Received.FILES -> return
                Received.NOTHING_YET -> LINK_CHANGE_MS
                Received.OVERTAKEN -> AFTER_OURS_MS
            }
            // A re-offer for this session cancels this wait, whatever link it comes over.
            withTimeoutOrNull(REOFFER_TIMEOUT_MS.milliseconds) {
                while (!link.isClosed) delay(500.milliseconds)
                delay(graceMs.milliseconds)
            }
            throw if (link.isClosed) CodedException(FailureCode.CONNECTION_LOST) else IOException(Texts.get(R.string.error_peer_not_responding, entry.senderName))
        } catch (e: IOException) {
            val lost = e !is SenderGaveUpException && (e !is CodedException || mayPass(e))
            if (!lost || partials[entry.key] == null) throw e
            if (!entry.sender.caps.resume) {
                delay(REASON_MS.milliseconds)
                throw e
            }
            Log.w(TAG, "receive ${entry.key}: interrupted, waiting for the sender to go on", e)
            show(entry, TransferState(Phase.WAITING, Texts.get(R.string.state_reconnecting)))
            delay(RESUME_WAIT_MS.milliseconds)
            throw e
        }
    }

    private fun mayPass(e: CodedException) = e.code == FailureCode.CONNECTION_LOST || e.code == FailureCode.TIMED_OUT

    /** Only the job that still owns the session reports; an abort that won the race already did. */
    private suspend fun fail(entry: Receiving, e: Throwable) {
        val sid = entry.offer.sessionId
        if (!receiving.remove(entry.key, entry)) return
        Log.w(TAG, "receive failed", e)
        val failure = if (e is TimeoutCancellationException) failureOf(sid, FailureCode.TIMED_OUT)
        else failureFor(sid, e, Texts.message(e))
        if (e is CodedException && !mayPass(e)) failed[entry.key] = failure to System.currentTimeMillis()
        finish(entry.key, TransferState(Phase.FAILED, failure.reason))
        if (e is SenderGaveUpException) return
        withContext(NonCancellable) {
            runCatching { withTimeout(2_000.milliseconds) { entry.link.send(failure) } }
        }
    }

    fun onSenderMissed(link: InboundLink, message: BeamOverMessage.NeedHotspot) {
        val running = receiving[sessionKey(link.peer.id, message.sessionId)] ?: return
        if (message.failed != Route.RECEIVER_HOTSPOT || !message.unseen) return
        running.hostedDirect?.let(capabilities::missed)
    }

    /** The sender's last word on the session, also if our end of a broken connection does not show it yet. */
    fun onFailure(link: InboundLink, failure: BeamOverMessage.Failure) {
        val key = sessionKey(link.peer.id, failure.sessionId)
        val running = receiving[key] ?: return
        if (!receiving.remove(key, running)) return
        running.job.cancel()
        forget(key, running.job)
        finish(key, TransferState(Phase.FAILED, Texts.text(failure)))
    }

    private fun finish(key: String, state: TransferState) {
        _incoming.update { list -> list.map { if (it.sessionId == key) it.copy(state = state.copy(check = it.state.check)) else it } }
        clearLater(key)
    }

    private fun clearLater(key: String) = scope.launch {
        delay(5_000.milliseconds)
        _incoming.update { list -> list.filterNot { it.sessionId == key && it.state.isFinished } }
    }

    /** Null if the files may come, else why not. */
    private suspend fun consent(entry: Receiving): FailureCode? {
        val offer = entry.offer
        val key = entry.key
        val sender = entry.sender.id
        if (accepted[key]?.let { repeats(offer, it) } == true) return null
        val total = offer.files.sumOf { it.size }
        val decision = policy.consent(sender, proven = true, total)
        if (decision == Consent.DECLINE) {
            Log.i(TAG, "receive $key: declined by the receive rules (${offer.files.size} files, $total bytes)")
            return FailureCode.DECLINED
        }
        fun noRoom(): FailureCode {
            Log.w(TAG, "receive $key: $total bytes do not fit into the storage")
            // Without a question there is no card yet: the user would never learn why nothing came.
            show(entry, TransferState(Phase.FAILED, Texts.text(FailureCode.NO_SPACE)))
            return FailureCode.NO_SPACE
        }
        if (!space.fits(total)) return noRoom()
        if (decision == Consent.ACCEPT) {
            policy.seen(sender, entry.senderName)
        } else {
            val answer = CompletableDeferred<Answer>()
            answers[key] = answer
            show(entry, TransferState(Phase.ASK, Texts.get(R.string.state_waiting_for_answer)), asking = true)
            val said = try {
                // A sender that disappears while we ask cannot receive the answer anyway.
                withTimeoutOrNull(ASK_TIMEOUT_MS.milliseconds) { untilLinkLost(entry.link, 0L) { answer.await() } } ?: return FailureCode.DECLINED
            } finally {
                answers.remove(key, answer)
            }
            if (!policy.answered(sender, entry.senderName, said, canTrust = true, proven = true)) return FailureCode.DECLINED
        }
        // The storage may have filled up while the question was open, or another offer been accepted.
        if (!space.reserve(key, total)) return noRoom()
        accepted[key] = offer
        return null
    }

    /** Only while it still owns its slot: stale updates never resurrect it. */
    private fun show(entry: Receiving, state: TransferState, asking: Boolean = false) {
        _incoming.update { list ->
            if (receiving[entry.key] !== entry) return@update list
            val card = IncomingTransfer(
                entry.key, entry.senderName, entry.offer.files, state.copy(check = entry.check), listOfNotNull(PeerDirectory.keyOf(entry.sender.id)),
                trustable = asking, blockable = asking,
            )
            if (list.any { it.sessionId == entry.key }) list.map { if (it.sessionId == entry.key) card else it } else list + card
        }
        entry.link.shown()
    }

    private suspend fun receive(entry: Receiving): Received = byRoute.receive(
        entry.link, entry.offer,
        show = { show(entry, it) },
        onHosted = { entry.hostedDirect = it },
        pull = { conduit, note ->
            entry.isPulling = true
            try { pull(entry, conduit, note) } finally { entry.isPulling = false }
        },
    )

    private suspend fun pull(entry: Receiving, conduit: Conduit, note: String?): Long {
        val offer = entry.offer
        val startedAt = SystemClock.elapsedRealtime()
        var millis = 0L
        show(entry, TransferState(Phase.TRANSFERRING, note ?: Texts.get(R.string.state_receiving), 0f, note))
        // Only what the user agreed to: the stream must carry exactly the offered files.
        val expected = offer.files.map { it.name to it.size }
        val onManifest: (List<FileMeta>) -> Unit = { files ->
            if (files.map { it.name to it.size } != expected) throw CodedException(FailureCode.FILES_MISMATCH)
        }
        // Kept until the session is over: files that are complete by then stay and are listed.
        val partial = partials.getOrPut(entry.key) { Partial(entry) }
        val saved = pullFiles(conduit, partial.received, offer.resume, onManifest) { done, total ->
            if (done >= total) millis = SystemClock.elapsedRealtime() - startedAt
            space.missing(entry.key, total - done)
            val fraction = Format.fraction(done, total)
            show(entry, TransferState(Phase.TRANSFERRING, note ?: Texts.percent(fraction), fraction.toFloat(), note))
        }
        partial.list()
        show(entry, TransferState(Phase.DONE, if (saved.size == 1) Texts.get(R.string.state_saved_downloads) else Texts.plural(R.plurals.files_saved_downloads, saved.size, saved.size)))
        return millis
    }

    private fun addToHistory(entry: Receiving, saved: List<Pair<FileMeta, String>>) = history.add(
        ReceivedItem(
            id = entry.key, time = System.currentTimeMillis(), from = entry.senderName,
            files = saved.map { (meta, uri) -> ReceivedFile(meta.name, meta.size, Downloads.safeMime(meta.name, meta.mime), uri) },
        ),
    )
}

private fun sessionKey(peerId: String, sessionId: String) = "$peerId-$sessionId"

/** The same session, key and files. */
private fun repeats(offer: BeamOverMessage.Offer, earlier: BeamOverMessage.Offer): Boolean =
    OfferValidator.sameSession(offer, earlier) && offer.files.map { it.name to it.size } == earlier.files.map { it.name to it.size }
