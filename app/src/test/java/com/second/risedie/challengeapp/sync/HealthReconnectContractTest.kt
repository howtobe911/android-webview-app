package com.second.risedie.challengeapp.sync

import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

class HealthReconnectContractTest {
    @Test fun offlineRecoveryPersistsWithoutCancellingInflightWork() {
        val worker = source("sync/HealthSyncWorker.kt")
        assertTrue(worker.contains("NetworkType.CONNECTED"))
        assertTrue(worker.contains("enqueueUniqueWork(IMMEDIATE_WORK, ExistingWorkPolicy.KEEP"))
        assertTrue(worker.contains("HealthSyncConfigStore(appContext).load() == null"))
    }

    @Test fun connectivityReturnStartsForegroundRecovery() {
        val activity = source("ui/ChallengeWebViewActivity.kt")
        val monitor = source("sync/HealthNetworkRecoveryMonitor.kt")
        assertTrue(activity.contains("networkRecoveryMonitor.start()"))
        assertTrue(activity.substringAfter("override fun onDestroy()").contains("networkRecoveryMonitor.stop()"))
        assertTrue(activity.contains("requestForegroundSync(\"network_restored\")"))
        assertTrue(monitor.contains("registerDefaultNetworkCallback"))
        assertTrue(monitor.contains("NET_CAPABILITY_VALIDATED"))
        assertTrue(monitor.contains("onDisconnected()"))
    }

    @Test fun bootAndConfigurationQueueRecovery() {
        val manifest = sequenceOf(File("app/src/main/AndroidManifest.xml"), File("src/main/AndroidManifest.xml")).first { it.isFile }.readText()
        assertTrue(manifest.contains("RECEIVE_BOOT_COMPLETED"))
        assertTrue(manifest.contains("HealthBootReceiver"))
        assertTrue(source("sync/HealthBootReceiver.kt").contains("HealthSyncWorker.enqueueImmediate(context)"))
        assertTrue(source("bridge/ChallengeAppBridge.kt").contains("HealthSyncWorker.enqueuePeriodic(context)"))
        assertTrue(source("bridge/ChallengeAppBridge.kt").contains("foregroundSyncEngine.startForegroundLoop()"))
    }

    @Test fun currentDayUploadPrecedesHistoricalDetailPoll() {
        val coordinator = source("sync/HealthSyncCoordinator.kt")
        assertTrue(coordinator.indexOf("apiClient.postSourceSync(config, body, syncWindow.serverDay, sessionId)") <
            coordinator.indexOf("val detailAttempt = runCatching"))
        assertFalse(coordinator.contains("filter { it.activity_date == syncWindow.serverDay }"))
    }

    private fun source(relative: String): String = sequenceOf(
        File("app/src/main/java/com/second/risedie/challengeapp/" + relative),
        File("src/main/java/com/second/risedie/challengeapp/" + relative),
    ).first { it.isFile }.readText()
}
