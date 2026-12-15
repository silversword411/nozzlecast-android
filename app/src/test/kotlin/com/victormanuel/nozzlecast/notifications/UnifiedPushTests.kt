package com.victormanuel.nozzlecast.notifications

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.victormanuel.nozzlecast.NozzleCastApplication
import com.victormanuel.nozzlecast.core.storage.InMemoryCredentialStore
import com.victormanuel.nozzlecast.core.storage.UnifiedPushTokenStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

class TestNozzleCastApplication : NozzleCastApplication() {
    override fun onCreate() {
        WorkManagerTestInitHelper.initializeTestWorkManager(this)
        super.onCreate()
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = TestNozzleCastApplication::class)
class UnifiedPushTests {
    private lateinit var app: NozzleCastApplication
    private lateinit var notificationManager: NotificationManager

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        notificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        Shadows.shadowOf(notificationManager).setNotificationsEnabled(true)
        notificationManager.cancelAll()
        Shadows.shadowOf(app).clearBroadcastIntents()
    }

    @Test
    fun `UnifiedPushManager discovers distributors and broadcasts register and unregister intents`() = runBlocking {
        val distributorPkg = "io.heckel.ntfy"
        val component = ComponentName(distributorPkg, "$distributorPkg.UpReceiver")
        val shadowPm = Shadows.shadowOf(app.packageManager)
        shadowPm.addReceiverIfNotPresent(component)
        shadowPm.addIntentFilterForReceiver(
            component,
            IntentFilter("org.unifiedpush.android.distributor.REGISTER"),
        )

        val found = UnifiedPushManager.installedDistributors(app)
        assertTrue(found.any { it.packageName == distributorPkg })

        val tokenStore = UnifiedPushTokenStore(InMemoryCredentialStore())
        assertTrue(UnifiedPushManager.register(app, distributorPkg, tokenStore))
        val registration = tokenStore.status() as UnifiedPushTokenStore.Status.Present
        val token = registration.token
        // NEW_ENDPOINT never names the distributor, so the package has to be stored at registration.
        assertEquals(distributorPkg, registration.distributorPackage)
        var stateCleared = false
        assertTrue(UnifiedPushManager.unregister(app, tokenStore) { stateCleared = true })
        assertTrue(stateCleared)
        assertEquals(UnifiedPushTokenStore.Status.Missing, tokenStore.status())

        val broadcasts = Shadows.shadowOf(app).broadcastIntents
        assertEquals(2, broadcasts.size)

        val regIntent = broadcasts[0]
        assertEquals("org.unifiedpush.android.distributor.REGISTER", regIntent.action)
        assertEquals(distributorPkg, regIntent.`package`)
        assertEquals(app.packageName, regIntent.getStringExtra("application"))
        assertNotEquals(UnifiedPushManager.LEGACY_TOKEN, token)
        assertEquals(token, regIntent.getStringExtra("token"))
        assertNotNull(regIntent.getParcelableExtra("pi", android.app.PendingIntent::class.java))

        val unregIntent = broadcasts[1]
        assertEquals("org.unifiedpush.android.distributor.UNREGISTER", unregIntent.action)
        assertEquals(distributorPkg, unregIntent.`package`)
        assertEquals(token, unregIntent.getStringExtra("token"))
    }

    @Test
    fun `UnifiedPushManager refuses to register when the token cannot be stored`() = runBlocking {
        val creds = InMemoryCredentialStore().apply { simulatedWriteFailure = true }
        assertFalse(UnifiedPushManager.register(app, "io.heckel.ntfy", UnifiedPushTokenStore(creds)))
        assertTrue(Shadows.shadowOf(app).broadcastIntents.isEmpty())
    }

    private fun addDistributor(pkg: String) {
        val component = ComponentName(pkg, "$pkg.UpReceiver")
        val shadowPm = Shadows.shadowOf(app.packageManager)
        shadowPm.addReceiverIfNotPresent(component)
        shadowPm.addIntentFilterForReceiver(
            component,
            IntentFilter("org.unifiedpush.android.distributor.REGISTER"),
        )
    }

