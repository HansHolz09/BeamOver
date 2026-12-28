package dev.hansholz.beamover.identity

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** The key that protects a [SealedFile]. Either call may fail for a moment: the keystore is another process. */
internal interface WrappingKey {
    /** Null only if there certainly is none. */
    fun find(): SecretKey?
    fun create(): SecretKey
}

/** What a [SealedFile] holds can never be read again. */
internal class UndecryptableException(message: String, cause: Throwable? = null) : IOException(message, cause)

/** A small secret in a file that is worthless without its [WrappingKey]. Layout: `[length of iv][iv][sealed]`. */
internal class SealedFile(private val file: File, private val key: WrappingKey) {
    /**
     * Null if there is no such file. Any exception but [UndecryptableException] may pass: the content must not be
     * replaced because of it.
     */
    fun read(): ByteArray? {
        if (!file.isFile) return null
        val stored = file.readBytes()
        val ivLength = stored.firstOrNull()?.toInt() ?: 0
        if (ivLength !in 12..16 || stored.size < 1 + ivLength + TAG_BITS / 8) throw UndecryptableException("damaged file")
        val key = key.find() ?: throw UndecryptableException("its key is gone")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, stored, 1, ivLength))
        return try {
            cipher.doFinal(stored, 1 + ivLength, stored.size - 1 - ivLength)
        } catch (e: AEADBadTagException) {
            throw UndecryptableException("sealed with another key", e)
        }
    }

    /** On the disk when this returns. */
    fun write(content: ByteArray) {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, key.find() ?: key.create())
        } catch (_: GeneralSecurityException) {
            cipher.init(Cipher.ENCRYPT_MODE, key.create()) // nothing depends on the old one any more
        }
        val iv = cipher.iv
        writeDurably(file, byteArrayOf(iv.size.toByte()) + iv + cipher.doFinal(content))
    }

    companion object {
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val TAG_BITS = 128

        /** Either the old or the new content survives a crash, never a part. */
        fun writeDurably(target: File, bytes: ByteArray) {
            target.parentFile?.mkdirs()
            val temp = File(target.parentFile, target.name + ".tmp")
            FileOutputStream(temp).use {
                it.write(bytes)
                it.fd.sync()
            }
            if (!temp.renameTo(target)) {
                temp.delete()
                throw IOException("cannot write ${target.name}")
            }
        }
    }
}

internal class KeystoreWrappingKey(private val alias: String) : WrappingKey {
    override fun find(): SecretKey? =
        KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }.getKey(alias, null) as? SecretKey

    override fun create(): SecretKey = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE).run {
        init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build(),
        )
        generateKey()
    }

    private companion object {
        const val ANDROID_KEY_STORE = "AndroidKeyStore"
    }
}
