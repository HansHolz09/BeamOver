package dev.hansholz.beamover.crypto

internal actual fun platformCrypto(): CryptoProvider? = JcaCrypto
