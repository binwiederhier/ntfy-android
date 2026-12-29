package io.heckel.ntfy.account

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PrefsPlannerTest {
    @Test
    fun firstSync_merge_accountWinsWhereSet() {
        val plan = PrefsPlanner.plan(
            local = SyncedPrefs(minPriority = 1, deleteAfter = 2592000),
            remote = SyncedPrefs(minPriority = 4, deleteAfter = null),
            synced = null,
            firstSyncMode = FirstSyncMode.MERGE
        )
        assertEquals(SyncedPrefs(minPriority = 4, deleteAfter = null), plan.setLocal)
        assertTrue(plan.setRemote.isEmpty()) // Logging in must not push this phone's defaults to the account
        assertEquals(SyncedPrefs(minPriority = 4, deleteAfter = 2592000), plan.synced)
    }

    @Test
    fun firstSync_useAccount_isLikeMerge() {
        val plan = PrefsPlanner.plan(
            local = SyncedPrefs(minPriority = 3, deleteAfter = 86400),
            remote = SyncedPrefs(minPriority = null, deleteAfter = 604800),
            synced = null,
            firstSyncMode = FirstSyncMode.USE_ACCOUNT
        )
        assertEquals(SyncedPrefs(minPriority = null, deleteAfter = 604800), plan.setLocal)
        assertTrue(plan.setRemote.isEmpty())
        assertEquals(SyncedPrefs(minPriority = 3, deleteAfter = 604800), plan.synced)
    }

    @Test
    fun firstSync_usePhone_pushesWhatDiffers() {
        val plan = PrefsPlanner.plan(
            local = SyncedPrefs(minPriority = 3, deleteAfter = 86400),
            remote = SyncedPrefs(minPriority = 3, deleteAfter = 604800),
            synced = null,
            firstSyncMode = FirstSyncMode.USE_PHONE
        )
        assertTrue(plan.setLocal.isEmpty())
        assertEquals(SyncedPrefs(minPriority = null, deleteAfter = 86400), plan.setRemote)
        assertEquals(SyncedPrefs(minPriority = 3, deleteAfter = 86400), plan.synced)
    }

    @Test
    fun laterSync_changedSideWins() {
        val plan = PrefsPlanner.plan(
            local = SyncedPrefs(minPriority = 5, deleteAfter = 86400), // Min priority changed on this phone
            remote = SyncedPrefs(minPriority = 1, deleteAfter = 604800), // Auto delete changed elsewhere
            synced = SyncedPrefs(minPriority = 1, deleteAfter = 86400)
        )
        assertEquals(SyncedPrefs(minPriority = null, deleteAfter = 604800), plan.setLocal)
        assertEquals(SyncedPrefs(minPriority = 5, deleteAfter = null), plan.setRemote)
        assertEquals(SyncedPrefs(minPriority = 5, deleteAfter = 604800), plan.synced)
    }

    @Test
    fun laterSync_bothChanged_accountWins() {
        val plan = PrefsPlanner.plan(
            local = SyncedPrefs(minPriority = 5, deleteAfter = 0),
            remote = SyncedPrefs(minPriority = 2, deleteAfter = 0),
            synced = SyncedPrefs(minPriority = 1, deleteAfter = 86400)
        )
        assertEquals(SyncedPrefs(minPriority = 2, deleteAfter = null), plan.setLocal)
        assertTrue(plan.setRemote.isEmpty())
        assertEquals(SyncedPrefs(minPriority = 2, deleteAfter = 0), plan.synced)
    }

    @Test
    fun laterSync_changedOnPhone_accountNeverSet_isPushed() {
        val plan = PrefsPlanner.plan(
            local = SyncedPrefs(minPriority = 4, deleteAfter = 2592000),
            remote = SyncedPrefs(minPriority = null, deleteAfter = null),
            synced = SyncedPrefs(minPriority = 1, deleteAfter = 2592000)
        )
        assertTrue(plan.setLocal.isEmpty())
        assertEquals(SyncedPrefs(minPriority = 4, deleteAfter = null), plan.setRemote)
        assertEquals(SyncedPrefs(minPriority = 4, deleteAfter = 2592000), plan.synced)
    }

    @Test
    fun nothingChanged_isEmpty() {
        val prefs = SyncedPrefs(minPriority = 3, deleteAfter = 604800)
        val plan = PrefsPlanner.plan(local = prefs, remote = prefs, synced = prefs)
        assertTrue(plan.isEmpty())
        assertEquals(prefs, plan.synced)
    }

    @Test
    fun failedPush_isRetried() {
        val synced = SyncedPrefs(minPriority = 1, deleteAfter = 86400)
        val local = SyncedPrefs(minPriority = 5, deleteAfter = 86400)
        val remote = SyncedPrefs(minPriority = 1, deleteAfter = 86400)
        val plan = PrefsPlanner.plan(local, remote, synced)
        assertEquals(synced, plan.syncedAfterFailedPush())

        // Next round sees the same difference and pushes again, instead of taking the account's old value
        val next = PrefsPlanner.plan(local, remote, plan.syncedAfterFailedPush())
        assertEquals(5, next.setRemote.minPriority)
        assertNull(next.setLocal.minPriority)
    }

    @Test
    fun failedFirstPush_isRetried() {
        // "Use this phone's settings" on the first sync, but the account could not be changed
        val local = SyncedPrefs(minPriority = 5, deleteAfter = 86400)
        val remote = SyncedPrefs(minPriority = 1, deleteAfter = null)
        val plan = PrefsPlanner.plan(local, remote, synced = null, firstSyncMode = FirstSyncMode.USE_PHONE)
        assertEquals(local, plan.setRemote)

        // Next round still pushes the phone's, instead of taking the account's old value or forgetting about it
        val next = PrefsPlanner.plan(local, remote, plan.syncedAfterFailedPush())
        assertEquals(local, next.setRemote)
        assertTrue(next.setLocal.isEmpty())
    }

    @Test
    fun failedPush_keepsWhatWasTakenFromTheAccount() {
        val plan = PrefsPlanner.plan(
            local = SyncedPrefs(minPriority = 5, deleteAfter = 86400),
            remote = SyncedPrefs(minPriority = 1, deleteAfter = 604800),
            synced = SyncedPrefs(minPriority = 1, deleteAfter = 86400)
        )
        assertEquals(SyncedPrefs(minPriority = 1, deleteAfter = 604800), plan.syncedAfterFailedPush())
    }
}
