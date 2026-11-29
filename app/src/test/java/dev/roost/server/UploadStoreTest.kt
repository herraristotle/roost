package dev.roost.server

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class UploadStoreTest {

    private val root = Files.createTempDirectory("roost-uploads").toFile()
    private var now = 1_000_000L

    @AfterTest
    fun cleanUp() {
        root.deleteRecursively()
    }

    private fun store() = UploadStore(root, { now })

    @Test
    fun `an upload is retrievable by id`() {
        val s = store()
        val ref = s.put("image/jpeg", "photo.jpg", ByteArray(10))
        assertEquals(10, ref.size)
        assertEquals("image/jpeg", ref.contentType)
        assertEquals("image/jpeg", s.get(ref.id)?.contentType)
    }

    @Test
    fun `an upload resolves to a sendable attachment`() {
        val s = store()
        val ref = s.put("image/jpeg", "photo.jpg", ByteArray(10))
        val resolved = s.resolve(listOf(ref.id))
        assertEquals(1, resolved.size)
        assertEquals("image/jpeg", resolved.single().contentType)
        assertTrue(java.io.File(resolved.single().path!!).isFile)
    }

    @Test
    fun `unknown ids resolve to nothing rather than throwing`() {
        val s = store()
        assertEquals(emptyList(), s.resolve(listOf("att_nope")))
    }

    @Test
    fun `an expired upload is swept along with its bytes`() {
        val s = store()
        val ref = s.put("image/png", "a.png", ByteArray(5))
        val path = s.resolve(listOf(ref.id)).single().path!!

        now += 25 * 60 * 60 * 1000
        s.sweep()

        assertNull(s.get(ref.id))
        assertTrue(!java.io.File(path).exists(), "the bytes must be removed too")
        assertEquals(0, s.count())
    }

    @Test
    fun `a fresh upload survives a sweep`() {
        val s = store()
        val ref = s.put("image/png", "a.png", ByteArray(5))
        now += 60 * 60 * 1000
        s.sweep()
        assertEquals(1, s.count())
        assertEquals(1, s.resolve(listOf(ref.id)).size)
    }

    @Test
    fun `ids are unique`() {
        val s = store()
        val ids = (1..100).map { s.put("image/jpeg", "x.jpg", ByteArray(1)).id }.toSet()
        assertEquals(100, ids.size)
    }
}
