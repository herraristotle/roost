package dev.roost.domain

import java.io.File
import java.security.MessageDigest

/**
 * Attachment storage for JVM tests.
 *
 * Writes to a temporary directory rather than a map of byte arrays: the send
 * path resolves a real file path, so an in-memory-only implementation would let
 * a bug through (a path that does not exist, a size of zero) that never occurs
 * in production.
 */
class InMemoryAttachmentStorage : AttachmentStorage {

    private val byId = mutableMapOf<String, StoredAttachment>()

    /** Real files, so a resolved path is genuinely readable by the send path. */
    private val root: File = java.nio.file.Files.createTempDirectory("roost-mem-attach").toFile()

    override suspend fun store(messageId: String, attachment: Attachment): StoredAttachment {
        val id = Ulid.generate()
        val dir = File(root, messageId).apply { mkdirs() }
        val file = File(dir, id)
        val bytes = attachment.bytes
        if (bytes != null) {
            file.writeBytes(bytes)
        } else {
            // Adopt the existing file, matching FileAttachmentStorage.
            File(attachment.path!!).copyTo(file, overwrite = true)
        }
        val stored = StoredAttachment(
            id = id,
            messageId = messageId,
            contentType = attachment.contentType,
            name = attachment.name,
            size = file.length(),
            sha256 = sha256(file.readBytes()),
            localPath = file.absolutePath,
            omitted = false,
        )
        byId[id] = stored
        return stored
    }

    override suspend fun resolve(attachment: StoredAttachment): File? =
        attachment.localPath?.let { File(it).takeIf(File::isFile) }

    override suspend fun delete(attachment: StoredAttachment) {
        byId.remove(attachment.id)
        attachment.localPath?.let { runCatching { File(it).delete() } }
    }

    fun bytesOf(attachmentId: String): ByteArray? =
        byId[attachmentId]?.localPath?.let { File(it).takeIf(File::isFile)?.readBytes() }

    fun count(): Int = byId.size

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
