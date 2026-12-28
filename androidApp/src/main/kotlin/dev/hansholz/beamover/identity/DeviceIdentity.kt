package dev.hansholz.beamover.identity

import android.content.Context
import android.os.Build
import android.provider.Settings
import androidx.core.content.edit
import dev.hansholz.beamover.crypto.DeviceId
import dev.hansholz.beamover.crypto.KeyPair
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class DeviceIdentity(private val context: Context, scope: CoroutineScope) {
    private val prefs = context.getSharedPreferences("identity", Context.MODE_PRIVATE)

    /** [id] is the public key's. */
    class Keys internal constructor(val pair: KeyPair) {
        val id: String = DeviceId.of(pair.publicKey)
    }

    private val loading = scope.async(Dispatchers.IO) {
        Keys(IdentityStore(SealedFile(File(context.noBackupFilesDir, "identity/key.bin"), KeystoreWrappingKey("beamover-identity"))).load())
    }

    /** Nothing goes on the air before: there is no stand-in for the id. */
    suspend fun ready(): Keys = loading.await()

    /** Only after [ready]. */
    @OptIn(ExperimentalCoroutinesApi::class)
    val keys: Keys get() = loading.getCompleted()

    private val _name = MutableStateFlow(customName ?: systemName())
    val name: StateFlow<String> = _name

    val customName: String? get() = prefs.getString("name", null)?.takeIf { it.isNotBlank() }

    fun setCustomName(value: String?) {
        prefs.edit { putString("name", value?.trim()?.takeIf { it.isNotEmpty() }) }
        _name.value = customName ?: systemName()
    }

    fun refresh() { _name.value = customName ?: systemName() }

    fun systemName(): String {
        val resolver = context.contentResolver
        return listOfNotNull(
            runCatching { Settings.Global.getString(resolver, Settings.Global.DEVICE_NAME) }.getOrNull(),
            runCatching { Settings.Secure.getString(resolver, "bluetooth_name") }.getOrNull(),
        ).firstOrNull { it.isNotBlank() }?.trim()
            ?: "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}"
    }
}
