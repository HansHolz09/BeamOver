package dev.hansholz.beamover

import android.util.Log
import dev.hansholz.beamover.core.BeamOverMessage
import dev.hansholz.beamover.core.FailureCode
import dev.hansholz.beamover.core.Format
import dev.hansholz.beamover.core.Ids
import dev.hansholz.beamover.core.OfferValidator
import dev.hansholz.beamover.core.RichText
import dev.hansholz.beamover.failureOf
import dev.hansholz.beamover.files.ReceivedItem
import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.control.InboundLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** What BeamOver devices send as text: the rules and the answer. */
internal class TextInbox(
    private val scope: CoroutineScope,
    private val policy: ReceivePolicy,
    private val arrivals: TextArrivals,
) {
    fun receive(link: InboundLink, message: BeamOverMessage.Text) {
        val sender = link.peer
        val name = Format.safeDisplayName(sender.name)
        if (!policy.receivesText(sender.id)) {
            Log.i("BeamOver", "text from $name turned away by the receive rules")
            scope.launch { runCatching { link.send(failureOf("", FailureCode.DECLINED)) } }
            return
        }
        scope.launch { runCatching { link.send(BeamOverMessage.Ack) } }
        policy.seen(sender.id, name)
        // Anyone in range may send texts, so their size is bounded.
        val text = OfferValidator.clamp(message)
        val item = ReceivedItem(
            Ids.session(), System.currentTimeMillis(), name, plain = text.plain,
            html = text.html?.let(RichText::sanitize)?.takeIf(RichText::hasFormatting),
            stranger = sender.id.takeIf(policy::isStranger),
        )
        if (arrivals.arrived(item)) link.shown()
    }
}
