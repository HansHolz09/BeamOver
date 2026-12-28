package dev.hansholz.beamover.localsend

import android.content.Context
import android.util.Log
import dev.hansholz.beamover.identity.KeystoreWrappingKey
import dev.hansholz.beamover.identity.SealedFile
import dev.hansholz.beamover.identity.UndecryptableException
import java.io.File

/**
 * The RSA key is a software key, wrapped by an AndroidKeyStore AES key: Conscrypt signs handshakes with whatever padding
 * the TLS version needs, and a keystore key restricted to fewer purposes makes them fail on some devices.
 */
internal class LsIdentityStore(context: Context) {
    private val dir = File(context.noBackupFilesDir, "localsend")
    private val certificateFile = File(dir, "certificate.der")
    private val keyFile = SealedFile(File(dir, "key.bin"), KeystoreWrappingKey("beamover-localsend-identity"))

    fun loadOrCreate(): LsIdentity {
        var replace = true
        try {
            load()?.let { return it }
        } catch (e: Exception) {
            // The keystore may answer again on the next start: the stored identity stays, ours is for this run only.
            replace = e is UndecryptableException
            Log.w(LS_TAG, "stored identity unreadable, using a new one (replaced=$replace)", e)
        }
        val created = LsIdentity.create()
        if (replace) runCatching { save(created) }.onFailure { Log.w(LS_TAG, "identity not saved; the fingerprint changes on the next start", it) }
        Log.i(LS_TAG, "new identity ${created.fingerprint}")
        return created
    }

    private fun load(): LsIdentity? {
        if (!certificateFile.isFile) return null
        val pkcs8 = keyFile.read() ?: return null
        val certificate = certificateFile.readBytes()
        return runCatching { LsIdentity.restore(certificate, pkcs8) }.getOrElse { throw UndecryptableException("no valid identity", it) }
    }

    private fun save(identity: LsIdentity) {
        keyFile.write(identity.privateKeyPkcs8)
        SealedFile.writeDurably(certificateFile, identity.certificateDer)
    }
}
