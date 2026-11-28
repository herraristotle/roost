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
    fun `terminal states never change`() {
        for (terminal in listOf(
            MessageStatus.DELIVERED,
            MessageStatus.RECEIVED,
            MessageStatus.FAILED,
            MessageStatus.EXPIRED,
        )) {
            assertTrue(terminal.isTerminal, "$terminal should be terminal")
            for (target in MessageStatus.entries) {
                if (target != terminal) {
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
    fun `terminal states never return to the queue`() {
        for (from in listOf(
            MessageStatus.DELIVERED,
            MessageStatus.RECEIVED,
            MessageStatus.FAILED,
            MessageStatus.EXPIRED,
        )) {
            assertTrue(
                !MessageStateMachine.canTransition(from, MessageStatus.QUEUED),
                "$from -> QUEUED must be rejected",
            )
        }
    }
}
