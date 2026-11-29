package dev.roost.domain

/** Message lifecycle. See docs/02-design.md §2. */
enum class MessageStatus {
    /** Accepted, waiting in the outbound queue. */
    QUEUED,

    /** Claimed by the send worker. */
    SENDING,

    /** Handed to the radio; MMSC accepted (for MMS) or SmsManager accepted (for SMS). */
    SENT,

    /** Carrier confirmed delivery. Terminal success. */
    DELIVERED,

    /** Received from the network. Terminal. */
    RECEIVED,

    /** Terminal failure. See errorCode. */
    FAILED,

    /** Retry budget exhausted before the message left the device. */
    EXPIRED;

    val isTerminal: Boolean
        get() = this == DELIVERED || this == RECEIVED || this == FAILED || this == EXPIRED

    val isOutbound: Boolean
        get() = this == QUEUED || this == SENDING || this == SENT || this == DELIVERED
}

enum class MessageKind { SMS, MMS }

enum class Direction { IN, OUT }

/**
 * The state machine. Kept as a pure function so every transition is unit-testable
 * without a database or a radio.
 *
 * Rules, in order of precedence:
 *  - a terminal state never changes (except FAILED -> nothing);
 *  - an outbound message cannot move backwards (DELIVERED never returns to SENT);
 *  - receiving is only valid for inbound messages;
 *  - a delivery report for a message that was never SENT is a no-op, not an error
 *    (carriers can be out of order).
 */
object MessageStateMachine {

    class IllegalTransition(from: MessageStatus, val to: MessageStatus) :
        IllegalArgumentException("illegal transition $from -> $to")

    fun canTransition(from: MessageStatus, to: MessageStatus): Boolean = when {
        from == to -> true
        // A terminal message can only be revived by an explicit retry, and only
        // FAILED/EXPIRED can be revived. DELIVERED and RECEIVED never can: that
        // would let a retry send a message that already arrived.
        from == MessageStatus.FAILED && to == MessageStatus.QUEUED -> true
        from == MessageStatus.EXPIRED && to == MessageStatus.QUEUED -> true
        from.isTerminal -> false
        // A retryable failure returns the message to the queue.
        to == MessageStatus.QUEUED && from == MessageStatus.SENDING -> true
        from == MessageStatus.QUEUED && to == MessageStatus.SENDING -> true
        from == MessageStatus.QUEUED && to == MessageStatus.EXPIRED -> true
        from == MessageStatus.QUEUED && to == MessageStatus.FAILED -> true
        from == MessageStatus.SENDING && to == MessageStatus.SENT -> true
        from == MessageStatus.SENDING && to == MessageStatus.FAILED -> true
        from == MessageStatus.SENDING && to == MessageStatus.EXPIRED -> true
        from == MessageStatus.SENDING && to == MessageStatus.QUEUED -> true // retry
        from == MessageStatus.SENT && to == MessageStatus.DELIVERED -> true
        from == MessageStatus.SENT && to == MessageStatus.FAILED -> true
        // Delivery report arriving before our own SENT callback: accept it.
        from == MessageStatus.SENDING && to == MessageStatus.DELIVERED -> true
        from == MessageStatus.QUEUED && to == MessageStatus.DELIVERED -> true
        else -> false
    }

    /** Applies a transition, throwing if it is not allowed. */
    fun apply(from: MessageStatus, to: MessageStatus): MessageStatus {
        if (!canTransition(from, to)) throw IllegalTransition(from, to)
        return to
    }

    /**
     * Applies a transition but tolerates stale/duplicate events by returning the
     * current state unchanged. Use this for radio callbacks, which are not
     * ordered and may be delivered twice.
     */
    fun applyTolerant(from: MessageStatus, to: MessageStatus): MessageStatus =
        if (canTransition(from, to)) to else from
}
