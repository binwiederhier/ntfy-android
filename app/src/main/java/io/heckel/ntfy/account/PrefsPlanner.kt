package io.heckel.ntfy.account

/**
 * The global notification settings an ntfy account stores (see NotificationPrefs in the server's user/types.go).
 * Null means "not set": on the account that's a setting nobody ever changed, and in a plan it's "leave as is".
 */
data class SyncedPrefs(
    val minPriority: Int?, // 1 (any) to 5 (max only)
    val deleteAfter: Long? // Seconds, 0 for never
) {
    fun isEmpty(): Boolean {
        return minPriority == null && deleteAfter == null
    }
}

/**
 * The changes needed to bring the phone's settings and the account's in line.
 */
class PrefsPlan(
    val setLocal: SyncedPrefs, // Settings to change on the phone
    val setRemote: SyncedPrefs, // Settings to change on the account
    val synced: SyncedPrefs, // State to remember for the next sync, if the remote change succeeds
    private val syncedBefore: SyncedPrefs
) {
    fun isEmpty(): Boolean {
        return setLocal.isEmpty() && setRemote.isEmpty()
    }

    /**
     * Returns the state to remember if changing the account failed. What was meant for the account is remembered
     * as before, so the next sync sees the same difference and tries again, rather than mistaking the account's
     * old value for a change made on another device.
     */
    fun syncedAfterFailedPush(): SyncedPrefs {
        return SyncedPrefs(
            minPriority = if (setRemote.minPriority != null) syncedBefore.minPriority else synced.minPriority,
            deleteAfter = if (setRemote.deleteAfter != null) syncedBefore.deleteAfter else synced.deleteAfter
        )
    }
}

/**
 * Decides how to sync the global notification settings between the phone and the ntfy account, without touching
 * either. Same idea as [SyncPlanner]: a three-way merge against what was synced last time. The side that changed
 * a setting since then wins; if both did, the account wins.
 *
 * On the first sync, the account's settings are taken where it has any. The phone's settings are not pushed just
 * because the account has none (logging in must not overwrite the web app's defaults with this phone's), unless
 * the user chose [FirstSyncMode.USE_PHONE].
 */
object PrefsPlanner {
    fun plan(local: SyncedPrefs, remote: SyncedPrefs, synced: SyncedPrefs?, firstSyncMode: FirstSyncMode = FirstSyncMode.MERGE): PrefsPlan {
        val first = synced == null
        val minPriority = decide(local.minPriority, remote.minPriority, synced?.minPriority, first, firstSyncMode)
        val deleteAfter = decide(local.deleteAfter, remote.deleteAfter, synced?.deleteAfter, first, firstSyncMode)
        return PrefsPlan(
            setLocal = SyncedPrefs(minPriority.setLocal, deleteAfter.setLocal),
            setRemote = SyncedPrefs(minPriority.setRemote, deleteAfter.setRemote),
            synced = SyncedPrefs(minPriority.synced, deleteAfter.synced),
            syncedBefore = synced ?: SyncedPrefs(local.minPriority, local.deleteAfter) // Before the first sync, only the phone's values are known
        )
    }

    private class Decision<T>(val setLocal: T?, val setRemote: T?, val synced: T?)

    private fun <T> decide(local: T?, remote: T?, synced: T?, first: Boolean, firstSyncMode: FirstSyncMode): Decision<T> {
        val keepLocal = when {
            local == remote -> null
            first -> firstSyncMode == FirstSyncMode.USE_PHONE || remote == null
            remote != null && remote != synced -> false // Changed elsewhere (or on both sides: the account wins)
            else -> true // Only the phone changed it
        }
        return when (keepLocal) {
            null -> Decision(setLocal = null, setRemote = null, synced = local)
            false -> Decision(setLocal = remote, setRemote = null, synced = remote)
            true -> {
                // An account that never had the setting is only given it when it changed on the phone
                val push = if (first) firstSyncMode == FirstSyncMode.USE_PHONE else local != synced
                Decision(setLocal = null, setRemote = if (push) local else null, synced = local)
            }
        }
    }
}
