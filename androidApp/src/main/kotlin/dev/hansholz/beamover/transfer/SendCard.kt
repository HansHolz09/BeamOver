package dev.hansholz.beamover.transfer

import dev.hansholz.beamover.identity.ReceivePolicy
import dev.hansholz.beamover.net.control.ControlLink

/** What the user sees of one send: its state, and the code while it is of use. */
internal class SendCard(private val policy: ReceivePolicy, private val show: (TransferState) -> Unit) {
    private var state: TransferState? = null
    private var offered: ControlLink? = null
    private var check: CodeCheck? = null
    private var isNewDevice = false
    private var isWaiting = false
    private var isAnswered = false

    @Synchronized fun update(next: TransferState) {
        state = next
        show(if (isNewDevice || isWaiting) next.copy(check = check) else next)
    }

    /** The receiver may ask its user about an offer over [link], also about one that only goes on: it may have been restarted. */
    @Synchronized fun offering(link: ControlLink) {
        if (link === offered) return
        offered = link
        isAnswered = false
        val known = check
        if (known != null) {
            check = known.copy(code = link.code)
            return
        }
        check = CodeCheck(link.code, policy.isNamesake(link.peer.id, link.peer.name))
        isNewDevice = policy.contacts.value.find(link.peer.id) == null
    }

    /** The receiver takes its time: its user is probably being asked. */
    @Synchronized fun waiting() {
        if (isAnswered) return
        isWaiting = true
        state?.let(::update)
    }

    @Synchronized fun answered() {
        isAnswered = true
        if (!isWaiting) return
        isWaiting = false
        state?.let(::update)
    }
}