    @Test
    fun `unregister reports failure and changes nothing while the token cannot be invalidated`() = runBlocking {
        val creds = InMemoryCredentialStore()
        val tokenStore = UnifiedPushTokenStore(creds)
        assertTrue(UnifiedPushManager.register(app, "io.heckel.ntfy", tokenStore))
        val token = (tokenStore.status() as UnifiedPushTokenStore.Status.Present).token
        Shadows.shadowOf(app).clearBroadcastIntents()
        var cleared = 0

        creds.simulatedReadUnavailable = IllegalStateException("Keystore locked")
        assertFalse(UnifiedPushManager.unregister(app, tokenStore) { cleared++ })
        creds.simulatedReadUnavailable = null
        creds.simulatedWriteFailure = true
        assertFalse(UnifiedPushManager.unregister(app, tokenStore) { cleared++ })
        creds.simulatedWriteFailure = false

        assertEquals(0, cleared)
        assertTrue(Shadows.shadowOf(app).broadcastIntents.isEmpty())
        assertTrue(tokenStore.matches(token))

        // A retry once storage works completes the unregistration.
        assertTrue(UnifiedPushManager.unregister(app, tokenStore) { cleared++ })
        assertEquals(1, cleared)
        assertEquals(UnifiedPushTokenStore.Status.Missing, tokenStore.status())
        assertEquals(1, Shadows.shadowOf(app).broadcastIntents.size)
    }

    @Test
    fun `migrateLegacyRegistration drops the legacy endpoint without registering anywhere`() = runBlocking {
        val creds = InMemoryCredentialStore()
        val tokenStore = UnifiedPushTokenStore(creds)
        var cleared = 0

        // Not registered, or storage locked: nothing is sent or cleared.
        UnifiedPushManager.migrateLegacyRegistration(app, false, tokenStore) { cleared++ }
        creds.simulatedReadUnavailable = IllegalStateException("Keystore locked")
        UnifiedPushManager.migrateLegacyRegistration(app, true, tokenStore) { cleared++ }
        creds.simulatedReadUnavailable = null
        assertTrue(Shadows.shadowOf(app).broadcastIntents.isEmpty())
        assertEquals(0, cleared)

        // No distributor installed: the dead endpoint is still dropped so polling resumes.
        UnifiedPushManager.migrateLegacyRegistration(app, true, tokenStore) { cleared++ }
        assertEquals(1, cleared)
        assertTrue(Shadows.shadowOf(app).broadcastIntents.isEmpty())

        // Even a lone installed distributor is never handed a token the user did not ask for; it
        // only hears that the guessable legacy token is gone.
        val distributorPkg = "io.heckel.ntfy"
        addDistributor(distributorPkg)
        UnifiedPushManager.migrateLegacyRegistration(app, true, tokenStore) { cleared++ }
        assertEquals(2, cleared)
        assertEquals(UnifiedPushTokenStore.Status.Missing, tokenStore.status())
        val broadcasts = Shadows.shadowOf(app).broadcastIntents
        assertEquals(1, broadcasts.size)
        assertEquals("org.unifiedpush.android.distributor.UNREGISTER", broadcasts[0].action)
        assertEquals(distributorPkg, broadcasts[0].`package`)
        assertEquals(UnifiedPushManager.LEGACY_TOKEN, broadcasts[0].getStringExtra("token"))

        // A registration the user made themselves is left alone.
        assertTrue(UnifiedPushManager.register(app, distributorPkg, tokenStore))
        val token = (tokenStore.status() as UnifiedPushTokenStore.Status.Present).token
        UnifiedPushManager.migrateLegacyRegistration(app, true, tokenStore) { cleared++ }
        assertEquals(2, cleared)
        assertTrue(tokenStore.matches(token))
    }

    @Test
    fun `a late failure callback does not delete a newer registration`() = runBlocking {
        withTimeout(5_000) { app.appStore.initialize() }
        val oldToken = app.unifiedPushTokenStore.rotate("io.heckel.ntfy") ?: error("Expected token to persist")
        var newToken: String? = null

        // What the receiver does for REGISTRATION_FAILED, with a new registration starting while
        // its cleanup is still in flight.
        val handled = UnifiedPushManager.withRegistration(app.unifiedPushTokenStore, oldToken) {
            app.appStore.onUnifiedPushUnregistered()
            newToken = app.unifiedPushTokenStore.rotate("io.heckel.ntfy")
            app.unifiedPushTokenStore.clearIfMatches(it.token)
        }

        assertTrue(handled)
        assertTrue(app.unifiedPushTokenStore.matches(newToken))
        assertFalse(app.unifiedPushTokenStore.matches(oldToken))
        // A callback for the replaced registration is no longer handled at all.
        assertFalse(UnifiedPushManager.withRegistration(app.unifiedPushTokenStore, oldToken) { error("stale") })
    }

