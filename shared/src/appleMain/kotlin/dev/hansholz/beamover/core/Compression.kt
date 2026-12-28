package dev.hansholz.beamover.core

import kotlinx.cinterop.*
import platform.zlib.*
import kotlin.native.HiddenFromObjC

@OptIn(ExperimentalForeignApi::class)
@HiddenFromObjC
actual object Compression {
    actual fun deflate(data: ByteArray): ByteArray? = memScoped {
        val stream = alloc<z_stream>()
        if (deflateInit2_(stream.ptr, 6, Z_DEFLATED, -15, 8, Z_DEFAULT_STRATEGY, zlibVersion()?.toKString(), sizeOf<z_stream>().toInt()) != Z_OK) return null
        try {
            val bound = deflateBound(stream.ptr, data.size.convert()).toInt()
            val out = ByteArray(bound + 16)
            data.usePinned { input ->
                out.usePinned { output ->
                    stream.next_in = if (data.isEmpty()) null else input.addressOf(0).reinterpret()
                    stream.avail_in = data.size.convert()
                    stream.next_out = output.addressOf(0).reinterpret()
                    stream.avail_out = out.size.convert()
                    if (deflate(stream.ptr, Z_FINISH) != Z_STREAM_END) return null
                }
            }
            out.copyOf(stream.total_out.toInt())
        } finally { deflateEnd(stream.ptr) }
    }

    actual fun inflate(data: ByteArray, maxSize: Int): ByteArray? = memScoped {
        val stream = alloc<z_stream>()
        if (inflateInit2_(stream.ptr, -15, zlibVersion()?.toKString(), sizeOf<z_stream>().toInt()) != Z_OK) return null
        try {
            var out = ByteArray(minOf(maxSize, maxOf(1024, data.size * 4)))
            data.usePinned { input ->
                stream.next_in = if (data.isEmpty()) null else input.addressOf(0).reinterpret()
                stream.avail_in = data.size.convert()
                while (true) {
                    val written = stream.total_out.toInt()
                    if (written == out.size) {
                        if (out.size >= maxSize) return null
                        out = out.copyOf(minOf(maxSize, out.size * 2))
                    }
                    val status = out.usePinned { output ->
                        stream.next_out = output.addressOf(written).reinterpret()
                        stream.avail_out = (out.size - written).convert()
                        inflate(stream.ptr, Z_NO_FLUSH)
                    }
                    if (status == Z_STREAM_END) break
                    if (status != Z_OK && status != Z_BUF_ERROR) return null
                    if (status == Z_BUF_ERROR && stream.avail_in.toInt() == 0) return null
                }
            }
            out.copyOf(stream.total_out.toInt())
        } finally { inflateEnd(stream.ptr) }
    }
}
