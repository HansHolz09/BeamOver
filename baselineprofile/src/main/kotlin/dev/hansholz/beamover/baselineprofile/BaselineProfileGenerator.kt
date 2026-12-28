package dev.hansholz.beamover.baselineprofile

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.Until
import kotlin.concurrent.thread
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {
    @get:Rule val rule = BaselineProfileRule()

    @Test fun start() = rule.collect(BEAMOVER, maxIterations = 4, stableIterations = 2) {
        prepare()
        killProcess()
        open()
        // Bluetooth, the LAN and LocalSend come up right behind the first frame.
        settle()
        killProcess()
        open("devices,history")
        settle()
    }

    @Test fun mainScreen() = rule.collect(BEAMOVER, maxIterations = 4, stableIterations = 2) {
        prepare()
        killProcess()
        open("devices,history,ask,connecting,progress,done,failed,known")
        scroll(times = 2)
        open("devices,history,known")
        write()
        files()
        history()
        settings()
    }

    @Test fun dust() = rule.collect(BEAMOVER, maxIterations = 4, stableIterations = 2) {
        prepare()
        killProcess()
        open("devices")
        val start = System.currentTimeMillis()
        open("devices") { removeExtra("previewUi"); putExtra("previewDust", "all") }
        Thread.sleep((DUST_MS - (System.currentTimeMillis() - start)).coerceAtLeast(0))
    }

    /** No journey taps a device in the list: those of the real network appear there, too, and must not get anything. */
    @Test fun receive() = rule.collect(BEAMOVER, maxIterations = 4, stableIterations = 2) {
        prepare()
        killProcess()
        open()
        val other = LocalSendStandIn()
        check(other.findsBeamOver()) { "BeamOver's LocalSend server does not answer; is Wi-Fi on?" }
        var failure: Throwable? = null
        val sending = thread { failure = runCatching { other.send(300_000, 24_000_000) }.exceptionOrNull() }
        tap(By.text("Accept"))
        sending.join()
        failure?.let { throw it }
        // The finished card flies into the history after a few seconds.
        Thread.sleep(6_000)
        device.executeShellCommand("content delete --uri content://media/external/downloads --where \"_display_name LIKE '${LocalSendStandIn.FILE_PREFIX}%'\"")
    }

    private fun MacrobenchmarkScope.write() {
        tap(By.text("Text"))
        tap(By.clazz("android.widget.EditText"))
        tap(By.desc("Bold"))
        device.executeShellCommand("input text BeamOver%sis%squick")
        tap(By.desc("Bold"))
        tap(By.desc("Bulleted list"))
        device.executeShellCommand("input text now")
        if (device.executeShellCommand("dumpsys input_method").contains("mInputShown=true")) device.pressBack()
        tap(By.desc("Clear"))
        settle()
    }

    private fun MacrobenchmarkScope.files() {
        tap(By.text("Files"))
        find(By.text("No files chosen yet."))
        tap(By.text("Text"))
    }

    private fun MacrobenchmarkScope.history() {
        list().scrollUntil(Direction.DOWN, Until.findObject(By.textContains("Dinner at 7")))
        tap(By.textContains("Dinner at 7"))
        find(By.text("Edit & send on"))
        device.pressBack()
        device.wait(Until.gone(By.text("Edit & send on")), 5_000)
        tap(By.desc("Delete"))
        Thread.sleep(1_500)
        scroll()
    }

    private fun MacrobenchmarkScope.settings() {
        tap(By.textContains("Visible as"))
        find(By.text("Settings"))
        scroll()
        list().scrollUntil(Direction.DOWN, Until.findObject(By.text("Devices")))
        tap(By.text("Devices"))
        find(By.text("Forget all devices"))
        tap(By.desc("Back"))
        find(By.text("Settings"))
        device.pressBack()
        device.wait(Until.gone(By.text("Settings")), 5_000)
    }

    private companion object { const val DUST_MS = 21_000L }
}
