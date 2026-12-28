package dev.hansholz.beamover.identity

import android.util.Log
import dev.hansholz.beamover.crypto.Crypto
import dev.hansholz.beamover.crypto.KeyPair
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

private const val TAG = "BeamOver"
private const val RETRY_MIN_MS = 200L
private const val RETRY_MAX_MS = 30_000L

/** The key pair that is this device to all others. */
internal class IdentityStore(private val file: SealedFile) {
    /** Another key would make this device a stranger to all others, so a failure that may pass is waited out. */
    suspend fun load(): KeyPair {
        var pause = RETRY_MIN_MS
        while (true) {
            try {
                return loadOrCreate()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "identity not available, trying again in $pause ms", e)
            }
            delay(pause.milliseconds)
            pause = (pause * 2).coerceAtMost(RETRY_MAX_MS)
        }
    }

    /** Throws if that may work later. A new key pair is only returned once it is stored. */
    fun loadOrCreate(): KeyPair {
        val stored = try {
            file.read()?.let { KeyPair.decode(it) ?: throw UndecryptableException("not a key pair") }
        } catch (e: UndecryptableException) {
            Log.w(TAG, "stored identity lost, this device gets a new one", e)
            null
        }
        return stored ?: Crypto.provider.generateKeyPair().also { file.write(it.encode()) }
    }
}
