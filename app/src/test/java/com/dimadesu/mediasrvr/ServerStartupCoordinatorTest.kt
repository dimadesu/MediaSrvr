package com.dimadesu.mediasrvr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ServerStartupCoordinatorTest {

    @Test
    fun midStartupRotation_doesNotCancelAssetCopyOrDoubleStartServer() = runBlocking {
        val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = ServerStartupCoordinator(processScope, Dispatchers.Default)
            val logClearedGate = CompletableDeferred<Unit>()
            val allowAssetFinish = CompletableDeferred<Unit>()
            val clearCount = AtomicInteger(0)
            val prepareCount = AtomicInteger(0)
            val serviceStarts = AtomicInteger(0)
            val nodeStarts = AtomicInteger(0)

            // Activity 1 initiates startup while permission is already granted
            val initiated1 = coordinator.ensureStartup(
                clearOldLog = {
                    clearCount.incrementAndGet()
                    runBlocking { logClearedGate.await() }
                },
                prepareAssets = {
                    prepareCount.incrementAndGet()
                    runBlocking { allowAssetFinish.await() }
                },
                startService = { serviceStarts.incrementAndGet() },
                startNode = { nodeStarts.incrementAndGet() }
            )
            assertTrue(initiated1)
            coordinator.onPermissionResolved(true)

            // Rotate BEFORE log is even cleared: logCleared must still be false (no stale log polling)
            val initiated2 = coordinator.ensureStartup(
                clearOldLog = { clearCount.incrementAndGet() },
                prepareAssets = { prepareCount.incrementAndGet() },
                startService = { serviceStarts.incrementAndGet() },
                startNode = { nodeStarts.incrementAndGet() }
            )
            assertFalse(initiated2)
            assertFalse(coordinator.logCleared.value)
            assertFalse(coordinator.serverStarted.value)

            // Now stale log is cleared
            logClearedGate.complete(Unit)
            coordinator.logCleared.first { it }
            assertFalse(coordinator.serverStarted.value)

            // Asset copy finishes after rotation -> server starts exactly once and signals live Activity
            allowAssetFinish.complete(Unit)
            coordinator.serverStarted.first { it }

            assertEquals(1, clearCount.get())
            assertEquals(1, prepareCount.get())
            assertEquals(1, serviceStarts.get())
            assertEquals(1, nodeStarts.get())
            assertFalse(coordinator.permissionDeniedToastPending.value)
        } finally {
            processScope.cancel()
        }
    }

    @Test
    fun rotationDuringPermissionDialog_startsOncePermissionResolved() = runBlocking {
        val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = ServerStartupCoordinator(processScope, Dispatchers.Default)
            val assetsDone = CompletableDeferred<Unit>()
            val serviceStarts = AtomicInteger(0)
            val nodeStarts = AtomicInteger(0)

            coordinator.ensureStartup(
                clearOldLog = {},
                prepareAssets = { assetsDone.complete(Unit) },
                startService = { serviceStarts.incrementAndGet() },
                startNode = { nodeStarts.incrementAndGet() }
            )

            // Activity 1 defers to onResume, then begins permission request
            coordinator.markPermissionAwaitingResume()
            assertEquals(
                ServerStartupCoordinator.PermissionRequestState.AWAITING_RESUME,
                coordinator.permissionRequestState
            )
            assertTrue(coordinator.consumeAwaitingResume())
            assertEquals(
                ServerStartupCoordinator.PermissionRequestState.IN_FLIGHT,
                coordinator.permissionRequestState
            )

            // Assets finish while dialog is open -> must wait for permission
            assetsDone.await()
            assertFalse(coordinator.serverStarted.value)

            // Activity 2 recreated while dialog is open -> cannot re-trigger permission request
            assertFalse(coordinator.beginPermissionRequest())
            assertFalse(coordinator.consumeAwaitingResume())

            // User grants permission on recreated Activity 2
            coordinator.onPermissionResolved(true)
            coordinator.serverStarted.first { it }

            assertEquals(1, serviceStarts.get())
            assertEquals(1, nodeStarts.get())
            assertEquals(true, coordinator.permissionResult)
        } finally {
            processScope.cancel()
        }
    }

    @Test
    fun permissionDenied_startsNodeWithoutForegroundServiceAndQueuesToast() = runBlocking {
        val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = ServerStartupCoordinator(processScope, Dispatchers.Default)
            val serviceStarts = AtomicInteger(0)
            val nodeStarts = AtomicInteger(0)

            coordinator.ensureStartup(
                clearOldLog = {},
                prepareAssets = {},
                startService = { serviceStarts.incrementAndGet() },
                startNode = { nodeStarts.incrementAndGet() }
            )
            coordinator.onPermissionResolved(false)
            coordinator.serverStarted.first { it }

            assertEquals(0, serviceStarts.get())
            assertEquals(1, nodeStarts.get())
            assertTrue(coordinator.permissionDeniedToastPending.value)

            coordinator.consumePermissionDeniedToast()
            assertFalse(coordinator.permissionDeniedToastPending.value)
        } finally {
            processScope.cancel()
        }
    }

    @Test
    fun rotationBeforeOnResume_preservesAwaitingResumeForRecreatedActivity() = runBlocking {
        val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = ServerStartupCoordinator(processScope, Dispatchers.Default)
            coordinator.markPermissionAwaitingResume()

            // Recreated Activity reaches onResume and consumes the pending prompt once
            assertTrue(coordinator.consumeAwaitingResume())
            assertFalse(coordinator.consumeAwaitingResume())
        } finally {
            processScope.cancel()
        }
    }

    @Test
    fun permissionGrantedLaterInSettings_promotesForegroundServiceWithoutRestartingNode() = runBlocking {
        val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = ServerStartupCoordinator(processScope, Dispatchers.Default)
            val serviceStarts = AtomicInteger(0)
            val nodeStarts = AtomicInteger(0)

            coordinator.ensureStartup(
                clearOldLog = {},
                prepareAssets = {},
                startService = { serviceStarts.incrementAndGet() },
                startNode = { nodeStarts.incrementAndGet() }
            )
            coordinator.onPermissionResolved(false)
            coordinator.serverStarted.first { it }

            assertEquals(0, serviceStarts.get())
            assertEquals(1, nodeStarts.get())
            assertFalse(coordinator.isForegroundServiceStarted)

            // User enables notification permission in Android Settings and returns to MainActivity
            coordinator.onPermissionResolved(true)
            // Duplicate resume check must be idempotent
            coordinator.onPermissionResolved(true)

            assertEquals(1, serviceStarts.get())
            assertEquals(1, nodeStarts.get())
            assertTrue(coordinator.isForegroundServiceStarted)
            assertEquals(true, coordinator.permissionResult)
            assertFalse(coordinator.permissionDeniedToastPending.value)
        } finally {
            processScope.cancel()
        }
    }

    @Test
    fun localNetworkDenied_startsServiceAndNodeAndQueuesLocalNetworkToast() = runBlocking {
        val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = ServerStartupCoordinator(processScope, Dispatchers.Default)
            val serviceStarts = AtomicInteger(0)
            val nodeStarts = AtomicInteger(0)

            coordinator.ensureStartup(
                clearOldLog = {},
                prepareAssets = {},
                startService = { serviceStarts.incrementAndGet() },
                startNode = { nodeStarts.incrementAndGet() }
            )
            coordinator.onPermissionResolved(granted = true, localNetworkGranted = false)
            coordinator.serverStarted.first { it }

            assertEquals(1, serviceStarts.get())
            assertEquals(1, nodeStarts.get())
            assertFalse(coordinator.permissionDeniedToastPending.value)
            assertTrue(coordinator.localNetworkDeniedToastPending.value)

            coordinator.consumeLocalNetworkDeniedToast()
            assertFalse(coordinator.localNetworkDeniedToastPending.value)
        } finally {
            processScope.cancel()
        }
    }

    @Test
    fun bothPermissionsDenied_startsNodeOnlyAndQueuesBothToasts() = runBlocking {
        val processScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val coordinator = ServerStartupCoordinator(processScope, Dispatchers.Default)
            val serviceStarts = AtomicInteger(0)
            val nodeStarts = AtomicInteger(0)

            coordinator.ensureStartup(
                clearOldLog = {},
                prepareAssets = {},
                startService = { serviceStarts.incrementAndGet() },
                startNode = { nodeStarts.incrementAndGet() }
            )
            coordinator.onPermissionResolved(granted = false, localNetworkGranted = false)
            coordinator.serverStarted.first { it }

            assertEquals(0, serviceStarts.get())
            assertEquals(1, nodeStarts.get())
            assertTrue(coordinator.permissionDeniedToastPending.value)
            assertTrue(coordinator.localNetworkDeniedToastPending.value)
        } finally {
            processScope.cancel()
        }
    }
}
