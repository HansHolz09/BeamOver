package dev.hansholz.beamover.baselineprofile

import android.content.ComponentName
import android.content.Intent
import android.os.Build
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.BySelector
import androidx.test.uiautomator.Configurator
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiObject2
import androidx.test.uiautomator.Until

internal const val BEAMOVER = "dev.hansholz.beamover"
private const val WAIT_MS = 10_000L

internal fun MacrobenchmarkScope.prepare() {
    // The sample transfers move all the time, so the screen never counts as idle.
    Configurator.getInstance().waitForIdleTimeout = 1_000
    val names = buildList {
        if (Build.VERSION.SDK_INT >= 31) addAll(listOf("BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "BLUETOOTH_ADVERTISE"))
        if (Build.VERSION.SDK_INT >= 33) addAll(listOf("NEARBY_WIFI_DEVICES", "POST_NOTIFICATIONS")) else add("ACCESS_FINE_LOCATION")
        if (Build.VERSION.SDK_INT >= 37) add("ACCESS_LOCAL_NETWORK")
    }
    val self = InstrumentationRegistry.getInstrumentation().context.packageName
    for (name in names) device.executeShellCommand("pm grant $BEAMOVER android.permission.$name")
    if (Build.VERSION.SDK_INT >= 37) device.executeShellCommand("pm grant $self android.permission.ACCESS_LOCAL_NETWORK")
}

/** [states]: those of `--es previewUi`, see Diagnostics. */
internal fun MacrobenchmarkScope.open(states: String = "", extras: Intent.() -> Unit = {}) {
    val intent = Intent(Intent.ACTION_MAIN).setComponent(ComponentName(BEAMOVER, "$BEAMOVER.MainActivity"))
    startActivityAndWait(intent.putExtra("previewUi", states).apply(extras))
    find(By.text("Nearby"))
}

internal fun MacrobenchmarkScope.find(what: BySelector): UiObject2 =
    checkNotNull(device.wait(Until.findObject(what), WAIT_MS)) { "not on screen: $what" }

internal fun MacrobenchmarkScope.settle() = device.waitForIdle(1_500)

internal fun MacrobenchmarkScope.tap(what: BySelector) {
    find(what).click()
    settle()
}

internal fun MacrobenchmarkScope.list(): UiObject2 = device.findObjects(By.scrollable(true)).maxBy { it.visibleBounds.height() }
    // Away from the edges, where a swipe would be a system gesture.
    .apply { setGestureMargin(device.displayWidth / 5) }

internal fun MacrobenchmarkScope.scroll(times: Int = 1) = repeat(times) {
    list().fling(Direction.DOWN)
    settle()
    list().fling(Direction.UP)
    settle()
}
