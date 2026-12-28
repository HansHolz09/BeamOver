package dev.hansholz.beamover.net.control

import dev.hansholz.beamover.net.monotonicMillis
import java.util.concurrent.ConcurrentHashMap

/**
 * Anyone can announce the short key of another device. The places (addresses, records) where another device answered are
 * passed over for a few minutes, as long as the key is announced from somewhere else, too.
 */
internal class WrongPlaces<P : Any>(private val clock: () -> Long = ::monotonicMillis) {
    private val until = ConcurrentHashMap<Pair<String, P>, Long>()

    fun add(key: String, place: P) {
        until.values.removeIf { it <= clock() }
        until[key to place] = clock() + PASSED_OVER_MS
    }

    fun has(key: String, place: P): Boolean = until[key to place]?.let { it > clock() } == true

    private companion object {
        const val PASSED_OVER_MS = 5 * 60_000L
    }
}
