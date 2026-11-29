package dev.roost.data

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.roost.data.db.DatabaseFactory
import dev.roost.data.db.RoostDatabase
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Runs the same contract against the real Room + SQLCipher store.
 *
 * This is the test that matters for device behaviour: SQLCipher, foreign keys
 * and the atomic DAO either hold the invariants or they do not.
 */
@RunWith(AndroidJUnit4::class)
class RoomStoreContractTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private lateinit var database: RoostDatabase
    private lateinit var store: RoomStore

    @Before
    fun setUp() {
        context.deleteDatabase(DB_NAME)
        // Fixed key for tests only. Production uses a Keystore-wrapped key.
        val key = ByteArray(32) { it.toByte() }
        database = DatabaseFactory.open(context, DB_NAME, key)
        store = RoomStore(database)
    }

    @After
    fun tearDown() {
        database.close()
        context.deleteDatabase(DB_NAME)
    }

    @Test
    fun satisfiesTheStoreContract() = runTest {
        StoreContract.run(store)
    }

    private companion object {
        const val DB_NAME = "contract-test.db"
    }
}
