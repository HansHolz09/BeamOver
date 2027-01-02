package dev.hansholz.beamover.localsend

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import dev.hansholz.beamover.net.blocking
import dev.hansholz.beamover.net.lan.Lan
import dev.hansholz.beamover.net.monotonicMillis
import java.io.IOException
import java.net.DatagramPacket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketAddress
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal class LsDiscovery(
    context: Context,
    private val lan: Lan,
    private val tls: LsTls,
    private val local: () -> DeviceInfo,
    private val record: (LocalSendPeer) -> Unit,
    private val sightings: () -> Int,
    private val known: () -> List<LocalSendPeer>,
    parent: CoroutineScope,
) {
    private val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private val group: InetAddress = InetAddress.getByName(LocalSendDiscovery.MULTICAST_GROUP)
    private val answers = Semaphore(MAX_PARALLEL_ANSWERS)
    private val started = monotonicMillis()

    /** BeamOver's own looped-back datagrams count, too: multicast works here. */
    @Volatile private var multicastHeard = false

    // Android drops multicast datagrams to save power unless an app holds this lock.
    @Suppress("DEPRECATION")
    private val multicastLock = context.applicationContext.getSystemService(WifiManager::class.java)
        ?.createMulticastLock("beamover:localsend")?.apply { setReferenceCounted(false) }
    @Volatile private var socket: MulticastSocket = openSocket()

    init {
        runCatching { multicastLock?.acquire() }.onFailure { Log.w(LS_TAG, "multicast lock", it) }
        scope.launch(Dispatchers.IO) { receiveLoop() }
        scope.launch {
            var round = 0
            while (true) {
                cycle(round)
                round++
                delay(REANNOUNCE_MS.milliseconds)
            }
        }
    }

    fun announceNow() {
        scope.launch { announce() }
    }

    fun close() {
        scope.cancel()
        runCatching { socket.close() }
        runCatching { multicastLock?.release() }
    }

    /**
     * If another app holds the port without SO_REUSEADDR, BeamOver announces from a free one: peers answer with a
     * register request to its server.
     */
    private fun openSocket(): MulticastSocket {
        val nif = NetworkInterface.getByName(lan.interfaceName)
        val joined = runCatching {
            MulticastSocket(null as SocketAddress?).apply {
                try {
                    reuseAddress = true
                    bind(InetSocketAddress(LocalSendDiscovery.MULTICAST_PORT))
                    if (nif != null) joinGroup(InetSocketAddress(group, 0), nif) else joinGroup(group)
                } catch (e: IOException) {
                    close()
                    throw e
                }
            }
        }.onFailure { Log.w(LS_TAG, "multicast port ${LocalSendDiscovery.MULTICAST_PORT} unavailable, announcing only", it) }.getOrNull()
        val socket = joined ?: MulticastSocket()
        runCatching {
            if (nif != null) socket.networkInterface = nif
            socket.timeToLive = LocalSendDiscovery.MULTICAST_TTL
            lan.network?.bindSocket(socket)
        }.onFailure { Log.w(LS_TAG, "multicast socket setup", it) }
        return socket
    }

    /**
     * A socket that keeps failing is replaced: until then multicast counts as not working, so the rounds scan the subnet
     * again.
     */
    private suspend fun receiveLoop() {
        while (true) {
            receive(socket)
            multicastHeard = false
            runCatching { socket.close() }
            delay(REBIND_MS.milliseconds) // ends here after close()
            runCatching { openSocket() }.onFailure { Log.w(LS_TAG, "multicast socket", it) }.getOrNull()?.let {
                socket = it
                if (!scope.isActive) it.close()
            }
        }
    }

    /** A single error says little; LocalSend 1.19 allows as many. */
    private suspend fun receive(socket: MulticastSocket) {
        val buffer = ByteArray(MAX_DATAGRAM)
        var failures = 0
        while (!socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (e: IOException) {
                if (socket.isClosed) return
                Log.w(LS_TAG, "multicast receive", e)
                if (++failures >= MAX_RECEIVE_FAILURES) return
                delay(RECEIVE_PAUSE_MS.milliseconds)
                continue
            }
            failures = 0
            val source = packet.address?.hostAddress ?: continue
            if (!multicastHeard) {
                multicastHeard = true
                Log.d(LS_TAG, "multicast heard after ${monotonicMillis() - started} ms")
            }
            val action = LocalSendDiscovery.onDatagram(local(), buffer, packet.length, source, listOf(lan.subnet), serverRunning = true, nowMillis = monotonicMillis())
            action.peer?.let(record)
            val call = action.answer ?: continue
            // Whoever is turned away announces itself again.
            if (!answers.tryAcquire()) continue
            scope.launch {
                // More than LocalSend's 500 ms: a slow answer still lists the peer here.
                val peer = runCatching { register(call, ANSWER_TIMEOUT_MS) }
                    .onFailure { Log.d(LS_TAG, "register at ${call.address}:${call.port} failed: ${it.message}") }
                if (peer.isSuccess) peer.getOrNull()?.let(record)
                else call.udpFallback?.let(::send)
            }.invokeOnCompletion { answers.release() }
        }
    }

    private suspend fun cycle(round: Int) = coroutineScope {
        val before = sightings()
        val known = known()
        launch { announce() }
        launch { refreshKnown(known) }
        when (LocalSendDiscovery.scanPlan(round, multicastHeard, SCAN_EVERY_ROUNDS)) {
            ScanPlan.NOW -> scanSubnet(known)
            ScanPlan.IF_SILENT -> {
                delay(LocalSendDiscovery.SCAN_GRACE_MILLIS.milliseconds)
                if (LocalSendDiscovery.shouldScan(before, sightings())) scanSubnet(known)
            }
            ScanPlan.NONE -> Unit
        }
    }

    private suspend fun announce() {
        repeat(LocalSendDiscovery.ANNOUNCE_COUNT) { index ->
            delay(LocalSendDiscovery.announceDelayMillis(index).milliseconds)
            send(LocalSendDiscovery.announcement(local()))
        }
    }

    private suspend fun scanSubnet(known: List<LocalSendPeer>) {
        val candidates = LocalSendDiscovery.scanOrder(
            LocalSendDiscovery.scanCandidates(lan.hostAddress, lan.prefixLength),
            known.map { it.address },
        )
        val begun = monotonicMillis()
        Log.d(LS_TAG, "scanning ${candidates.size} addresses")
        val gate = Semaphore(LocalSendDiscovery.SCAN_CONCURRENCY)
        coroutineScope {
            for (address in candidates) launch {
                gate.withPermit {
                    val probe = LocalSendDiscovery.probe(local(), address, LocalSend.DEFAULT_PORT, https = true)
                    runCatching { register(probe, PROBE_TIMEOUT_MS) }
                        // The usual "nobody there" outcomes are not worth a line; anything else (TLS, HTTP) is.
                        .onFailure { if (it !is java.net.SocketTimeoutException && it !is java.net.ConnectException && it !is java.net.NoRouteToHostException) Log.d(LS_TAG, "probe $address failed: $it") }
                        .getOrNull()?.let(record)
                }
            }
        }
        Log.d(LS_TAG, "scan done in ${monotonicMillis() - begun} ms")
    }

    /**
     * LocalSend announces only at its start or on refresh and does not always answer announcements (measured with 1.18 on
     * macOS): without this a listed peer expires after 90 s, even in the middle of a send to it.
     */
    private suspend fun refreshKnown(known: List<LocalSendPeer>) = coroutineScope {
        for ((_, _, _, _, address, port, https) in known) launch {
            val call = LocalSendDiscovery.probe(local(), address, port, https)
            runCatching { register(call, PROBE_TIMEOUT_MS) }.getOrNull()?.let(record)
        }
    }

    fun dialBack(peer: LocalSendPeer) {
        scope.launch {
            answers.withPermit {
                runCatching { register(LocalSendDiscovery.dialBack(local(), peer), ANSWER_TIMEOUT_MS) }
                    .onFailure { Log.d(LS_TAG, "${peer.address}:${peer.port} is not proven to be ${peer.displayName}: ${it.message}") }
                    .getOrNull()?.let(record)
            }
        }
    }

    private suspend fun register(call: RegisterCall, timeoutMillis: Int): LocalSendPeer? {
        val socket = lan.socket()
        // The socket's own timeout is for every single read: somebody who answers byte by byte could go on for hours.
        val result = blocking(socket, EXCHANGE_TIMEOUTS * timeoutMillis, probing) {
            tls.connect(call.address, call.port, call.https, call.expectedFingerprint, timeoutMillis, socket, lan.address)
                .use { it.exchange(call.request) }
        }
        return LocalSendDiscovery.onRegisterResponse(local(), call, result.status, result.body, result.peerFingerprint, monotonicMillis())
    }

    private fun send(datagram: ByteArray) {
        scope.launch(Dispatchers.IO) {
            runCatching { socket.send(DatagramPacket(datagram, datagram.size, group, LocalSendDiscovery.MULTICAST_PORT)) }
                .onFailure { Log.d(LS_TAG, "multicast send failed: ${it.message}") }
        }
    }

    private companion object {
        /** Probes block dozens of threads; on [Dispatchers.IO] itself a transfer would wait for a free one. */
        val probing = Dispatchers.IO.limitedParallelism(64, "localsend-probes")
        const val MAX_DATAGRAM = 64 * 1024
        const val MAX_PARALLEL_ANSWERS = 8
        const val MAX_RECEIVE_FAILURES = 10
        const val RECEIVE_PAUSE_MS = 100L
        const val REBIND_MS = 5_000L
        const val ANSWER_TIMEOUT_MS = 2_000
        /** Connect, handshake and answer. */
        const val EXCHANGE_TIMEOUTS = 3L
        /** Most addresses are empty and fail at the connect; a phone needs some room for the TLS handshake. */
        const val PROBE_TIMEOUT_MS = 1_000
        /** LocalSend devices send no beacons; this is well inside the registry's 90 s expiry. */
        const val REANNOUNCE_MS = 30_000L
        const val SCAN_EVERY_ROUNDS = 10
    }
}
