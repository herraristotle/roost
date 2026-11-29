package dev.roost.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.roost.data.db.DatabaseFactory
import dev.roost.data.db.RoostDatabase
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Proves the database is actually encrypted at rest, and that the wrong key
 * cannot open it. Without these, "SQLCipher" is an unverified claim.
 */
@RunWith(AndroidJUnit4::class)
class SqlCipherTest {

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        context.deleteDatabase(DB_NAME)
    }

    @After
    fun tearDown() {
        context.deleteDatabase(DB_NAME)
    }

    private fun dbFile(): File = context.getDatabasePath(DB_NAME)

    /** Opens, writes one row, and closes. */
    private fun writeOneRow(key: ByteArray) {
        val db: RoostDatabase = DatabaseFactory.open(context, DB_NAME, key)
        try {
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO conversation (id, participant_key, addresses, title, last_seq, last_message_at, unread_count, archived) " +
                    "VALUES ('c1','k','+15550001',NULL,0,0,0,0)",
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun databaseFileIsNotPlaintextSqlite() {
        writeOneRow(DatabaseFactory.generateKey())

        val bytes = dbFile().readBytes()
        assertTrue("database file should exist and be non-empty", bytes.isNotEmpty())

        // A plain SQLite file starts with "SQLite format 3\u0000". Encrypted must not.
        val header = bytes.take(16).toByteArray().toString(Charsets.US_ASCII)
        assertFalse(
            "database must not have a plaintext SQLite header, found: $header",
            header.startsWith("SQLite format 3"),
        )

        // The stored participant key must not be readable in the raw bytes.
        val raw = bytes.toString(Charsets.ISO_8859_1)
        assertFalse("plaintext content must not be readable in the file", raw.contains("+15550001"))
    }

    @Test
    fun wrongKeyCannotOpenTheDatabase() {
        writeOneRow(DatabaseFactory.generateKey())

        val wrongKey = DatabaseFactory.generateKey()
        var opened = false
        var db: RoostDatabase? = null
        try {
            db = DatabaseFactory.open(context, DB_NAME, wrongKey)
            db.openHelper.readableDatabase.query("SELECT * FROM conversation").use { c ->
                opened = c.moveToFirst()
            }
        } catch (expected: Exception) {
            // Expected: SQLCipher refuses the key.
        } finally {
            db?.close()
        }
        assertFalse("opening with the wrong key must not yield rows", opened)
    }

    private companion object {
        const val DB_NAME = "cipher-test.db"
    }
}
