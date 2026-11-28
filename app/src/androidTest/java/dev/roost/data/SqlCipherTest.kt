package dev.roost.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.roost.data.db.DatabaseFactory
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Proves the database is actually encrypted at rest, and that the wrong key
 * cannot open it. Without these, "SQLCipher" is an unverified claim.
 */
@RunWith(AndroidJUnit4::class)
class SqlCipherTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()
    private val dbName = "cipher-test.db"

    private fun dbFile(): File = context.getDatabasePath(dbName)

    @Test
    fun `database file is not plaintext sqlite`() {
        val key = DatabaseFactory.generateKey()
        DatabaseFactory.open(context, dbName, key).use { db ->
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO conversation (id, participant_key, addresses, title, last_seq, last_message_at, unread_count, archived) " +
                    "VALUES ('c1','k','+15550001',NULL,0,0,0,0)",
            )
        }

        val bytes = dbFile().readBytes()
        assertTrue("database file should exist and be non-empty", bytes.isNotEmpty())

        // A plain SQLite file starts with "SQLite format 3\0". An encrypted one must not.
        val header = bytes.take(16).toByteArray().toString(Charsets.US_ASCII)
        assertFalse("database must not have a plaintext SQLite header, found: $header", header.startsWith("SQLite format 3"))

        // The participant key must not appear in the raw bytes.
        val raw = bytes.toString(Charsets.ISO_8859_1)
        assertFalse("plaintext content must not be readable in the file", raw.contains("+15550001"))
    }

    @Test
    fun `wrong key cannot open the database`() {
        val key = DatabaseFactory.generateKey()
        DatabaseFactory.open(context, dbName, key).use { db ->
            db.openHelper.writableDatabase.execSQL(
                "INSERT INTO conversation (id, participant_key, addresses, title, last_seq, last_message_at, unread_count, archived) " +
                    "VALUES ('c1','k','+15550001',NULL,0,0,0,0)",
            )
        }

        val wrongKey = DatabaseFactory.generateKey()
        var failed = false
        try {
            DatabaseFactory.open(context, dbName, wrongKey).use { db ->
                db.openHelper.readableDatabase.query("SELECT * FROM conversation").use { c ->
                    c.moveToFirst()
                }
            }
        } catch (expected: Exception) {
            failed = true
        }
        assertTrue("opening with the wrong key must fail", failed)
    }
}
