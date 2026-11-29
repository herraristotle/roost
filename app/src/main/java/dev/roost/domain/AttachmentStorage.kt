package dev.roost.domain

import java.io.File
import java.security.MessageDigest

/**
 * Where attachment bytes live.
 *
 * Bytes do not belong in the database: a single MMS can carry a megabyte, and
 * SQLite rows that large make every query slower and every backup painful. The
 * database stores metadata and a path; this interface owns the files.
 *
 * Implementations must be idempotent for the same message and attachment name,
 * because a send can be retried.
 */
interface AttachmentStorage {
    /**
     * Persists [attachment] for [messageId] and returns the row to store.
     *
     * A path-based attachment is adopted rather than copied: it is already on
     * disk (a received part being forwarded), so copying would double storage
     * for no benefit.
     */
    suspend fun store(messageId: String, attachment: Attachment): StoredAttachment

    /** Absolute path for a stored attachment, or null if it is gone. */
    suspend fun resolve(attachment: StoredAttachment): File?

    /**
     * Removes a stored attachment's bytes. Used to clean up orphans written for
     * a request that lost an idempotency race. Must not throw if already gone.
     */
    suspend fun delete(attachment: StoredAttachment)
}

/**
 * Filesystem implementation rooted at a private directory.
 *
 * Paths are derived from the message id and a sanitised filename, never from
 * user input directly, so a crafted attachment name cannot escape the root.
 */
class FileAttachmentStorage(private val root: File) : AttachmentStorage {

    override suspend fun store(messageId: String, attachment: Attachment): StoredAttachment {
        val safeName = sanitise(attachment.name ?: defaultName(attachment.contentType))
        val dir = File(root, sanitise(messageId)).apply { mkdirs() }
        val target = File(dir, safeName)

        val bytes: ByteArray = attachment.bytes ?: run {
            val source = File(attachment.path!!)
            require(source.isFile) { "attachment path does not exist: ${attachment.path}" }
            // Adopt: point at the existing file instead of copying it.
            return StoredAttachment(
                id = Ulid.generate(),
                messageId = messageId,
                contentType = attachment.contentType,
                name = safeName,
                size = source.length(),
                sha256 = sha256(source),
                localPath = source.absolutePath,
                omitted = false,
            )
        }

        // Write atomically so a crash cannot leave a half-written part that the
        // sender would then happily transmit.
        val tmp = File(dir, "$safeName.part")
        tmp.writeBytes(bytes)
        if (target.exists()) target.delete()
        if (!tmp.renameTo(target)) {
            // Fall back to a copy if rename is unsupported on this filesystem.
            target.writeBytes(bytes)
            tmp.delete()
        }

        return StoredAttachment(
            id = Ulid.generate(),
            messageId = messageId,
            contentType = attachment.contentType,
            name = safeName,
            size = bytes.size.toLong(),
            sha256 = sha256(bytes),
            localPath = target.absolutePath,
            omitted = false,
        )
    }

    override suspend fun resolve(attachment: StoredAttachment): File? {
        val path = attachment.localPath ?: return null
        val file = File(path)
        return file.takeIf { it.isFile }
    }

    override suspend fun delete(attachment: StoredAttachment) {
        val path = attachment.localPath ?: return
        runCatching { File(path).delete() }
    }

    /** Strips directory components and anything outside a conservative set. */
    private fun sanitise(name: String): String {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        val cleaned = base.replace(Regex("[^A-Za-z0-9._-]"), "_").trim('.', '_')
        return cleaned.ifEmpty { "attachment" }.take(120)
    }

    private fun defaultName(contentType: String): String {
        val ext = when (contentType.substringBefore(';').trim().lowercase()) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/gif" -> "gif"
            "image/webp" -> "webp"
            "video/mp4" -> "mp4"
            "video/3gpp" -> "3gp"
            "audio/mp4" -> "m4a"
            "audio/amr" -> "amr"
            "text/plain" -> "txt"
            else -> "bin"
        }
        return "part.$ext"
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().toHex()
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
