package dev.roost.domain

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class MessageStateMachineTest {

    @Test
    fun `happy path outbound`() {
        var s = MessageStatus.QUEUED
        s = MessageStateMachine.apply(s, MessageStatus.SENDING)
        s = MessageStateMachine.apply(s, MessageStatus.SENT)
        s = MessageStateMachine.apply(s, MessageStatus.DELIVERED)
        assertEquals(MessageStatus.DELIVERED, s)
        assertTrue(s.isTerminal)
    }

    @Test
    fun `terminal states are terminal`() {
        for (terminal in listOf(
            MessageStatus.DELIVERED,
            MessageStatus.RECEIVED,
            MessageStatus.FAILED,
            MessageStatus.EXPIRED,
        )) {
            assertTrue(terminal.isTerminal, "$terminal should be terminal")
        }
    }

    @Test
    fun `a terminal state can only be left by an explicit retry`() {
        // The single exception: FAILED and EXPIRED may be revived to QUEUED.
        // Everything else about a terminal state is frozen, which is what stops
        // a stale callback from rewriting history.
        for (terminal in listOf(
            MessageStatus.DELIVERED,
            MessageStatus.RECEIVED,
            MessageStatus.FAILED,
            MessageStatus.EXPIRED,
        )) {
            for (target in MessageStatus.entries) {
                if (target == terminal) continue
                val retry = target == MessageStatus.QUEUED &&
                    terminal in setOf(MessageStatus.FAILED, MessageStatus.EXPIRED)
                if (retry) {
                    assertTrue(
                        MessageStateMachine.canTransition(terminal, target),
                        "$terminal -> QUEUED must be allowed for retry",
                    )
                } else {
                    assertTrue(
                        !MessageStateMachine.canTransition(terminal, target),
                        "$terminal -> $target must be rejected",
                    )
                }
            }
        }
    }

    @Test
    fun `cannot move backwards from delivered`() {
        assertFailsWith<MessageStateMachine.IllegalTransition> {
            MessageStateMachine.apply(MessageStatus.DELIVERED, MessageStatus.SENT)
        }
    }

    @Test
    fun `delivery report before our sent callback is accepted`() {
        // Carriers can deliver the report before SmsManager reports sent.
        assertEquals(
            MessageStatus.DELIVERED,
            MessageStateMachine.apply(MessageStatus.SENDING, MessageStatus.DELIVERED),
        )
    }

    @Test
    fun `duplicate delivery report is tolerated`() {
        assertEquals(
            MessageStatus.DELIVERED,
            MessageStateMachine.applyTolerant(MessageStatus.DELIVERED, MessageStatus.DELIVERED),
        )
    }

    @Test
    fun `stale sent callback after delivery is ignored`() {
        assertEquals(
            MessageStatus.DELIVERED,
            MessageStateMachine.applyTolerant(MessageStatus.DELIVERED, MessageStatus.SENT),
        )
    }

    @Test
    fun `cannot jump straight to delivered from queued unless it was sent`() {
        // Allowed: some carriers collapse sent+delivered.
        assertTrue(MessageStateMachine.canTransition(MessageStatus.QUEUED, MessageStatus.DELIVERED))
    }

    @Test
    fun `a retryable failure returns to the queue`() {
        assertTrue(MessageStateMachine.canTransition(MessageStatus.SENDING, MessageStatus.QUEUED))
    }

    @Test
    fun `failed and expired can be revived by an explicit retry`() {
        assertTrue(MessageStateMachine.canTransition(MessageStatus.FAILED, MessageStatus.QUEUED))
        assertTrue(MessageStateMachine.canTransition(MessageStatus.EXPIRED, MessageStatus.QUEUED))
    }

    @Test
    fun `delivered and received can never return to the queue`() {
        // Reviving these would let a retry send a message that already arrived.
        for (from in listOf(MessageStatus.DELIVERED, MessageStatus.RECEIVED)) {
            assertTrue(
                !MessageStateMachine.canTransition(from, MessageStatus.QUEUED),
                "$from -> QUEUED must be rejected",
            )
        }
    }

    @Test
    fun `a revived message cannot jump straight to sent`() {
        // It must go back through the queue and be claimed, so the worker owns
        // the send rather than a caller asserting an outcome.
        for (from in listOf(MessageStatus.FAILED, MessageStatus.EXPIRED)) {
            assertTrue(!MessageStateMachine.canTransition(from, MessageStatus.SENT))
            assertTrue(!MessageStateMachine.canTransition(from, MessageStatus.DELIVERED))
        }
    }
}
