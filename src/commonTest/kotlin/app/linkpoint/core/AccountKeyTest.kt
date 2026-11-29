package app.linkpoint.core

import app.linkpoint.core.login.AccountKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class AccountKeyTest {
    @Test fun spellingsOfOneAccountShareAKey() {
        val k = AccountKey.of("agni", "Test Resident")
        assertEquals(k, AccountKey.of("agni", "test.resident"))
        assertEquals(k, AccountKey.of("agni", " Test_Resident "))
        assertEquals(k, AccountKey.of("agni", "test"))
    }
    @Test fun gridsAndAccountsDiffer() {
        assertNotEquals(AccountKey.of("agni", "a b"), AccountKey.of("aditi", "a b"))
        assertNotEquals(AccountKey.of("agni", "a b"), AccountKey.of("agni", "a c"))
    }
    @Test fun keyMatchesThePinnedStorageVector() {
        // sha256("agni\ntest resident") — design §6. If this ever
        // changes, every account stored under the old key is orphaned;
        // that must be a deliberate migration, never a silent drift.
        assertEquals(
            "35e7e6f135b438fbb728d4d7475427f6836ea6ec7eddcd9813d64296f2408dd1",
            AccountKey.of("agni", "Test Resident"),
        )
    }
}
