package dev.roost.domain

/**
 * Conservative phone-number normalisation.
 *
 * This is deliberately *not* a full E.164 parser. It keeps a leading `+` when
 * present, strips formatting, and derives a comparison key from the digits
 * alone so that `+1 (555) 123-4567` and `15551234567` resolve to the same
 * conversation. Full libphonenumber parsing is a later improvement; the
 * comparison key is the only thing conversation identity depends on, and it is
 * stable under this scheme.
 */
object PhoneNumber {

    /** Digits only, no separators, no plus. */
    fun digits(raw: String): String = raw.filter { it.isDigit() }

    /** Normalised display/storage form: `+` prefix when the input had one. */
    fun normalize(raw: String): String {
        val d = digits(raw)
        require(d.isNotEmpty()) { "phone number has no digits: '$raw'" }
        return if (raw.trimStart().startsWith("+")) "+$d" else d
    }

    /**
     * Identity key for a participant set: sorted digit strings, comma-joined.
     * Order-independent, so A+B and B+A are the same conversation.
     */
    fun participantKey(addresses: Collection<String>): String =
        addresses.map { digits(it) }
            .filter { it.isNotEmpty() }
            .distinct()
            .sorted()
            .joinToString(",")

    /** Key for a direct conversation, which is symmetric in both participants. */
    fun directKey(a: String, b: String): String = participantKey(listOf(a, b))
}
