package dev.roost.domain

/**
 * An attachment to be sent.
 *
 * Exactly one of [bytes] or [path] is set. `path` is used when the bytes are
 * already on disk (received MMS parts, uploaded files); the platform gateway
 * reads the file rather than the domain loading it into memory.
 */
data class Attachment(
    val contentType: String,
    val name: String?,
    val bytes: ByteArray? = null,
    val path: String? = null,
) {
    init {
        require((bytes == null) != (path == null)) {
            "attachment must have exactly one of bytes or path"
        }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Attachment) return false
        return contentType == other.contentType &&
            name == other.name &&
            path == other.path &&
            (bytes?.contentEquals(other.bytes ?: ByteArray(0)) ?: (other.bytes == null))
    }

    override fun hashCode(): Int {
        var result = contentType.hashCode()
        result = 31 * result + (name?.hashCode() ?: 0)
        result = 31 * result + (path?.hashCode() ?: 0)
        result = 31 * result + (bytes?.contentHashCode() ?: 0)
        return result
    }
}
