package dev.hansholz.beamover.net

/** Plain JVM, so the server runs in unit tests. */
internal fun monotonicMillis(): Long = System.nanoTime() / 1_000_000
