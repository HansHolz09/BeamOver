package dev.hansholz.beamover.core

import java.io.ByteArrayOutputStream
import java.util.zip.Deflater
import java.util.zip.Inflater

actual object Compression {
    actual fun deflate(data: ByteArray): ByteArray? = runCatching {
        val deflater = Deflater(6, true)
        try {
            deflater.setInput(data); deflater.finish()
            val out = ByteArrayOutputStream(data.size / 2 + 64)
            val buf = ByteArray(16 * 1024)
            while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
            out.toByteArray()
        } finally { deflater.end() }
    }.getOrNull()

    actual fun inflate(data: ByteArray, maxSize: Int): ByteArray? = runCatching {
        val inflater = Inflater(true)
        try {
            inflater.setInput(data)
            val out = ByteArrayOutputStream(data.size * 3)
            val buf = ByteArray(16 * 1024)
            while (!inflater.finished()) {
                val n = inflater.inflate(buf)
                if (n == 0 && (inflater.needsInput() || inflater.needsDictionary())) break
                out.write(buf, 0, n)
                if (out.size() > maxSize) return null
            }
            if (!inflater.finished()) null else out.toByteArray()
        } finally { inflater.end() }
    }.getOrNull()
}
