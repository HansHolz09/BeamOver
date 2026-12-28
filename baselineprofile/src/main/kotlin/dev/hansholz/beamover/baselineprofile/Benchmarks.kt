package dev.hansholz.beamover.baselineprofile

import androidx.benchmark.macro.BaselineProfileMode
import androidx.benchmark.macro.CompilationMode
import androidx.benchmark.macro.FrameTimingMetric
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.benchmark.macro.StartupMode
import androidx.benchmark.macro.StartupTimingMetric
import androidx.benchmark.macro.junit4.MacrobenchmarkRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Until
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class StartupBenchmark {
    @get:Rule val rule = MacrobenchmarkRule()

    @Test fun none() = start(CompilationMode.None())

    @Test fun profile() = start(CompilationMode.Partial(BaselineProfileMode.Require))

    @Test fun full() = start(CompilationMode.Full())

    private fun start(mode: CompilationMode) = rule.measureRepeated(
        BEAMOVER, listOf(StartupTimingMetric()), mode, iterations = 20, startupMode = StartupMode.COLD, setupBlock = { prepare(); pressHome() },
    ) { open() }
}

@RunWith(AndroidJUnit4::class)
class FrameBenchmark {
    @get:Rule val rule = MacrobenchmarkRule()

    @Test fun scrollNone() = scroll(CompilationMode.None())
    @Test fun scrollProfile() = scroll(CompilationMode.Partial(BaselineProfileMode.Require))
    @Test fun settingsNone() = settings(CompilationMode.None())
    @Test fun settingsProfile() = settings(CompilationMode.Partial(BaselineProfileMode.Require))
    @Test fun dustNone() = dust(CompilationMode.None())
    @Test fun dustProfile() = dust(CompilationMode.Partial(BaselineProfileMode.Require))

    private fun scroll(mode: CompilationMode) = measure(mode, "history,progress") { scroll(times = 2) }

    private fun settings(mode: CompilationMode) = measure(mode, "") {
        tap(By.textContains("Visible as"))
        find(By.text("Settings"))
        scroll()
        device.pressBack()
        device.wait(Until.gone(By.text("Settings")), 5_000)
    }

    private fun dust(mode: CompilationMode) = measure(mode, "") {
        open { removeExtra("previewUi"); putExtra("previewDust", "clear") }
        Thread.sleep(5_000)
    }

    /** A user sees most animations once per start, not warmed up. */
    private fun measure(mode: CompilationMode, states: String, block: MacrobenchmarkScope.() -> Unit) = rule.measureRepeated(
        BEAMOVER, listOf(FrameTimingMetric()), mode, iterations = 10,
        setupBlock = { prepare(); killProcess(); open(states); settle() }, measureBlock = block,
    )
}
