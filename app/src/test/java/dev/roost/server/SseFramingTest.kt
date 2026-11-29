package dev.roost.server

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The SSE payload format.
 *
 * Streaming behaviour itself is covered by EventBusTest (replay, live
 * subscription, stale cursor) and by the HTTP auth tests. What is asserted here
 * is the wire format a client parses, which is easy to break silently.
 */
class SseFramingTest {

    @Test
    fun `a full event carries ids and a timestamp`() {
        val json = sseData(
            EventBus.Event(
                id = 42,
                type = "message.created",
                conversationId = "c1",
                messageId = "m1",
                at = 1_700_000_000_000L,
            ),
        )
        assertEquals(
            """{"id":42,"conversationId":"c1","messageId":"m1","at":1700000000000}""",
            json,
        )
    }

    @Test
    fun `optional fields are omitted rather than null`() {
        val json = sseData(
            EventBus.Event(id = 7, type = "device.changed", at = 5L),
        )
        assertEquals("""{"id":7,"at":5}""", json)
        assertTrue(!json.contains("null"), "an SSE payload should not carry nulls")
    }

    @Test
    fun `the payload is valid json shape`() {
        val json = sseData(EventBus.Event(id = 1, type = "x", at = 1L))
        assertTrue(json.startsWith("{"))
        assertTrue(json.endsWith("}"))
        assertEquals(1, json.count { it == '{' })
        assertEquals(1, json.count { it == '}' })
    }
}
