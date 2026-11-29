package dev.roost.domain

import dev.roost.data.RoostStore
import dev.roost.server.EventBus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * Turns inbound messages into stored, ordered, announced state.
 *
 * This is the same path real broadcasts will take: a receiver decodes the SMS or
 * downloads the MMS, then hands the result here. Keeping it independent of
 * Android means the entire receive pipeline — dedupe, ordering, unread counts,
 * events — is tested without a device.
 *
 * Inbound identity is the provider id. A re-delivered broadcast or a repeated
 * content-observer sweep therefore cannot duplicate a message.
 */
class ReceiveService(
    private val store: RoostStore,
    private val messages: MessageService,
    private val events: EventBus,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    data class Received(
        val message: Message,
        val conversationId: String,
        /** False when this was a duplicate of an already-stored message. */
        val isNew: Boolean,
    )

    /**
     * Records one inbound message.
     *
     * @return the stored message, or null when it is a duplicate.
     */
    suspend fun receive(
        sender: String,
        body: String?,
        providerId: String,
        selfAddress: String?,
        subject: String? = null,
        receivedAt: Long = clock(),
    ): Received? {
        val outcome = messages.receive(
            sender = sender,
            body = body,
            subject = subject,
            providerId = providerId,
            selfAddress = selfAddress,
            receivedAt = receivedAt,
        )
        val stored = outcome.message

        if (outcome.isNew) {
            events.publish(
                type = "message.received",
                conversationId = stored.conversationId,
                messageId = stored.id,
            )
        }
        return Received(stored, stored.conversationId, outcome.isNew)
    }

    /**
     * Subscribes to a simulated carrier's inbound stream.
     *
     * Production uses the same [receive] call from a BroadcastReceiver; only the
     * trigger differs.
     */
    fun startSimulated(
        carrier: dev.roost.simulation.SimulatedCarrier,
        selfAddress: String?,
        scope: CoroutineScope,
    ): Job = scope.launch {
        carrier.inbound.collect { inbound ->
            receive(
                sender = inbound.sender,
                body = inbound.body,
                providerId = inbound.providerId,
                selfAddress = selfAddress,
                subject = inbound.subject,
                receivedAt = inbound.receivedAt,
            )
        }
    }
}
