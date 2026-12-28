package dev.hansholz.beamover

import android.annotation.SuppressLint
import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.text.format.Formatter
import android.util.Log
import androidx.annotation.PluralsRes
import androidx.annotation.StringRes
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.DeadEnd
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.RouteNote
import dev.hansholz.beamover.core.ValidationError
import dev.hansholz.beamover.files.FileCopy
import dev.hansholz.beamover.files.FileLostException
import dev.hansholz.beamover.net.wifi.DeclinedException
import dev.hansholz.beamover.net.wifi.UnavailableException
import java.io.IOException
import java.text.NumberFormat
import java.util.Locale

/** Resolved on every call, so it follows the app language, also when it is changed in the system settings. */
@SuppressLint("StaticFieldLeak") // the application context: it lives as long as the process
internal object Texts {
    @Volatile private var app: Context? = null

    fun init(context: Context) {
        app = context.applicationContext
    }

    /** Without [init] (JVM unit tests) there are no resources: the id stands in for the text. */
    fun get(@StringRes id: Int, vararg args: Any): String = app?.getString(id, *args) ?: "#$id"

    fun plural(@PluralsRes id: Int, count: Int, vararg args: Any): String =
        app?.resources?.getQuantityString(id, count, *args) ?: "#$id"

    val locale: Locale get() = app?.resources?.configuration?.locales?.get(0) ?: Locale.getDefault()

    fun text(code: FailureCode): String = get(
        when (code) {
            FailureCode.DECLINED -> R.string.failure_declined
            FailureCode.CANCELLED_BY_RECEIVER -> R.string.failure_cancelled_by_receiver
            FailureCode.CANCELLED_BY_SENDER -> R.string.failure_cancelled_by_sender
            FailureCode.TIMED_OUT -> R.string.state_timed_out
            FailureCode.CONNECTION_LOST -> R.string.failure_connection_lost
            FailureCode.BUSY -> R.string.failure_busy
            FailureCode.NO_DIRECT_CONNECTION -> R.string.failure_no_direct_connection
            FailureCode.WRONG_DEVICE -> R.string.failure_wrong_device
            FailureCode.CONTINUED_IN_APP -> R.string.failure_continued_in_app
            FailureCode.FILES_MISMATCH -> R.string.failure_files_mismatch
            FailureCode.INVALID_OFFER -> R.string.failure_invalid_offer
            FailureCode.INVALID_FILE_LIST -> R.string.failure_invalid_file_list
            FailureCode.INVALID_CHANNEL -> R.string.failure_invalid_channel
            FailureCode.MISSING_ADDRESS -> R.string.failure_missing_address
            FailureCode.INVALID_PORT -> R.string.failure_invalid_port
            FailureCode.INVALID_ADDRESS -> R.string.failure_invalid_address
            FailureCode.MISSING_WIFI -> R.string.failure_missing_wifi
            FailureCode.INVALID_WIFI -> R.string.failure_invalid_wifi
            FailureCode.INVALID_WIFI_PASSWORD -> R.string.failure_invalid_wifi_password
            FailureCode.NO_SPACE -> R.string.failure_no_space
            FailureCode.NOT_SAVED -> R.string.failure_not_saved
        },
    )

    fun text(error: ValidationError): String = text(error.failure)

    fun text(note: RouteNote): String = get(
        when (note) {
            RouteNote.BLUETOOTH -> R.string.route_bluetooth
            RouteNote.BLUETOOTH_SLOW -> R.string.route_bluetooth_slow
        },
    )

    fun text(end: DeadEnd, peerName: String): String = when (end) {
        DeadEnd.NOT_SAME_WIFI -> get(R.string.deadend_not_same_wifi)
        DeadEnd.WIFI_OFF -> get(R.string.deadend_wifi_off)
        DeadEnd.PEER_WIFI_OFF -> get(R.string.deadend_peer_wifi_off, peerName)
        DeadEnd.FILES_TOO_LARGE -> get(R.string.deadend_files_too_large, peerName)
        DeadEnd.NO_CONNECTION -> get(R.string.deadend_no_connection, peerName)
    }

    /** Our own wording for a code we know, else the text the peer sent. */
    fun text(failure: BeamOverMessage.Failure): String = failure.failureCode?.let(::text) ?: failure.reason.take(120)

    fun error(e: Throwable, fallback: String): String {
        val chain = generateSequence(e) { it.cause }.take(8).toList()
        chain.firstNotNullOfOrNull { it as? FileLostException }?.let { return it.message ?: lostFiles(it.fileNames) }
        return if (FileCopy.isLostAccess(e)) lostFiles(emptyList(), 1) else fallback
    }

    /**
     * Texts of the system or a library ("ECONNRESET (Connection reset by peer)") are not for users: they only go to the
     * log.
     */
    fun message(e: Throwable, fallback: String = get(R.string.state_failed)): String {
        val ours = e is UserFacing || e is CodedException || e is FileLostException || e is UnavailableException ||
            e is DeclinedException || e.javaClass == IOException::class.java
        e.message?.takeIf { ours }?.let { return it }
        Log.w("BeamOver", "not shown to the user: $e")
        return fallback
    }

    fun lostFiles(names: List<String>, unnamed: Int = 0): String {
        val count = names.size + unnamed
        return when {
            names.size == 1 && unnamed == 0 -> get(R.string.error_file_lost, names[0])
            count <= 1 -> get(R.string.error_file_lost_generic)
            else -> plural(R.plurals.error_files_lost, count, count)
        }
    }

    fun percent(fraction: Double): String = NumberFormat.getPercentInstance(locale).format(fraction)
}

internal object Formats {
    fun bytes(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, bytes.coerceAtLeast(0))

    /** "1 GB" for a round size, where [bytes] would say "1.0 GB". */
    fun roundBytes(context: Context, bytes: Long): String = bytes(context, bytes).replace(Regex("[.,٫]0+(?=\\D|$)"), "")

    fun duration(locale: Locale, seconds: Int): String {
        val format = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT)
        return when {
            seconds < 60 -> format.format(Measure(seconds, MeasureUnit.SECOND))
            seconds < 3_600 -> format.format(Measure((seconds + 30) / 60, MeasureUnit.MINUTE))
            else -> format.formatMeasures(Measure(seconds / 3_600, MeasureUnit.HOUR), Measure((seconds % 3_600) / 60, MeasureUnit.MINUTE))
        }
    }

    fun percent(locale: Locale, fraction: Float): String = NumberFormat.getPercentInstance(locale).format(fraction.toDouble())
}
