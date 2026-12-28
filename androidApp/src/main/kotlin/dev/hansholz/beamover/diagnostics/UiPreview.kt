package dev.hansholz.beamover.diagnostics

import android.content.Context
import android.content.Intent
import android.util.Log
import dev.hansholz.beamover.BeamOverApplication
import dev.hansholz.beamover.R
import dev.hansholz.beamover.Texts
import dev.hansholz.beamover.ble.NearbyPeer
import dev.hansholz.beamover.core.DeviceKind
import dev.hansholz.beamover.core.DeviceRule
import dev.hansholz.beamover.core.FileMeta
import dev.hansholz.beamover.core.KnownDevice
import dev.hansholz.beamover.core.KnownDevices
import dev.hansholz.beamover.core.Platform
import dev.hansholz.beamover.core.Route
import dev.hansholz.beamover.files.ReceivedFile
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.transfer.CodeCheck
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.transfer.TransferState
import dev.hansholz.beamover.ui.OutgoingSend
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Sample devices, cards and history entries that exist only on screen: docs/TECHNICAL.md, "Diagnostics". */
object UiPreview {
    private const val PREVIEW = "dust-preview-"
    private var job: Job? = null

    val incoming = MutableStateFlow<List<IncomingTransfer>>(emptyList())
    val history = MutableStateFlow<List<ReceivedItem>>(emptyList())
    val peers = MutableStateFlow<List<NearbyPeer>>(emptyList())
    val outgoing = MutableStateFlow<Map<String, TransferState>>(emptyMap())
    val known = MutableStateFlow(KnownDevices())

    fun setRule(key: String, rule: DeviceRule): Boolean {
        if (!key.contains(PREVIEW, ignoreCase = true)) return false
        known.update { all -> all.find(key)?.let { all.with(key, it.name, rule, it.lastMillis) } ?: all }
        return true
    }

    fun forgetDevice(key: String): Boolean {
        if (!key.contains(PREVIEW, ignoreCase = true)) return false
        known.update { it.without(key) }
        return true
    }

    internal fun send(key: String) = if (key.startsWith(PREVIEW)) OutgoingSend(0, 140_000_000) else null

    fun removeEntry(id: String): Boolean {
        if (!id.startsWith(PREVIEW)) return false
        history.update { list -> list.filterNot { it.id == id } }
        return true
    }

    /** Only while the test hooks are on. */
    fun read(context: Context, intent: Intent) {
        intent.getStringExtra("previewUi")?.let { states ->
            job?.cancel()
            job = MainScope().launch { showUiPreview(states.split(',').map(String::trim).toSet()) }
        }
        intent.removeExtra("previewUi")
        if (!intent.hasExtra("previewDust")) return
        val mode = intent.getStringExtra("previewDust") ?: if (intent.getBooleanExtra("previewDust", false)) "all" else return
        intent.removeExtra("previewDust") // recreating the activity must not run it again
        job?.cancel()
        // The sample card comes from a device on screen, so it can assemble out of its bubble.
        val senders = { peers.value.ifEmpty { (context.applicationContext as BeamOverApplication).engine.peers.value }.map { it.key } }
        job = MainScope().launch { runDustPreview(mode, senders) }
    }

    private suspend fun runDustPreview(mode: String, senders: () -> List<String>) {
        fun log(step: String) = Log.i(TEST_TAG, "previewDust: $step")
        fun text(n: Int) = ReceivedItem("$PREVIEW$n", System.currentTimeMillis() - n * 60_000L, "Preview", plain = "Dust preview $n: a sample text that exists only on screen.")
        fun card(id: String, state: TransferState) = IncomingTransfer(id, "Preview", listOf(FileMeta("preview-$id.jpg", 4_200_000, "image/jpeg")), state, senders())
        suspend fun step(gapMs: Long) = delay(gapMs.milliseconds)
        log("start $mode")
        history.value = (1..6).map(::text)
        step(1_500)
        if (mode == "all" || mode == "fly" || mode == "assemble") {
            val id = "${PREVIEW}card"
            log("fire assemble")
            incoming.value = listOf(card(id, TransferState(Phase.TRANSFERRING, "60 %", 0.6f)))
            step(if (mode == "assemble") 3_000 else 1_500)
            incoming.value = listOf(card(id, TransferState(Phase.DONE, Texts.get(R.string.state_saved_downloads))))
            history.update { listOf(ReceivedItem(id, System.currentTimeMillis(), "Preview", files = listOf(ReceivedFile("preview.jpg", 4_200_000, "image/jpeg", "content://invalid/preview")))) + it }
            step(2_000)
            log("fire fly")
            incoming.value = emptyList()
            step(3_000)
        }
        if (mode == "all" || mode == "failed") {
            val id = "${PREVIEW}failed"
            incoming.value = listOf(card(id, TransferState(Phase.FAILED, Texts.get(R.string.state_cancelled))))
            step(2_000)
            log("fire failed")
            incoming.value = emptyList()
            step(3_000)
        }
        if (mode == "all" || mode == "delete") {
            log("fire delete")
            removeEntry("${PREVIEW}2")
            step(3_000)
        }
        if (mode == "all" || mode == "clear") {
            log("fire clear")
        }
        history.value = emptyList()
        step(3_000)
        log("done")
    }

