package dev.hansholz.beamover

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.core.content.IntentCompat
import dev.hansholz.beamover.diagnostics.Diagnostics
import dev.hansholz.beamover.diagnostics.TestSendHook
import dev.hansholz.beamover.files.ClipIntake
import dev.hansholz.beamover.files.FileSelection
import dev.hansholz.beamover.files.PickedFiles
import dev.hansholz.beamover.ui.BeamOverApp
import dev.hansholz.beamover.ui.ProvideHaptics
import dev.hansholz.beamover.ui.theme.BeamOverTheme
import kotlinx.coroutines.flow.MutableStateFlow

sealed interface SharedContent {
    data class Text(val html: String) : SharedContent
    /** Already handed to [FileSelection.importShared]. */
    data class Files(val uris: List<Uri>) : SharedContent
}

class MainActivity : ComponentActivity() {
    private val app get() = application as BeamOverApplication
    private val engine get() = app.engine
    private val shared = MutableStateFlow<SharedContent?>(null)

    private companion object {
        var visible = 0
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // Reopened from Recents, a finished BeamOver gets its old intent once more: that share is done.
        if (savedInstanceState == null && intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY == 0) handle(intent)
        Diagnostics.readLaunchExtras(this, intent)
        TestSendHook.run(this, engine, intent)
        setContent {
            val dynamicColor by app.appearance.dynamicColor.collectAsState()
            BeamOverTheme(dynamicColor) {
                ProvideHaptics(engine.settings.hapticFeedback) {
                    BeamOverApp(engine = engine, appearance = app.appearance, shared = shared)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
        Diagnostics.readLaunchExtras(this, intent)
        TestSendHook.run(this, engine, intent)
    }

    override fun onStart() {
        super.onStart()
        visible++
        app.onScreen.value = true
        // On screen, so Android allows starting the foreground service.
        if (engine.settings.backgroundReceive.value) BeamOverService.start(this)
        engine.identity.refresh()
        engine.localSend.setVisible(true)
        engine.lan.setVisible(true)
    }

    override fun onStop() {
        super.onStop()
        visible--
        // A rotation only swaps the activity: BeamOver stays on screen.
        if (visible == 0 && !isChangingConfigurations) app.onScreen.value = false
        // A second instance (launched from an intent) starts before this one stops and has already asked for the scan:
        // only the last visible instance may pause it.
        if (visible == 0) {
            engine.ble.pauseScanning()
            engine.localSend.setVisible(false)
            engine.lan.setVisible(false)
            if (!isChangingConfigurations && !BeamOverService.isRunning) engine.ble.hide()
        }
        // The process may be killed from this point on.
        engine.history.flush()
    }

    private fun handle(intent: Intent?) {
        intent ?: return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.takeIf { it.allowed() }
                val text = if (stream != null) null
                else ClipIntake.html(intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(), intent.getStringExtra(Intent.EXTRA_HTML_TEXT))
                shared.value = when {
                    stream != null -> files(listOf(stream))
                    text != null -> SharedContent.Text(text)
                    else -> clipUris(intent)?.let(::files)
                }
            }
            Intent.ACTION_PROCESS_TEXT -> {
                ClipIntake.html(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString(), null)
                    ?.let { shared.value = SharedContent.Text(it) }
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                val uris = IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?.filter { it.allowed() }?.takeIf { it.isNotEmpty() } ?: clipUris(intent)
                if (!uris.isNullOrEmpty()) shared.value = files(uris)
                else ClipIntake.html(intent.getCharSequenceArrayListExtra(Intent.EXTRA_TEXT)?.joinToString("\n"), null)
                    ?.let { shared.value = SharedContent.Text(it) }
            }
        }
    }

    /** The grant for shared Uris ends with this activity. */
    private fun files(uris: List<Uri>): SharedContent.Files {
        engine.selection.importShared(uris)
        return SharedContent.Files(uris)
    }

    private fun clipUris(intent: Intent): List<Uri>? {
        val clip = intent.clipData ?: return null
        return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri?.takeIf { u -> u.allowed() } }.takeIf { it.isNotEmpty() }
    }

    private fun Uri.allowed() = PickedFiles.isShareable(this@MainActivity, this)
}
