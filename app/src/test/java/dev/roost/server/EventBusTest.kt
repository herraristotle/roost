package dev.roost.server

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EventBusTest {

    @Test
    fun `events get monotonic ids`() = runTest {
        val bus = EventBus({ 1_000L })
        val a = bus.publish("message.created")
        val b = bus.publish("message.created")
        assertTrue(b.id > a.id)
    }

    @Test
    fun `replay after a cursor returns only newer events`() = runTest {
        val bus = EventBus({ 1_000L })
        val a = bus.publish("x")
        val b = bus.publish("y")
        val c = bus.publish("z")

        assertEquals(listOf(b.id, c.id), bus.replayAfter(a.id)?.map { it.id })
    }

    @Test
    fun `replay after the latest id is empty`() = runTest {
        val bus = EventBus({ 1_000L })
        val last = bus.publish("x")
        assertEquals(emptyList(), bus.replayAfter(last.id))
    }

    @Test
    fun `a cursor older than the retained window reports resync`() = runTest {
        val bus = EventBus({ 1_000L }, capacity = 3)
        repeat(5) { bus.publish("e$it") }
        // Oldest retained is id 3; asking from 0 means events 1-2 are gone.
        assertNull(bus.replayAfter(0), "a lost event must be reported, not skipped")
    }

    @Test
    fun `a cursor exactly at the window boundary still replays`() = runTest {
        val bus = EventBus({ 1_000L }, capacity = 3)
        repeat(5) { bus.publish("e$it") }
        // Oldest retained is 3; cursor 2 means only event 3 onward is missing.
        assertEquals(listOf(3L, 4L, 5L), bus.replayAfter(2)?.map { it.id })
    }

    @Test
    fun `latestId reflects published events`() = runTest {
        val bus = EventBus({ 1_000L })
        assertEquals(0, bus.latestId())
        bus.publish("x")
        assertEquals(1, bus.latestId())
    }

    @Test
    fun `subscribers receive new events and can unsubscribe`() = runTest {
        val bus = EventBus({ 1_000L })
        val seen = mutableListOf<Long>()
        val listener: (EventBus.Event) -> Unit = { seen += it.id }
        bus.subscribe(listener)
        bus.publish("a")
        bus.unsubscribe(listener)
        bus.publish("b")
        assertEquals(1, seen.size)
    }
}
