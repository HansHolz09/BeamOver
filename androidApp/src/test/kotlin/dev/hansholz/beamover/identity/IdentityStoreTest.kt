package dev.hansholz.beamover.identity

import java.io.File
import java.io.IOException
import java.security.ProviderException
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import kotlin.io.path.createTempDirectory
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/** With a key in memory instead of the Android keystore. */
class IdentityStoreTest {
    private class MemoryKey : WrappingKey {
        var key: SecretKey? = null
        @Volatile var isDown = false
        override fun find(): SecretKey? = if (isDown) throw ProviderException("keystore restarting") else key
        override fun create(): SecretKey = if (isDown) throw ProviderException("keystore restarting")
        else KeyGenerator.getInstance("AES").apply { init(256) }.generateKey().also { key = it }
    }

    private val directory = createTempDirectory("identity").toFile()
    private val file = File(directory, "identity/key.bin")
    private val key = MemoryKey()
    private val sealed get() = SealedFile(file, key)
    private fun identity() = IdentityStore(sealed).loadOrCreate().encode()

    @AfterTest fun clean() { directory.deleteRecursively() }

    @Test fun theSameIdentityAfterARestart() {
        val first = identity()
        assertContentEquals(first, identity())
        val stored = file.readBytes()
        assertFalse(String(stored, Charsets.ISO_8859_1).contains(String(first, 0, 16, Charsets.ISO_8859_1)), "the key is not readable in the file")
        assertEquals(listOf("key.bin"), file.parentFile.list()?.toList())
    }

    @Test fun aKeystoreThatFailsForAMomentCostsNoIdentity() = runBlocking {
        val first = identity()
        key.isDown = true
        assertFailsWith<ProviderException> { identity() }
        val loading = async { IdentityStore(sealed).load() }
        delay(300)
        key.isDown = false
        assertContentEquals(first, withTimeout(5.seconds) { loading.await() }.encode())
    }

    @Test fun nothingIsHandedOutThatIsNotStored() {
        key.isDown = true
        assertFailsWith<ProviderException> { identity() }
        assertFalse(file.exists())
    }

    @Test fun whatCanNeverBeReadAgainIsReplaced() {
        val seen = mutableListOf(identity())
        fun assertNew() {
            val next = identity()
            seen.forEach { assertFalse(it.contentEquals(next)) }
            assertContentEquals(next, identity())
            seen += next
        }
        key.key = null
        assertNew()
        key.create()
        assertNew()
        file.writeBytes(file.readBytes().also { it[it.size - 1] = (it.last() + 1).toByte() })
        assertNew()
        file.writeBytes(byteArrayOf(12, 1, 2))
        assertNew()
        sealed.write(ByteArray(5))
        assertNew()
    }

    @Test fun sealedFilesTellMissingFromUnreadable() {
        assertNull(sealed.read())
        sealed.write(byteArrayOf(1, 2, 3))
        assertContentEquals(byteArrayOf(1, 2, 3), sealed.read())
        key.key = null
        assertFailsWith<UndecryptableException> { sealed.read() }
        file.writeBytes(ByteArray(0))
        assertFailsWith<IOException> { sealed.read() }
    }
}
