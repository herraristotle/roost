package dev.roost.data.db

import android.content.Context
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory
import java.security.SecureRandom

/**
 * Opens the database with SQLCipher.
 *
 * Key handling is deliberately separated from opening: production supplies a
 * Keystore-wrapped key via [DatabaseKeyProvider]; tests supply a fixed key. The
 * database never sees the Keystore directly, which keeps it testable.
 */
object DatabaseFactory {

    /**
     * @param passphrase raw bytes of the 32-byte database key. Must not be a
     *   user-chosen password: this is a generated key, wrapped by the Keystore.
     */
    fun open(context: Context, name: String, passphrase: ByteArray): RoostDatabase {
        System.loadLibrary("sqlcipher")
        val factory: SupportSQLiteOpenHelper.Factory =
            SupportOpenHelperFactory(passphrase, null, false)

        return androidx.room.Room.databaseBuilder(context, RoostDatabase::class.java, name)
            .openHelperFactory(factory)
            // Foreign keys are off by default in SQLite; we rely on CASCADE.
            .addCallback(object : androidx.room.RoomDatabase.Callback() {
                override fun onOpen(db: SupportSQLiteDatabase) {
                    db.execSQL("PRAGMA foreign_keys = ON")
                }
            })
            .build()
    }

    /** Generates a fresh 256-bit database key. */
    fun generateKey(): ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) }
}

/**
 * Supplies the database key. The production implementation wraps a random key
 * with an Android Keystore AES-GCM key; the test implementation returns a fixed
 * key. Implementations must not log or export the key.
 */
interface DatabaseKeyProvider {
    fun key(): ByteArray
}
