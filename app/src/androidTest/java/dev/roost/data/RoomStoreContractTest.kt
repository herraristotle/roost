package dev.roost.data

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.roost.data.db.DatabaseFactory
import org.junit.After
import org.junit.Before
import org.junit.Test
import kotlinx.coroutines.test.runTest
import org.junit.runner.RunWith

/**
 * Runs the same contract against the real Room + SQLCipher store.
 *
 * This is the test that matters for device behaviour: SQLCipher, foreign keys
 * and the atomic DAO either hold the invariants or they do not.
 */
@RunWith(AndroidJUnit4::class)
class RoomStoreContractTest {

    private lateinit var database: dev.roost.data.db.RoostDatabase
    private lateinit var store: RoomStore

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        // Fixed key for tests only. Production uses a Keystore-wrapped key.
        val key = ByteArray(32) { it.toByte() }
        database = DatabaseFactory.open(context, "contract-test.db", key)
        store = RoomStore(database)
    }

    @After
    fun tearDown() {
        database.close()
        ApplicationProvider.getApplicationContext<android.content.Context>()
            .deleteDatabase("contract-test.db")
    }

    @Test
    fun satisfiesTheStoreContract() {
        StoreContract.run(store)
    }
}
