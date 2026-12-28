package dev.hansholz.beamover.core

import kotlin.native.HiddenFromObjC

/** Raw DEFLATE (RFC 1951). */
@HiddenFromObjC
expect object Compression {
    fun deflate(data: ByteArray): ByteArray?

    /** Null if [data] is corrupt or unpacks to more than [maxSize] bytes. */
    fun inflate(data: ByteArray, maxSize: Int): ByteArray?
}
