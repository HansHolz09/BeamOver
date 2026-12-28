package dev.hansholz.beamover.diagnostics

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import dev.hansholz.beamover.BeamOverEngine
import dev.hansholz.beamover.BuildConfig
import dev.hansholz.beamover.files.FileSource
import dev.hansholz.beamover.files.PickedFile
import dev.hansholz.beamover.transfer.Phase
import dev.hansholz.beamover.transfer.TransferState
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

internal const val TEST_TAG = "BeamOverTest"

/** Sends and cancels by launch extras, for tests with real devices: docs/TECHNICAL.md, "Diagnostics". */
object TestSendHook {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun run(context: Context, engine: BeamOverEngine, intent: Intent?) {
        if (!BuildConfig.TEST_HOOKS || intent == null) return
        intent.getIntExtra("testCancelIncomingAfterMs", -1).takeIf { it >= 0 }?.let { cancelIncoming(engine, it.toLong()) }
        intent.removeExtra("testCancelIncomingAfterMs")
        val text = intent.getStringExtra("testSendText")
        val name = intent.getStringExtra("testSendFile") ?: if (text != null) "text" else return
        val target = intent.getStringExtra("testSendTo") ?: return
        val repeats = intent.getIntExtra("testSendRepeat", 1).coerceAtLeast(1)
        val gapMs = intent.getIntExtra("testSendGap", 3).coerceAtLeast(0) * 1000L
        val cancelAfterMs = intent.getIntExtra("testCancelAfterMs", -1).toLong()
        intent.removeExtra("testSendFile") // recreating the activity must not send again
        intent.removeExtra("testSendText")
        val file = File(context.filesDir, name).takeIf { it.isFile || text != null } ?: run { Log.w(TEST_TAG, "test send: no file $name"); return }
        val picked = PickedFile(Uri.fromFile(file), file.name, file.length(), null, FileSource.of(file))
        scope.launch {
            var failures = 0
            for (run in 1..repeats) {
                val deadline = SystemClock.elapsedRealtime() + 60_000
                var peer = engine.peers.value.firstOrNull { it.name == target }
                while (peer == null && SystemClock.elapsedRealtime() < deadline) {
                    delay(200.milliseconds)
                    peer = engine.peers.value.firstOrNull { it.name == target }
                }
                if (peer == null) { Log.w(TEST_TAG, "test send: $target not found"); return@launch }
                Log.i(TEST_TAG, "test send #$run: ${file.name} (${file.length()} bytes) to $target")
                // The ring of an earlier send stays for a few seconds.
                while (engine.outgoing.value[peer.key] != null) delay(100.milliseconds)
                val started = SystemClock.elapsedRealtime()
                var flowing: Long? = null
                if (text != null) engine.sendText(peer, text, null) else engine.sendFiles(peer, listOf(picked))
                var final: TransferState? = null
                var cancelled = false
                while (final == null) {
                    delay(20.milliseconds)
                    val state = engine.outgoing.value[peer.key]
                    if (flowing == null && state?.phase == Phase.TRANSFERRING) flowing = SystemClock.elapsedRealtime() - started
                    val since = flowing
                    if (cancelAfterMs >= 0 && since != null && !cancelled && SystemClock.elapsedRealtime() - started - since >= cancelAfterMs) {
                        cancelled = true
                        Log.i(TEST_TAG, "test send #$run: cancelling")
                        engine.cancel(peer.key)
                    }
                    if (state?.isFinished == true) final = state
                }
                val total = SystemClock.elapsedRealtime() - started
                val ok = final.phase == Phase.DONE
                if (!ok) failures++
                val rate = flowing?.let { total - it }?.takeIf { it > 0 }?.let { "%.1f".format(file.length() / 1000.0 / it) } ?: "-"
                val start = flowing?.let { "%.2f".format(it / 1000.0) } ?: "-"
                Log.i(TEST_TAG, "test send #$run: ${if (ok) "ok" else "FAILED"} start $start s, total ${"%.2f".format(total / 1000.0)} s, $rate MB/s, ${final.detail}")
                if (run < repeats) {
                    while (engine.outgoing.value[peer.key] != null) delay(100.milliseconds)
                    delay(gapMs.milliseconds)
                }
            }
            Log.i(TEST_TAG, "test send: ${repeats - failures}/$repeats ok")
        }
    }

    private fun cancelIncoming(engine: BeamOverEngine, afterMs: Long) {
        scope.launch {
            val since = HashMap<String, Long>()
            while (true) {
                delay(50.milliseconds)
                for ((sessionId, _, _, state) in engine.incoming.value) {
                    if (state.phase != Phase.TRANSFERRING) continue
                    val start = since.getOrPut(sessionId) { SystemClock.elapsedRealtime() }
                    if (start >= 0 && SystemClock.elapsedRealtime() - start >= afterMs) {
                        since[sessionId] = -1
                        Log.i(TEST_TAG, "test receive $sessionId: cancelling")
                        engine.cancelIncoming(sessionId)
                    }
                }
            }
        }
    }
}
