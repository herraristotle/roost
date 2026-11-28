package dev.roost.data

import kotlin.test.Test

/** Runs the shared store contract against the in-memory implementation. */
class InMemoryStoreContractTest {
    @Test
    fun `satisfies the store contract`() {
        StoreContract.run(InMemoryStore())
    }
}
