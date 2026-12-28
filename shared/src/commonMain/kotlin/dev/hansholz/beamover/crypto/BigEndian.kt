package dev.hansholz.beamover.crypto

internal fun Int.toBigEndian(into: ByteArray, offset: Int) {
    for (i in 0..3) into[offset + i] = (this ushr (24 - 8 * i)).toByte()
}

internal fun Long.toBigEndian(into: ByteArray, offset: Int) {
    for (i in 0..7) into[offset + i] = (this ushr (56 - 8 * i)).toByte()
}

internal fun ByteArray.bigEndianInt(offset: Int): Int = bigEndian(offset, 4).toInt()

internal fun ByteArray.bigEndianLong(offset: Int): Long = bigEndian(offset, 8)

internal fun ByteArray.bigEndian(offset: Int, bytes: Int): Long {
    var value = 0L
    for (i in 0 until bytes) value = (value shl 8) or (this[offset + i].toLong() and 0xFF)
    return value
}
