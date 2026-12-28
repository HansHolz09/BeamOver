package dev.hansholz.beamover.ui.received

import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.IntOffset
import dev.hansholz.beamover.core.AutoAccept
import dev.hansholz.beamover.core.ReceiveRules
import dev.hansholz.beamover.identity.Answer
import dev.hansholz.beamover.transfer.IncomingTransfer
import dev.hansholz.beamover.ui.SteadyCards
import dev.hansholz.beamover.ui.dust.DustState
import dev.hansholz.beamover.ui.dust.dustSource

/** [now] has the progress, which [shown] does not follow ([SteadyCards]). */
internal fun LazyListScope.incomingCards(
    prefix: String,
    shown: List<IncomingTransfer>,
    now: () -> List<IncomingTransfer>,
    rules: ReceiveRules,
    dust: DustState,
    glide: FiniteAnimationSpec<IntOffset>?,
    onAnswer: (sessionId: String, answer: Answer) -> Unit,
    onCancel: (sessionId: String) -> Unit,
) {
    items(shown, key = { "$prefix-${it.sessionId}" }) { transfer ->
        val key = "$prefix-${transfer.sessionId}"
        IncomingCard(
            transfer,
            progress = { now().progressOf(transfer) },
            acceptTrusts = rules.autoAccept == AutoAccept.TRUSTED,
            modifier = Modifier.animateItem(fadeInSpec = dust.fadeInSpec(key), placementSpec = glide, fadeOutSpec = dust.fadeOutSpec(key)).dustSource(dust, key),
            onAnswer = { onAnswer(transfer.sessionId, it) },
            onCancel = { onCancel(transfer.sessionId) },
        )
    }
}

private fun List<IncomingTransfer>.progressOf(transfer: IncomingTransfer): Float? =
    (firstOrNull { it.sessionId == transfer.sessionId } ?: transfer).state.progress
