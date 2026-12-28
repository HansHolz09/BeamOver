// Called from the Swift apps through the Kotlin framework, which the IDE cannot see.
@file:Suppress("unused")

package dev.hansholz.beamover.crypto

import dev.hansholz.beamover.core.toByteArray
import dev.hansholz.beamover.core.toNSData
import platform.Foundation.NSData

/** [RecordKeys] with NSData. */
class AppleRecordKeys internal constructor(keys: RecordKeys) {
    val send: NSData = keys.send.toNSData()
    val receive: NSData = keys.receive.toNSData()
}

/** [StreamKeys.Client] with NSData: one for every connection that is tried. */
class AppleStreamClient @Throws(IllegalArgumentException::class) constructor(key: String) {
    private val inner = StreamKeys(key).client()
    val hello: NSData = inner.hello.toNSData()

    /** Nil if the server does not know the key: close the connection. */
    fun finish(reply: NSData): AppleStreamFinish? = inner.finish(reply.toByteArray())?.let(::AppleStreamFinish)
}

/** [StreamKeys.Finish] with NSData. */
class AppleStreamFinish internal constructor(finish: StreamKeys.Finish) {
    val confirmation: NSData = finish.confirmation.toNSData()
    val keys: AppleRecordKeys = AppleRecordKeys(finish.keys)
}

/** [StreamKeys.Server] with NSData: one for every connection that is accepted. */
class AppleStreamServer @Throws(IllegalArgumentException::class) constructor(key: String) {
    private val inner = StreamKeys(key).server()

    /** Nil if the hello is for another session: close the connection. */
    fun reply(hello: NSData): NSData? = inner.reply(hello.toByteArray())?.toNSData()

    /** Nil if the client does not know the key: close the connection. */
    fun finish(confirmation: NSData): AppleRecordKeys? = inner.finish(confirmation.toByteArray())?.let(::AppleRecordKeys)
}
