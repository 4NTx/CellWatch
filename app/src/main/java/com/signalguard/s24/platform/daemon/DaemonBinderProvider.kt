package com.signalguard.s24.platform.daemon

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.Process
import androidx.annotation.Keep
import com.signalguard.s24.daemon.IRadioControlService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * ContentProvider receiver for the Binder delivered by [DaemonMain] (UID 2000 shell).
 * Avoids SELinux socket restrictions between untrusted_app and u:r:shell:s0.
 *
 * Uses the fixed [AUTHORITY] for seamless in-place upgrades over existing installs.
 */
@Keep
class DaemonBinderProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle {
        val callingUid = Binder.getCallingUid()
        if (!isAuthorizedUid(callingUid)) {
            throw SecurityException(
                "Unauthorized UID ($callingUid) attempted to access $AUTHORITY"
            )
        }

        val response = Bundle()
        when (method) {
            METHOD_PUT_BINDER -> {
                val binder = extras?.getBinder(EXTRA_BINDER)
                val accepted = if (binder != null) {
                    storeBinder(binder)
                } else {
                    clearBinder()
                    false
                }
                response.putBoolean(EXTRA_OK, accepted)
            }
            METHOD_GET_BINDER -> {
                val active = getBinder()?.asBinder()
                if (active != null) {
                    response.putBinder(EXTRA_BINDER, active)
                    response.putBoolean(EXTRA_OK, true)
                } else {
                    response.putBoolean(EXTRA_OK, false)
                }
            }
            else -> {
                response.putBoolean(EXTRA_OK, false)
            }
        }
        return response
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? = null

    override fun getType(uri: Uri): String? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0

    companion object {
        // Fixed authority for seamless in-place upgrades.
        const val AUTHORITY = "com.signalguard.s24.daemon"
        const val METHOD_PUT_BINDER = "putBinder"
        const val METHOD_GET_BINDER = "getBinder"
        const val EXTRA_BINDER = "binder"
        private const val EXTRA_OK = "ok"

        private const val ROOT_UID = 0
        private const val SHELL_UID = 2000

        private val lock = Any()
        private var rawBinder: IBinder? = null
        private var activeDeathRecipient: IBinder.DeathRecipient? = null

        private val _currentBinderFlow = MutableStateFlow<IRadioControlService?>(null)
        val currentBinderFlow: StateFlow<IRadioControlService?> = _currentBinderFlow.asStateFlow()

        internal fun isAuthorizedUid(uid: Int, ownUid: Int = Process.myUid()): Boolean {
            return uid == ROOT_UID || uid == SHELL_UID || uid == ownUid
        }

        private fun storeBinder(binder: IBinder): Boolean {
            if (!binder.isBinderAlive || !binder.pingBinder()) {
                return false
            }
            val service = IRadioControlService.Stub.asInterface(binder) ?: return false

            synchronized(lock) {
                unlinkCurrentDeathRecipientLocked()
                val deathRecipient = IBinder.DeathRecipient {
                    synchronized(lock) {
                        if (rawBinder === binder) {
                            unlinkCurrentDeathRecipientLocked()
                            rawBinder = null
                            _currentBinderFlow.value = null
                        }
                    }
                }
                val linked = runCatching {
                    binder.linkToDeath(deathRecipient, 0)
                    true
                }.getOrDefault(false)

                if (!linked && !binder.pingBinder()) {
                    rawBinder = null
                    _currentBinderFlow.value = null
                    return false
                }

                rawBinder = binder
                activeDeathRecipient = if (linked) deathRecipient else null
                _currentBinderFlow.value = service
            }
            return true
        }

        fun getBinder(): IRadioControlService? {
            val current = _currentBinderFlow.value ?: return null
            val binder = current.asBinder()
            val alive = runCatching { binder.isBinderAlive && binder.pingBinder() }.getOrDefault(false)
            if (!alive) {
                synchronized(lock) {
                    if (rawBinder === binder) {
                        unlinkCurrentDeathRecipientLocked()
                        rawBinder = null
                        _currentBinderFlow.value = null
                    }
                }
                return null
            }
            return current
        }

        fun isAlive(): Boolean = getBinder() != null

        fun getDaemonUid(): Int? {
            val service = getBinder() ?: return null
            return runCatching { service.uid }.getOrNull()
        }

        fun clearBinder() {
            synchronized(lock) {
                unlinkCurrentDeathRecipientLocked()
                rawBinder = null
                _currentBinderFlow.value = null
            }
        }

        private fun unlinkCurrentDeathRecipientLocked() {
            val oldBinder = rawBinder
            val oldRecipient = activeDeathRecipient
            if (oldBinder != null && oldRecipient != null) {
                runCatching { oldBinder.unlinkToDeath(oldRecipient, 0) }
            }
            activeDeathRecipient = null
        }
    }
}
