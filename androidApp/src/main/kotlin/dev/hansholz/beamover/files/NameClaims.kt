package dev.hansholz.beamover.files

import android.provider.MediaStore
import dev.hansholz.beamover.core.Format
import java.util.concurrent.ConcurrentHashMap

/**
 * Files of the same name are created at once and would all find it free. MediaStore's own numbering breaks types it
 * doesn't know ("name.bin (1)").
 */
internal class NameClaims {
    private val claimed = ConcurrentHashMap.newKeySet<String>()

    inner class Claim(val name: String, private val key: String) {
        fun release() { claimed.remove(key) }
    }

    fun claim(folder: String, name: String, taken: (String) -> Boolean): Claim {
        for (n in 1..999) {
            val candidate = if (n == 1) name else Format.numbered(name, n)
            val key = (folder + candidate).lowercase() // the storage does not tell cases apart
            if (!claimed.add(key)) continue
            if (!taken(candidate)) return Claim(candidate, key)
            claimed.remove(key)
        }
        return Claim(name, "") // MediaStore finds something
    }
}
