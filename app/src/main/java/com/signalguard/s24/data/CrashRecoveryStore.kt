package com.signalguard.s24.data

import android.content.Context
import android.content.SharedPreferences
import com.signalguard.s24.domain.model.CrashRecoveryState
import com.signalguard.s24.domain.model.PendingRestore

/**
 * Synchronous persistence abstraction allowing pure JVM unit testing.
 */
interface CrashRecoveryBacking {
    fun writeSync(state: CrashRecoveryState): Boolean
    fun read(): CrashRecoveryState
    fun clearSync(): Boolean
}

private class SharedPreferencesCrashRecoveryBacking(
    private val prefs: SharedPreferences
) : CrashRecoveryBacking {

    override fun writeSync(state: CrashRecoveryState): Boolean {
        return prefs.edit()
            .putString(CrashRecoveryStore.KEY_PENDING, state.pending.name)
            .putInt(CrashRecoveryStore.KEY_ORIGINAL_SUB_ID, state.originalSubId)
            .putInt(CrashRecoveryStore.KEY_ORIGINAL_NETWORK_MODE, state.originalNetworkMode)
            .putLong(CrashRecoveryStore.KEY_SAVED_AT_MS, state.savedAtMs)
            .putString(CrashRecoveryStore.KEY_REASON, state.reason)
            .commit()
    }

    override fun read(): CrashRecoveryState {
        val rawPending = prefs.getString(CrashRecoveryStore.KEY_PENDING, null)
        val pending = PendingRestore.entries.firstOrNull { it.name == rawPending }
            ?: PendingRestore.NONE
        if (pending == PendingRestore.NONE) {
            return CrashRecoveryStore.EMPTY_STATE
        }
        return CrashRecoveryState(
            pending = pending,
            originalSubId = prefs.getInt(CrashRecoveryStore.KEY_ORIGINAL_SUB_ID, -1),
            originalNetworkMode = prefs.getInt(CrashRecoveryStore.KEY_ORIGINAL_NETWORK_MODE, -1),
            savedAtMs = prefs.getLong(CrashRecoveryStore.KEY_SAVED_AT_MS, 0L),
            reason = prefs.getString(CrashRecoveryStore.KEY_REASON, "").orEmpty()
        )
    }

    override fun clearSync(): Boolean {
        return prefs.edit()
            .remove(CrashRecoveryStore.KEY_PENDING)
            .remove(CrashRecoveryStore.KEY_ORIGINAL_SUB_ID)
            .remove(CrashRecoveryStore.KEY_ORIGINAL_NETWORK_MODE)
            .remove(CrashRecoveryStore.KEY_SAVED_AT_MS)
            .remove(CrashRecoveryStore.KEY_REASON)
            .commit()
    }
}

/**
 * Synchronous (commit-backed) store for pending radio restore state.
 * Ensures that if the process dies during a mobile data toggle, network mode switch,
 * or airplane cycle, the service rolls back safely on next startup.
 *
 * Uses the fixed [PREFS_NAME] for seamless in-place upgrades over existing installs.
 */
class CrashRecoveryStore(private val backing: CrashRecoveryBacking) {

    private val lock = Any()

    constructor(context: Context) : this(
        SharedPreferencesCrashRecoveryBacking(
            context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        )
    )

    fun savePending(
        pending: PendingRestore,
        originalSubId: Int = -1,
        originalNetworkMode: Int = -1,
        savedAtMs: Long = System.currentTimeMillis(),
        reason: String = ""
    ): Boolean {
        return savePending(
            CrashRecoveryState(
                pending = pending,
                originalSubId = originalSubId,
                originalNetworkMode = originalNetworkMode,
                savedAtMs = savedAtMs,
                reason = reason
            )
        )
    }

    fun savePending(state: CrashRecoveryState): Boolean {
        synchronized(lock) {
            return if (state.pending == PendingRestore.NONE) {
                backing.clearSync()
            } else {
                backing.writeSync(state)
            }
        }
    }

    fun readPending(): CrashRecoveryState {
        synchronized(lock) {
            return backing.read()
        }
    }

    fun clear(): Boolean {
        synchronized(lock) {
            return backing.clearSync()
        }
    }

    companion object {
        // Fixed legacy SharedPreferences name for seamless in-place upgrades.
        const val PREFS_NAME = "signalguard_crash_recovery"

        const val KEY_PENDING = "pending_restore"
        const val KEY_ORIGINAL_SUB_ID = "original_sub_id"
        const val KEY_ORIGINAL_NETWORK_MODE = "original_network_mode"
        const val KEY_SAVED_AT_MS = "saved_at_ms"
        const val KEY_REASON = "reason"

        val EMPTY_STATE = CrashRecoveryState(
            pending = PendingRestore.NONE,
            originalSubId = -1,
            originalNetworkMode = -1,
            savedAtMs = 0L,
            reason = ""
        )
    }
}
