package dev.hansholz.beamover.transfer

import dev.hansholz.beamover.CodedException
import dev.hansholz.beamover.core.FailureCode
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/** Well inside the peer's timeouts. */
internal const val RADIO_WAIT_MS = 45_000L
private const val LOOK_MS = 100L

/** A send to [peerId] or a receive from it; a send only knows the id once its device has answered. */
internal class RadioUser(val isSend: Boolean, @Volatile var peerId: String? = null) {
    /** The files were on their way. */
    @Volatile var isConnected = false

    fun crosses(other: RadioUser) = isSend != other.isSend && peerId != null && peerId == other.peerId
}

/**
 * Two sessions hosting or joining would fight over the radio.
 *
 * Two devices that send to each other at once would wait for ever: each has its radio taken by its own send. So the send
 * of the device with the smaller id gives way ([givesWay]) and offers its route again once the receive is through.
 */
internal class RadioLock(private val ownId: () -> String) {
    private val mutex = Mutex()
    private val _busy = MutableStateFlow(false)
    private val urgent = MutableStateFlow<Set<RadioUser>>(emptySet())
    @Volatile private var holder: RadioUser? = null

    val busy: StateFlow<Boolean> = _busy

    /** Of two sends that cross, the one from [peerId] goes first. */
    fun goesFirst(peerId: String): Boolean = ownId() < peerId

    fun isReceivingFrom(peerId: String): Boolean = holder?.let { !it.isSend && it.peerId == peerId } == true

    /** Whether a receive from [peerId] waits for our send to it to let go of the radio. */
    fun givesWay(peerId: String): Flow<Boolean> = urgent.map { waiting -> waiting.any { it.peerId == peerId } }.distinctUntilChanged()

    fun tryLock(user: RadioUser): Boolean = mutex.tryLock().also {
        if (it) holder = user
        refresh()
    }

    fun unlock() {
        holder = null
        mutex.unlock()
        refresh()
    }

    /** Each change of the mutex runs this afterwards, so the last call sees the last state. */
    private fun refresh() = synchronized(this) { _busy.value = mutex.isLocked }

    /**
     * Fails as busy after [limitMs]. With [isPatient], the time in which the other direction of a crossing has the radio
     * does not count: that ends by itself. [isUrgent] asks our own send to give way. Returns true if a crossing send went
     * through meanwhile.
     */
    suspend fun lock(
        user: RadioUser, limitMs: Long = RADIO_WAIT_MS, isPatient: Boolean = true, isUrgent: Boolean = false, onWait: () -> Unit,
    ): Boolean {
        if (tryLock(user)) return false
        onWait()
        val crossing = HashSet<RadioUser>()
        var isLocked = false
        if (isUrgent) urgent.update { it + user }
        try {
            coroutineScope {
                val limit = launch(start = CoroutineStart.UNDISPATCHED) {
                    var left = limitMs
                    while (left > 0) {
                        val other = holder?.takeIf(user::crosses)
                        if (other != null) crossing += other
                        delay(LOOK_MS.milliseconds)
                        if (other == null || !isPatient) left -= LOOK_MS
                    }
                    throw CodedException(FailureCode.BUSY)
                }
                mutex.lock()
                isLocked = true
                holder = user
                limit.cancel()
            }
        } catch (e: Throwable) {
            // The time was over, or the caller cancelled, just as it got the lock.
            if (isLocked) unlock()
            throw e
        } finally {
            urgent.update { it - user }
        }
        refresh()
        return crossing.any { it.isConnected }
    }
}
