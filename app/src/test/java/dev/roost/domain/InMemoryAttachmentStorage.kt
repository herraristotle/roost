package dev.roost.domain

import java.io.File
import java.security.MessageDigest

/**
 * In-memory attachment storage for JVM tests.
 *
 * Mirrors [FileAttachmentStorage]'s contract without touching the filesystem, so
 * the whole domain runs in a unit test.
 */
class InMemoryAttachmentStorage : AttachmentStorage {

    private val blobs = mutableMapOf<String, ByteArray>()
    private val byId = mutableMapOf<String, StoredAttachment>()

    override suspend fun store(messageId: String, attachment: Attachment): StoredAttachment {
        val bytes = attachment.bytes ?: ByteArray(0)
        val id = Ulid.generate()
        val key = "$messageId/$id"
        blobs[key] = bytes
        val stored = StoredAttachment(
            id = id,
            messageId = messageId,
            contentType = attachment.contentType,
            name = attachment.name,
            size = if (attachment.bytes != null) bytes.size.toLong() else 0L,
            sha256 = sha256(bytes),
            // A synthetic path so the send path has something to resolve. Tests
            // that need real bytes use FileAttachmentStorage.
            localPath = key,
            omitted = false,
        )
        byId[id] = stored
        return stored
    }

    override suspend fun resolve(attachment: StoredAttachment): File? = null

    override suspend fun delete(attachment: StoredAttachment) {
        byId.remove(attachment.id)
        attachment.localPath?.let { blobs.remove(it) }
    }

    fun bytesOf(attachmentId: String): ByteArray? =
        byId[attachmentId]?.localPath?.let { blobs[it] }

    fun count(): Int = byId.size

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
