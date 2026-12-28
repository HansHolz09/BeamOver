package dev.hansholz.beamover.net.lan

import dev.hansholz.beamover.core.LanControl
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Socket

/** The frames of one control connection. Every call blocks. */
internal class LanFrames(socket: Socket) {
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val output = BufferedOutputStream(socket.getOutputStream())

    /** Goes out together with the first frame. */
    fun writePreamble() = output.write(LanControl.PREAMBLE)

    fun readPreamble() {
        val bytes = ByteArray(LanControl.PREAMBLE.size).also(input::readFully)
        if (!LanControl.isPreamble(bytes)) throw IOException("not a BeamOver control connection")
    }

    fun write(frame: ByteArray) {
        output.write(LanControl.frame(frame))
        output.flush()
    }

    fun read(maxFrame: Int): ByteArray {
        val header = ByteArray(LanControl.HEADER).also(input::readFully)
        val length = LanControl.frameLength(header, maxFrame)
        if (length < 0) throw IOException("broken frame")
        return ByteArray(length).also(input::readFully)
    }
}
