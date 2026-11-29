package dev.roost.server

import dev.roost.domain.Attachment
import dev.roost.domain.Ulid
import java.io.File

/**
 * Uploaded attachments, awaiting a send.
 *
 * Uploads are stored separately from sent messages because an upload may never
 * be sent, may be sent more than once, or may be abandoned. The id is opaque and
 * unguessable; the bytes live in a private directory under a name derived from
 * the id, never from the client-supplied filename.
 *
 * Uploads are swept after [ttlMs]: an abandoned 4 MB upload should not sit on the
 * phone forever, and a phone's storage is finite.
 */
class UploadStore(
    private val root: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val ttlMs: Long = 24 * 60 * 60 * 1000L,
) {

    private data class Upload(
        val id: String,
        val contentType: String,
        val name: String?,
        val path: String,
        val size: Long,
        val uploadedAt: Long,
    )

    private val uploads = mutableMapOf<String, Upload>()

    fun put(contentType: String, name: String?, bytes: ByteArray): AttachmentRef {
        root.mkdirs()
        val id = newAttachmentId()
        val file = File(root, id.removePrefix("att_") + ".bin")
        file.writeBytes(bytes)
        uploads[id] = Upload(
            id = id,
            contentType = contentType,
            name = name,
            path = file.absolutePath,
            size = bytes.size.toLong(),
            uploadedAt = clock(),
        )
        return AttachmentRef(id, contentType, bytes.size.toLong())
    }

    /** Resolves ids to attachments for a send. Unknown ids yield fewer results. */
    fun resolve(ids: List<String>): List<Attachment> =
        ids.mapNotNull { id ->
            val upload = uploads[id] ?: return@mapNotNull null
            if (!File(upload.path).isFile) return@mapNotNull null
            Attachment(contentType = upload.contentType, name = upload.name, path = upload.path)
        }

    fun get(id: String): AttachmentRef? = uploads[id]?.let { AttachmentRef(it.id, it.contentType, it.size) }

    /** Removes uploads older than the TTL, and their bytes. */
    fun sweep() {
        val cutoff = clock() - ttlMs
        val expired = uploads.values.filter { it.uploadedAt < cutoff }
        expired.forEach {
            runCatching { File(it.path).delete() }
            uploads.remove(it.id)
        }
    }

    fun count(): Int = uploads.size
}
