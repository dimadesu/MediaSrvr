package com.dimadesu.mediasrvr

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Process-scoped startup coordinator that survives Activity recreation (orientation/config changes)
 * as well as Back-navigation while the foreground service keeps the process alive.
 *
 * Coordinates two parallel prerequisites before starting Node.js:
 *  1. Asset preparation (delete stale log, copy bundled nodejs-project if APK updated) on an
 *     application-lived coroutine scope (never cancelled by Activity destruction).
 *  2. Notification permission resolution (granted / denied / not needed).
 */
internal class ServerStartupCoordinator(
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    enum class PermissionRequestState { NONE, AWAITING_RESUME, IN_FLIGHT }

    private val lock = Any()

    private var startupInitiated = false
    private var assetsReady = false
    private var _permissionResult: Boolean? = null
    private var nodeStarted = false
    private var _permissionRequestState = PermissionRequestState.NONE

    private var startServiceAction: (() -> Unit)? = null
    private var startNodeAction: (() -> Unit)? = null

    private val _logCleared = MutableStateFlow(false)
    val logCleared: StateFlow<Boolean> = _logCleared.asStateFlow()

    private val _serverStarted = MutableStateFlow(false)
    val serverStarted: StateFlow<Boolean> = _serverStarted.asStateFlow()

    private val _permissionDeniedToastPending = MutableStateFlow(false)
    val permissionDeniedToastPending: StateFlow<Boolean> = _permissionDeniedToastPending.asStateFlow()

    val permissionResult: Boolean?
        get() = synchronized(lock) { _permissionResult }

    val permissionRequestState: PermissionRequestState
        get() = synchronized(lock) { _permissionRequestState }

    /**
     * Ensures the one-time IO startup work (clearing stale logs + copying assets) is launched
     * on the process-scoped [scope], so Activity recreation will not cancel it.
     *
     * Returns `true` if this call initiated startup for the first time, `false` if already initiated.
     */
    fun ensureStartup(
        clearOldLog: () -> Unit,
        prepareAssets: () -> Unit,
        startService: () -> Unit,
        startNode: () -> Unit,
    ): Boolean {
        synchronized(lock) {
            if (!nodeStarted) {
                startServiceAction = startService
                startNodeAction = startNode
            }
            if (startupInitiated) return false
            startupInitiated = true
        }

        scope.launch(ioDispatcher) {
            clearOldLog()
            _logCleared.value = true

            prepareAssets()
            synchronized(lock) {
                assetsReady = true
            }
            tryStart()
        }
        return true
    }

    fun markPermissionAwaitingResume() {
        synchronized(lock) {
            if (_permissionResult == null && _permissionRequestState != PermissionRequestState.IN_FLIGHT) {
                _permissionRequestState = PermissionRequestState.AWAITING_RESUME
            }
        }
    }

    /**
     * Atomically transitions from NONE/AWAITING_RESUME to IN_FLIGHT.
     * Returns `true` if the caller should now launch the system permission prompt.
     */
    fun beginPermissionRequest(): Boolean {
        synchronized(lock) {
            if (_permissionResult != null || _permissionRequestState == PermissionRequestState.IN_FLIGHT) {
                return false
            }
            _permissionRequestState = PermissionRequestState.IN_FLIGHT
            return true
        }
    }

    /**
     * Atomically consumes AWAITING_RESUME -> IN_FLIGHT when Activity reaches onResume().
     * Returns `true` if the caller should now launch the system permission prompt.
     */
    fun consumeAwaitingResume(): Boolean {
        synchronized(lock) {
            if (_permissionResult != null || _permissionRequestState != PermissionRequestState.AWAITING_RESUME) {
                return false
            }
            _permissionRequestState = PermissionRequestState.IN_FLIGHT
            return true
        }
    }

    fun onPermissionResolved(granted: Boolean) {
        synchronized(lock) {
            _permissionResult = granted
            _permissionRequestState = PermissionRequestState.NONE
        }
        tryStart()
    }

    fun consumePermissionDeniedToast() {
        _permissionDeniedToastPending.value = false
    }

    private fun tryStart() {
        val granted: Boolean
        val serviceAction: (() -> Unit)?
        val nodeAction: (() -> Unit)?
        synchronized(lock) {
            val resolved = _permissionResult ?: return
            if (!assetsReady || nodeStarted) return
            nodeStarted = true
            granted = resolved
            serviceAction = startServiceAction
            nodeAction = startNodeAction
            startServiceAction = null
            startNodeAction = null
        }

        if (granted) {
            serviceAction?.invoke()
            nodeAction?.invoke()
        } else {
            _permissionDeniedToastPending.value = true
            nodeAction?.invoke()
        }
        _serverStarted.value = true
    }
}

internal object ServerStartupManager {
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val coordinator = ServerStartupCoordinator(processScope)
}