    @Test
    fun `NEW_ENDPOINT records the distributor stored at registration`() = runBlocking {
        withTimeout(5_000) { app.appStore.initialize() }
        val token = app.unifiedPushTokenStore.rotate("io.heckel.ntfy") ?: error("Expected token to persist")

        UnifiedPushReceiver().onReceive(
            app,
            Intent("org.unifiedpush.android.connector.NEW_ENDPOINT").apply {
                putExtra("token", token)
                putExtra("endpoint", "https://ntfy.example/dist")
            },
        )
        withTimeout(5_000) {
            while (app.appStore.state.value.unifiedPushEndpoint != "https://ntfy.example/dist") delay(20)
        }
        assertEquals("io.heckel.ntfy", app.appStore.state.value.unifiedPushDistributor)
        // Callbacks are serialized, so this returns only once the receiver has finished its work
        // and cannot spill into the next test.
        assertTrue(UnifiedPushManager.withRegistration(app.unifiedPushTokenStore, token) {})
    }

    @Test
    fun `UnifiedPushReceiver ignores broadcasts without the registration token`() = runBlocking {
        withTimeout(5_000) { app.appStore.initialize() }
        val token = app.unifiedPushTokenStore.rotate("io.heckel.ntfy") ?: error("Expected token to persist")
        val receiver = UnifiedPushReceiver()

        // A genuine endpoint first, so there is state for a forged broadcast to damage.
        receiver.onReceive(
            app,
            Intent("org.unifiedpush.android.connector.NEW_ENDPOINT").apply {
                putExtra("token", token)
                putExtra("endpoint", "https://ntfy.example/real")
            },
        )
        withTimeout(5_000) {
            while (app.appStore.state.value.unifiedPushEndpoint != "https://ntfy.example/real") delay(20)
        }

        val forgedAlert = """{"type":"alert","id":"forged-1","title":"Forged","body":"Not from the relay"}"""
        for (forgedToken in listOf(null, "", UnifiedPushManager.LEGACY_TOKEN, token + "x")) {
            fun forged(action: String) = Intent(action).apply {
                if (forgedToken != null) putExtra("token", forgedToken)
                putExtra("bytesMessage", forgedAlert.encodeToByteArray())
                putExtra("message", forgedAlert)
                putExtra("endpoint", "https://attacker.example/steal")
            }
            receiver.onReceive(app, forged("org.unifiedpush.android.connector.MESSAGE"))
            receiver.onReceive(app, forged("org.unifiedpush.android.connector.NEW_ENDPOINT"))
            receiver.onReceive(app, forged("org.unifiedpush.android.connector.UNREGISTERED"))
            receiver.onReceive(app, forged("org.unifiedpush.android.connector.REGISTRATION_FAILED"))
        }

        // Ignored broadcasts leave nothing to wait on, so send a genuine message after them and
        // give the forged ones the same chance to (wrongly) land before asserting.
        val realAlert = """{"type":"alert","id":"real-1","title":"Real","body":"From the relay"}"""
        receiver.onReceive(
            app,
            Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", token)
                putExtra("bytesMessage", realAlert.encodeToByteArray())
            },
        )
        withTimeout(5_000) {
            while (app.appStore.state.value.alertHistory.none { it.id == "real-1" }) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20)
            }
        }
        delay(500)

        assertTrue(app.appStore.state.value.alertHistory.none { it.id == "forged-1" })
        assertEquals("https://ntfy.example/real", app.appStore.state.value.unifiedPushEndpoint)
        assertTrue(app.unifiedPushTokenStore.matches(token))
        assertTrue(
            Shadows.shadowOf(notificationManager).allNotifications.none {
                it.extras.getString(Notification.EXTRA_TITLE) == "Forged"
            },
        )
    }

    @Test
    fun `AlertSyncWorker scheduleOrCancel enqueues and cancels unique periodic work`() {
        val workManager = WorkManager.getInstance(app)

        // NozzleCastApplication cancels this work once at startup (nothing is configured) from a
        // background coroutine, so retry until an enqueue survives that one-off cancel.
        fun activeWork() = workManager.getWorkInfosForUniqueWork("nozzlecast_alert_sync").get()
            .filter { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING }
        var active = emptyList<WorkInfo>()
        for (attempt in 1..50) {
            AlertSyncWorker.scheduleOrCancel(app, enabled = true)
            active = activeWork()
            if (active.isNotEmpty()) break
            Thread.sleep(20)
        }
        assertEquals(1, active.size)

        AlertSyncWorker.scheduleOrCancel(app, enabled = false)
        val cancelled = workManager.getWorkInfosForUniqueWork("nozzlecast_alert_sync").get()
        assertTrue(cancelled.isEmpty() || cancelled.all { it.state == WorkInfo.State.CANCELLED })
    }

    @Test
    fun `UnifiedPushReceiver processes alert print_update and print_end messages`() = runBlocking {
        val receiver = UnifiedPushReceiver()

        // Wait for NozzleCastApplication.onCreate initialization to complete cleanly first.
        withTimeout(5_000) {
            app.appStore.initialize()
        }
        val token = app.unifiedPushTokenStore.rotate("io.heckel.ntfy") ?: error("Expected token to persist")

        val alertPayload = """
            {"type":"alert","id":"up-1","title":"Nozzle Temperature Drop","body":"Check thermistor","printer":"Vic H2C","timeSensitive":true}
        """.trimIndent()
        receiver.onReceive(
            app,
            Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", token)
                putExtra("bytesMessage", alertPayload.encodeToByteArray())
            },
        )

        withTimeout(5_000) {
            while (Shadows.shadowOf(notificationManager).allNotifications.none {
                    it.extras.getString(Notification.EXTRA_TITLE) == "Nozzle Temperature Drop"
                }
            ) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20)
            }
        }
        assertTrue(app.appStore.state.value.alertHistory.any { it.id == "up-1" })

        val updatePayload = """
            {"type":"print_update","printerId":"vic-h2c","printerName":"Vic H2C","state":"PRINTING","jobName":"Benchy","progress":42,"currentLayer":21,"totalLayers":50,"remainingMinutes":18}
        """.trimIndent()
        receiver.onReceive(
            app,
            Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", token)
                putExtra("message", updatePayload)
            },
        )

        withTimeout(5_000) {
            while (!app.notificationHelper.hasActiveLivePrint("vic-h2c")) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20)
            }
        }

        val endPayload = """
            {"type":"print_end","printerId":"vic-h2c","printerName":"Vic H2C","state":"COMPLETED","jobName":"Benchy"}
        """.trimIndent()
        receiver.onReceive(
            app,
            Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", token)
                putExtra("message", endPayload)
            },
        )

        withTimeout(5_000) {
            while (app.notificationHelper.hasActiveLivePrint("vic-h2c") ||
                Shadows.shadowOf(notificationManager).allNotifications.none {
                    it.extras.getString(Notification.EXTRA_TITLE) == "Vic H2C · Completed"
                }
            ) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20)
            }
        }
        assertFalse(app.notificationHelper.hasActiveLivePrint("vic-h2c"))
    }

    @Test
    fun `UnifiedPushReceiver decrypts RFC 8291 binary bytesMessage alert using stored WebPushKeyStore keys`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<TestNozzleCastApplication>()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val notificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

        val keyPair = app.webPushKeyStore.getOrCreateKeyPair()
            ?: error("Expected WebPushKeyStore to create and persist keypair")
        val payload = """
            {"type":"alert","id":"up-e2e-alert-1","title":"Nozzle Clog Detected","body":"Extruder stalled on layer 18","printerName":"Vic H2C","timeSensitive":true}
        """.trimIndent().toByteArray(Charsets.UTF_8)
        val ciphertext = com.victormanuel.nozzlecast.core.network.WebPushCrypto.encryptAes128Gcm(
            plaintext = payload,
            recipientP256dhBase64Url = keyPair.p256dhBase64Url,
            recipientAuthBase64Url = keyPair.authBase64Url,
        )

        val token = app.unifiedPushTokenStore.rotate("io.heckel.ntfy") ?: error("Expected token to persist")
        val receiver = UnifiedPushReceiver()
        receiver.onReceive(
            app,
            Intent("org.unifiedpush.android.connector.MESSAGE").apply {
                putExtra("token", token)
                putExtra("bytesMessage", ciphertext)
            },
        )

        withTimeout(5_000) {
            while (
                app.appStore.state.value.alertHistory.none { it.id == "up-e2e-alert-1" } ||
                Shadows.shadowOf(notificationManager).allNotifications.none {
                    it.extras.getString(Notification.EXTRA_TITLE) == "Nozzle Clog Detected"
                }
            ) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                delay(20)
            }
        }
        assertEquals(
            "Extruder stalled on layer 18",
            app.appStore.state.value.alertHistory.first { it.id == "up-e2e-alert-1" }.body,
        )
    }
}
