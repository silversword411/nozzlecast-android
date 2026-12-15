package com.victormanuel.nozzlecast.notifications

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import com.victormanuel.nozzlecast.core.storage.UnifiedPushTokenStore
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

object UnifiedPushManager {
    private const val ACTION_REGISTER = "org.unifiedpush.android.distributor.REGISTER"
    private const val ACTION_UNREGISTER = "org.unifiedpush.android.distributor.UNREGISTER"

    private const val EXTRA_APPLICATION = "application"
    private const val EXTRA_TOKEN = "token"
    private const val EXTRA_MESSAGE = "message"
    private const val EXTRA_PENDING_INTENT = "pi"

    data class DistributorInfo(
        val packageName: String,
        val label: String,
    )

    fun installedDistributors(context: Context): List<DistributorInfo> {
        val pm = context.packageManager
        val intent = Intent(ACTION_REGISTER)
        val receivers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryBroadcastReceivers(intent, PackageManager.ResolveInfoFlags.of(0L))
        } else {
            @Suppress("DEPRECATION")
            pm.queryBroadcastReceivers(intent, 0)
        }
        return receivers
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                val label = info.loadLabel(pm).toString().ifBlank { pkg }
                DistributorInfo(packageName = pkg, label = label)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
    }

    /**
     * Registers with [distributorPackage] under a freshly generated connection token, which
     * [UnifiedPushReceiver] then requires on every broadcast. The package is stored with the token,
     * because the distributor never reports it back. Returns false without registering when the
     * registration cannot be persisted to encrypted storage.
     */
    suspend fun register(
        context: Context,
        distributorPackage: String,
        tokenStore: UnifiedPushTokenStore,
    ): Boolean {
        val token = tokenStore.rotate(distributorPackage) ?: return false
        val appContext = context.applicationContext
        val verificationPi = PendingIntent.getBroadcast(
            appContext,
            0,
            Intent(appContext, UnifiedPushReceiver::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        val intent = Intent(ACTION_REGISTER).apply {
            `package` = distributorPackage
            putExtra(EXTRA_APPLICATION, appContext.packageName)
            putExtra(EXTRA_TOKEN, token)
            putExtra(EXTRA_MESSAGE, DEFAULT_MESSAGE)
            putExtra(EXTRA_PENDING_INTENT, verificationPi)
        }
        appContext.sendBroadcast(intent)
        return true
    }

    /**
     * Forgets the current registration, unregisters it at the distributor it was made with, then
     * runs [clearState] to drop the endpoint from app state.
     *
     * Returns false and changes nothing when the token cannot be invalidated (storage unavailable
     * or the delete failed): reporting success then would leave a token the receiver still accepts
     * behind a Settings screen that says push is off.
     */
    suspend fun unregister(
        context: Context,
        tokenStore: UnifiedPushTokenStore,
        clearState: suspend () -> Unit,
    ): Boolean = lifecycle.withLock {
        when (val status = tokenStore.status()) {
            UnifiedPushTokenStore.Status.Unavailable -> return@withLock false
            UnifiedPushTokenStore.Status.Missing -> Unit
            is UnifiedPushTokenStore.Status.Present -> {
                // Stop accepting the token before it leaves the process again.
                if (!tokenStore.clear()) return@withLock false
                sendUnregister(context, status.distributorPackage, status.token)
            }
        }
        clearState()
        true
    }

    /**
     * Runs [block] for a registration callback (`NEW_ENDPOINT`, `UNREGISTERED`,
     * `REGISTRATION_FAILED`) only when [token] belongs to the stored registration. Callbacks are
     * serialized with each other and with [unregister] and [migrateLegacyRegistration], so one that
     * is still cleaning up cannot interleave with the callbacks of a newer registration.
     */
    suspend fun withRegistration(
        tokenStore: UnifiedPushTokenStore,
        token: String?,
        block: suspend (UnifiedPushTokenStore.Status.Present) -> Unit,
    ): Boolean = lifecycle.withLock {
        val registration = tokenStore.registrationFor(token) ?: return@withLock false
        block(registration)
        true
    }

    /**
     * Registrations made before connection tokens were verified all used the constant
     * [LEGACY_TOKEN], which any app could guess, so the receiver no longer accepts their
     * broadcasts. An endpoint in app state with no stored token ([hasLegacyEndpoint]) is such a
     * registration.
     *
     * The legacy endpoint is dropped through [clearState], so Settings stops showing it and the
     * polling fallback resumes until the user picks a distributor again. Nothing is registered
     * here: legacy state cannot say which distributor the user chose (its recorded package came
     * from an unauthenticated broadcast), and handing a fresh token to a guessed one would
     * authorize an app the user never selected. Does nothing while storage is unavailable.
     */
    suspend fun migrateLegacyRegistration(
        context: Context,
        hasLegacyEndpoint: Boolean,
        tokenStore: UnifiedPushTokenStore,
        clearState: suspend () -> Unit,
    ) = lifecycle.withLock {
        if (!hasLegacyEndpoint) return@withLock
        if (tokenStore.status() != UnifiedPushTokenStore.Status.Missing) return@withLock
        clearState()
        // The legacy token is a public constant, so sending it to every distributor leaks nothing.
        installedDistributors(context).forEach { sendUnregister(context, it.packageName, LEGACY_TOKEN) }
    }

    /** Always scoped to [distributorPackage]: an implicit broadcast would show the token to any app. */
    private fun sendUnregister(context: Context, distributorPackage: String, token: String) {
        val intent = Intent(ACTION_UNREGISTER).apply {
            `package` = distributorPackage
            putExtra(EXTRA_TOKEN, token)
        }
        context.applicationContext.sendBroadcast(intent)
    }

    private val lifecycle = Mutex()

    const val LEGACY_TOKEN = "default"
    private const val DEFAULT_MESSAGE = "default"
}
