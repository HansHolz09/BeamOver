package dev.hansholz.beamover

import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.FailureCode
import java.io.IOException

internal interface UserFacing

internal class CodedException(
    val code: FailureCode,
    cause: Throwable? = null,
    text: String = Texts.text(code),
) : IOException(text, cause)

internal fun failureFor(sessionId: String, error: Throwable, text: String): BeamOverMessage.Failure =
    BeamOverMessage.Failure(sessionId, text, (error as? CodedException)?.code?.wire)

internal fun failureOf(sessionId: String, code: FailureCode): BeamOverMessage.Failure =
    BeamOverMessage.Failure(sessionId, Texts.text(code), code.wire)
