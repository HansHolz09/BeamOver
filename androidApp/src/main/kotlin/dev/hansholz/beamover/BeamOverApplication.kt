package dev.hansholz.beamover

import android.app.Application
import dev.hansholz.beamover.files.Downloads
import dev.hansholz.beamover.files.History
import dev.hansholz.beamover.ui.theme.Appearance
import dev.hansholz.beamover.ui.theme.RoundedTypefaces
import kotlinx.coroutines.flow.MutableStateFlow

class BeamOverApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        Texts.init(this)
        History.preload(this)
        RoundedTypefaces.preload(this)
        val started = System.currentTimeMillis()
        Thread({ Downloads.removeAbandoned(this, started) }, "beamover-cleanup").apply { isDaemon = true; priority = Thread.MIN_PRIORITY }.start()
    }

    /**
     * Not created in onCreate: the Quick Settings tile also starts the process, and building the engine there would stall
     * its first tap.
     */
    val engine: BeamOverEngine by lazy { BeamOverEngine(this).also { IncomingNotifications(this, it, onScreen).start(it.scope) } }

    internal val onScreen = MutableStateFlow(false)

    val appearance: Appearance by lazy { Appearance(this) }
}
