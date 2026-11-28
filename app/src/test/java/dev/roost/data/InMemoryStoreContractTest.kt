package dev.roost.data

import kotlin.test.Test
import kotlinx.coroutines.test.runTest

/** Runs the shared store contract against the in-memory implementation. */
class InMemoryStoreContractTest {
    @Test
    fun `satisfies the store contract`() = runTest {
        StoreContract.run(InMemoryStore())
    }
}
