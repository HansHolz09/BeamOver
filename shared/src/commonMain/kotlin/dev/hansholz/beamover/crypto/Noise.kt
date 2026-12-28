package dev.hansholz.beamover.crypto

/** CipherState of the Noise framework, with AES-256-GCM. */
internal class CipherState(private val crypto: CryptoProvider, private val key: ByteArray) {
    private var counter = 0L

    fun seal(aad: ByteArray, plain: ByteArray): ByteArray = crypto.seal(key, Crypto.nonce(counter++), aad, plain)

    fun open(aad: ByteArray, sealed: ByteArray): ByteArray? {
        if (sealed.size < Crypto.TAG_SIZE) return null
        return crypto.open(key, Crypto.nonce(counter), aad, sealed)?.also { counter++ }
    }

    fun wipe() = key.fill(0)
}

/** SymmetricState of the Noise framework, with SHA-256. */
internal class SymmetricState(private val crypto: CryptoProvider, protocol: String) {
    private var chainingKey: ByteArray
    private var cipher: CipherState? = null
    var hash: ByteArray
        private set

    init {
        val name = protocol.encodeToByteArray()
        hash = if (name.size <= 32) name.copyOf(32) else Sha256.hash(name)
        chainingKey = hash.copyOf()
    }

    fun mixHash(data: ByteArray) { hash = Sha256.hash(hash + data) }

    fun mixKey(secret: ByteArray) {
        val keys = Hkdf.expand(Hkdf.extract(chainingKey, secret), ByteArray(0), 64)
        wipe()
        chainingKey = keys.copyOfRange(0, 32)
        cipher = CipherState(crypto, keys.copyOfRange(32, 64))
        keys.fill(0)
        secret.fill(0)
    }

    fun encryptAndHash(plain: ByteArray): ByteArray =
        (cipher?.seal(hash, plain) ?: plain).also(::mixHash)

    fun decryptAndHash(data: ByteArray): ByteArray? {
        val cipher = cipher ?: return data.also(::mixHash)
        return cipher.open(hash, data)?.also { mixHash(data) }
    }

    /** Bytes [encryptAndHash] adds. */
    val overhead: Int get() = if (cipher == null) 0 else Crypto.TAG_SIZE

    /** The keys for what the initiator sends, and for what it receives. */
    fun split(): Pair<CipherState, CipherState> {
        val keys = Hkdf.expand(Hkdf.extract(chainingKey, ByteArray(0)), ByteArray(0), 64)
        wipe()
        return CipherState(crypto, keys.copyOfRange(0, 32)) to CipherState(crypto, keys.copyOfRange(32, 64))
    }

    fun wipe() {
        chainingKey.fill(0)
        cipher?.wipe()
        cipher = null
    }
}

/**
 * HandshakeState of the Noise framework (rev 34) for the pattern XX:
 * ```
 * -> e
 * <- e, ee, s, es
 * -> s, se
 * ```
 * The DH function is the provider's; [publicKeySize] and [protocol] go with it. After a null from
 * [write] or [read] the handshake is over.
 */
internal class NoiseXX(
    private val crypto: CryptoProvider,
    protocol: String,
    prologue: ByteArray,
    private val initiator: Boolean,
    private val static: KeyPair,
    private val publicKeySize: Int,
) {
    private val symmetric = SymmetricState(crypto, protocol).apply { mixHash(prologue) }
    private var ephemeral: KeyPair? = null
    private var remoteEphemeral = ByteArray(0)
    private var step = 0

    /** The peer's static key; proven once the message that carried it and the following DH went through. */
    var remoteStatic = ByteArray(0)
        private set

    /** The hash of everything exchanged so far. */
    val hash: ByteArray get() = symmetric.hash

    /** The next message; null if the peer's key is not a valid point. */
    fun write(payload: ByteArray): ByteArray? {
        check(step < 3 && initiator == (step % 2 == 0)) { "not our turn" }
        val keys = when (step) {
            0 -> writeEphemeral()
            1 -> {
                val e = writeEphemeral()
                if (!mixEphemerals()) return null
                val s = symmetric.encryptAndHash(static.publicKey)
                if (!mixInitiatorEphemeral()) return null
                e + s
            }
            else -> {
                val s = symmetric.encryptAndHash(static.publicKey)
                if (!mixInitiatorStatic()) return null
                s
            }
        }
        step++
        return keys + symmetric.encryptAndHash(payload)
    }

    /** The payload of the peer's next message; null if it is not valid. */
    fun read(message: ByteArray): ByteArray? {
        check(step < 3 && initiator == (step % 2 == 1)) { "not the peer's turn" }
        var at = 0
        fun take(size: Int): ByteArray? =
            if (message.size - at < size) null else message.copyOfRange(at, at + size).also { at += size }
        fun takeStatic(): ByteArray? = take(publicKeySize + symmetric.overhead)?.let(symmetric::decryptAndHash)
        if (step < 2) {
            remoteEphemeral = take(publicKeySize) ?: return null
            symmetric.mixHash(remoteEphemeral)
        }
        if (step == 1) {
            if (!mixEphemerals()) return null
            remoteStatic = takeStatic() ?: return null
            if (!mixInitiatorEphemeral()) return null
        }
        if (step == 2) {
            remoteStatic = takeStatic() ?: return null
            if (!mixInitiatorStatic()) return null
        }
        step++
        return symmetric.decryptAndHash(message.copyOfRange(at, message.size))
    }

    /** What we send with and what we receive with, once all three messages went through. */
    fun split(): Pair<CipherState, CipherState> {
        check(step == 3) { "handshake not complete" }
        val (first, second) = symmetric.split()
        wipe()
        return if (initiator) first to second else second to first
    }

    fun wipe() {
        ephemeral?.privateKey?.fill(0)
        ephemeral = null
        symmetric.wipe()
    }

    private fun writeEphemeral(): ByteArray {
        val pair = crypto.generateKeyPair()
        ephemeral = pair
        symmetric.mixHash(pair.publicKey)
        return pair.publicKey
    }

    private fun mixEphemerals() = mix(ephemeral, remoteEphemeral)
    private fun mixInitiatorEphemeral() = if (initiator) mix(ephemeral, remoteStatic) else mix(static, remoteEphemeral)
    private fun mixInitiatorStatic() = if (initiator) mix(static, remoteEphemeral) else mix(ephemeral, remoteStatic)

    private fun mix(own: KeyPair?, remote: ByteArray): Boolean {
        val secret = crypto.dh(checkNotNull(own).privateKey, remote) ?: return false
        symmetric.mixKey(secret)
        return true
    }
}