    private suspend fun showUiPreview(states: Set<String>) {
        Log.i(TEST_TAG, "previewUi: ${states.joinToString()}")
        val devices = listOf(
            NearbyPeer("${PREVIEW}a", "Pixel 10 Pro", Platform.ANDROID, null),
            NearbyPeer("${PREVIEW}b", "Anna’s iPhone", Platform.IOS, null),
            NearbyPeer("${PREVIEW}c", "MacBook Air", Platform.IOS, null, kind = DeviceKind.COMPUTER),
            NearbyPeer("${PREVIEW}d", "Pixel Tablet", Platform.ANDROID, null, kind = DeviceKind.TABLET),
            NearbyPeer("${PREVIEW}e", "Galaxy S26", Platform.ANDROID, null),
            NearbyPeer("${PREVIEW}f", "Work Mac", Platform.IOS, null, kind = DeviceKind.COMPUTER),
        )
        val photos = listOf(FileMeta("Alps 01.jpg", 18_400_000, "image/jpeg"), FileMeta("Alps 02.jpg", 21_700_000, "image/jpeg"))
        fun card(id: String, from: String, state: TransferState) = IncomingTransfer("$PREVIEW$id", from, photos, state)
        peers.value = if ("devices" in states) devices else emptyList()
        val now = System.currentTimeMillis()
        known.value = if ("known" !in states) KnownDevices() else KnownDevices(listOf(
            KnownDevice("${PREVIEW}k1", "Anna’s iPhone", DeviceRule.ACCEPT, now - 120_000),
            KnownDevice("${PREVIEW}k2", "MacBook Air", DeviceRule.ACCEPT, now - 3_600_000),
            KnownDevice(KnownDevices.localSendKey("${PREVIEW}k3"), "Office PC", DeviceRule.ASK, now - 86_400_000),
            KnownDevice("${PREVIEW}k4", "", DeviceRule.ACCEPT, 0),
            KnownDevice(KnownDevices.localSendKey("${PREVIEW}k5"), "Unknown laptop", DeviceRule.BLOCK, now - 7_200_000),
        ))
        history.value = if ("history" !in states) emptyList() else listOf(
            ReceivedItem(
                "${PREVIEW}h1", now - 60_000, "Anna’s iPhone", plain = "Dinner at 7? The table is booked under BeamOver.",
                html = "<p><b>Dinner at 7?</b> The table is booked under <i>BeamOver</i>.</p>",
            ),
            ReceivedItem(
                "${PREVIEW}h2", now - 26 * 3_600_000, "MacBook Air", // yesterday or the day before: shows with its day
                files = listOf(
                    ReceivedFile("Alps 01.jpg", 18_400_000, "image/jpeg", "content://invalid/1"),
                    ReceivedFile("Route.pdf", 840_000, "application/pdf", "content://invalid/2"),
                    ReceivedFile("Summit.mp4", 96_000_000, "video/mp4", "content://invalid/3"),
                ),
            ),
            ReceivedItem("${PREVIEW}h3", now - 9 * 86_400_000L, "Pixel Tablet", plain = "https://github.com/HansHolz09/BeamOver"), // with its date
        )
        val question = TransferState(Phase.ASK, Texts.get(R.string.state_waiting_for_answer), check = CodeCheck("123456"))
        val connecting = TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting))
        var progress = 0.3f
        var step = 0
        while (true) {
            val moving = TransferState(Phase.TRANSFERRING, Texts.get(R.string.state_receiving), progress)
            outgoing.value = if ("devices" !in states) emptyMap() else mapOf(
                devices[2].key to TransferState(Phase.CONNECTING, Texts.get(R.string.state_connecting), check = CodeCheck("123456", isNamesake = true)),
                devices[3].key to moving.copy(check = CodeCheck("234567")),
                devices[4].key to TransferState(Phase.DONE, Texts.get(R.string.state_sent)),
                devices[5].key to TransferState(Phase.FAILED, Texts.get(R.string.state_timed_out)),
            )
            incoming.value = buildList {
                if ("ask" in states) add(card("ask", "Anna’s iPhone", question).copy(trustable = true, blockable = true))
                if ("answered" in states) add(card("answered", "Pixel 10 Pro", when (step / 8 % 3) { 0 -> question; 1 -> connecting; else -> moving }))
                if ("connecting" in states) add(card("connecting", "Pixel 10 Pro", connecting))
                if ("progress" in states) add(card("progress", "MacBook Air", moving))
                if ("done" in states) add(card("done", "Pixel Tablet", TransferState(Phase.DONE, Texts.get(R.string.state_saved_downloads))))
                if ("failed" in states) add(card("failed", "Galaxy S26", TransferState(Phase.FAILED, Texts.get(R.string.state_cancelled))))
            }
            delay(250.milliseconds)
            step++
            progress = if (progress >= 0.9f) 0.3f else progress + 0.01f
        }
    }
}
