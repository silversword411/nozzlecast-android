package com.victormanuel.nozzlecast.ui.settings

import android.Manifest
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.text.format.DateUtils
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import com.victormanuel.nozzlecast.BuildConfig
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.victormanuel.nozzlecast.NozzleCastApplication
import androidx.compose.ui.res.stringResource
import com.victormanuel.nozzlecast.R
import com.victormanuel.nozzlecast.core.model.PrinterCardLayout
import com.victormanuel.nozzlecast.core.model.PrinterState
import com.victormanuel.nozzlecast.core.network.BambuddyEventStream
import com.victormanuel.nozzlecast.core.store.AppState
import com.victormanuel.nozzlecast.core.store.AppStore
import com.victormanuel.nozzlecast.core.store.ConnectionStatus
import com.victormanuel.nozzlecast.notifications.UnifiedPushManager
import com.victormanuel.nozzlecast.ui.components.GlassCard
import com.victormanuel.nozzlecast.ui.components.SectionEyebrow
import com.victormanuel.nozzlecast.ui.components.icon
import com.victormanuel.nozzlecast.ui.components.labelRes
import com.victormanuel.nozzlecast.ui.theme.NCColor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: AppState,
    appStore: AppStore,
    openServerSheetInitially: Boolean = false,
    onServerSheetHandled: () -> Unit = {},
    cardLayout: PrinterCardLayout = PrinterCardLayout.DEFAULT,
    onCardLayoutChange: (PrinterCardLayout) -> Unit = {},
) {
    val context = LocalContext.current
    val app = context.applicationContext as NozzleCastApplication
    val scope = rememberCoroutineScope()
    val bambuddyConfig by appStore.bambuddyConfigStore.state.collectAsStateWithLifecycle()
    val relayConfig by appStore.relayConfigStore.state.collectAsStateWithLifecycle()

    var showServerSheet by remember(openServerSheetInitially) {
        mutableStateOf(openServerSheetInitially)
    }
    var showRelaySheet by remember { mutableStateOf(false) }
    var showUnifiedPushSheet by remember { mutableStateOf(false) }
    var notificationsGranted by remember { mutableStateOf(app.notificationHelper.canPostNotifications()) }
    var promotedAllowed by remember { mutableStateOf(app.notificationHelper.canPostPromotedNotifications()) }
    var isCheckingAlerts by remember { mutableStateOf(false) }
    var previewPrinterId by remember { mutableStateOf<String?>(null) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationsGranted = granted || app.notificationHelper.canPostNotifications()
        promotedAllowed = app.notificationHelper.canPostPromotedNotifications()
    }

    if (openServerSheetInitially) {
        onServerSheetHandled()
    }

    Scaffold(
        containerColor = NCColor.CanvasBackground,
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = NCColor.CanvasBackground,
                    titleContentColor = NCColor.TextPrimary,
                ),
                title = {
                    Text(
                        text = stringResource(R.string.settings_title),
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.Bold,
                    )
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "server-section") {
                SectionEyebrow(
                    text = stringResource(R.string.settings_section_printer_server),
                    modifier = Modifier.padding(start = 4.dp, bottom = 4.dp),
                )
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showServerSheet = true },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_bambuddy),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            val detail = when (val status = state.connectionStatus) {
                                ConnectionStatus.NotConfigured -> stringResource(R.string.settings_not_configured_demo)
                                ConnectionStatus.Connecting -> stringResource(R.string.settings_connecting)
                                is ConnectionStatus.Connected ->
                                    "${status.username} · ${bambuddyConfig.normalizedServerUrl.orEmpty()}"
                                is ConnectionStatus.Error -> status.message
                            }
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = detail,
                                fontSize = 13.sp,
                                color = if (state.connectionStatus is ConnectionStatus.Error) {
                                    NCColor.StatusError
                                } else {
                                    NCColor.TextSecondary
                                },
                            )
                            if (bambuddyConfig.maskedApiKey.isNotEmpty()) {
                                Spacer(modifier = Modifier.height(2.dp))
                                Text(
                                    text = stringResource(R.string.settings_key_masked, bambuddyConfig.maskedApiKey),
                                    fontSize = 12.sp,
                                    color = NCColor.TextTertiary,
                                )
                            }
                            if (state.connectionStatus is ConnectionStatus.Connected) {
                                val streamText = when (val live = state.liveStreamState) {
                                    BambuddyEventStream.State.Connected -> stringResource(R.string.settings_live_ws_connected)
                                    BambuddyEventStream.State.Connecting -> stringResource(R.string.settings_live_ws_connecting)
                                    is BambuddyEventStream.State.Retrying ->
                                        stringResource(R.string.settings_live_ws_retrying, live.attempt)
                                    BambuddyEventStream.State.Idle -> null
                                }
                                if (streamText != null) {
                                    Spacer(modifier = Modifier.height(2.dp))
                                    Text(
                                        text = streamText,
                                        fontSize = 12.sp,
                                        color = if (state.liveStreamState == BambuddyEventStream.State.Connected) {
                                            NCColor.StatusPrinting
                                        } else {
                                            NCColor.TextSecondary
                                        },
                                    )
                                }
                            }
                        }
                        Text(
                            text = stringResource(if (bambuddyConfig.isConfigured) R.string.action_edit else R.string.action_connect),
                            color = NCColor.AccentLight,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }

                    val connected = state.connectionStatus as? ConnectionStatus.Connected
                    if (connected != null && connected.permissions.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(10.dp))
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            connected.permissions.sorted().forEach { perm ->
                                Text(
                                    text = perm,
                                    fontSize = 11.sp,
                                    color = NCColor.TextSecondary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(NCColor.WellAlt)
                                        .padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            item(key = "relay-section") {
                SectionEyebrow(
                    text = stringResource(R.string.settings_section_relay_covers),
                    modifier = Modifier.padding(top = 6.dp, start = 4.dp, bottom = 4.dp),
                )
                GlassCard(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showRelaySheet = true },
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.settings_relay_name),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            val relaySummary = relayConfig.config?.let { cfg ->
                                val delivery = state.relayAlertsDelivery
                                if (delivery?.active == true) {
                                    stringResource(R.string.settings_relay_alerts_active, cfg.url)
                                } else {
                                    cfg.url
                                }
                            } ?: stringResource(R.string.settings_not_configured_optional)
                            Text(
                                text = relaySummary,
                                fontSize = 13.sp,
                                color = NCColor.TextSecondary,
                            )
                        }
                        Text(
                            text = stringResource(if (relayConfig.isConfigured) R.string.action_edit else R.string.settings_set_up),
                            color = NCColor.AccentLight,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }

            item(key = "monitor-section") {
                SectionEyebrow(
                    text = stringResource(R.string.nav_monitor),
                    modifier = Modifier.padding(top = 6.dp, start = 4.dp, bottom = 4.dp),
                )
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.monitor_card_layout),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = NCColor.TextPrimary,
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        PrinterCardLayout.entries.forEach { option ->
                            val selected = option == cardLayout
                            val rowShape = RoundedCornerShape(10.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(rowShape)
                                    .background(
                                        if (selected) {
                                            NCColor.Accent.copy(alpha = 0.14f)
                                        } else {
                                            NCColor.WellAlt
                                        },
                                    )
                                    .border(
                                        width = if (selected) 1.dp else 1.dp,
                                        color = if (selected) NCColor.Accent else NCColor.CardBorder,
                                        shape = rowShape,
                                    )
                                    .clickable { onCardLayoutChange(option) }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(
                                    imageVector = option.icon(),
                                    contentDescription = null,
                                    tint = if (selected) NCColor.AccentLight else NCColor.TextSecondary,
                                    modifier = Modifier.size(18.dp),
                                )
                                Text(
                                    text = stringResource(option.labelRes()),
                                    color = if (selected) NCColor.TextPrimary else NCColor.TextSecondary,
                                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                    fontSize = 14.sp,
                                    modifier = Modifier.weight(1f),
                                )
                                if (selected) {
                                    Icon(
                                        imageVector = Icons.Filled.Check,
                                        contentDescription = null,
                                        tint = NCColor.AccentLight,
                                        modifier = Modifier.size(18.dp),
                                    )
                                }
                            }
                        }
                    }
                }
                Text(
                    text = stringResource(R.string.settings_card_layout_footer),
                    fontSize = 12.sp,
                    color = NCColor.TextTertiary,
                    modifier = Modifier.padding(start = 4.dp, end = 4.dp, top = 6.dp),
                )
            }

            item(key = "alerts-section") {
                SectionEyebrow(
                    text = stringResource(R.string.settings_section_alerts),
                    modifier = Modifier.padding(top = 6.dp, start = 4.dp, bottom = 4.dp),
                )
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    val distributorName = state.unifiedPushDistributor
                        ?: stringResource(R.string.settings_delivery_distributor_fallback)
                    val deliverySource = when {
                        state.isShowingDemoData -> stringResource(R.string.settings_delivery_demo)
                        state.unifiedPushEndpoint != null && state.unifiedPushEncrypted ->
                            stringResource(R.string.settings_delivery_unifiedpush_encrypted, distributorName)

                        state.unifiedPushEndpoint != null ->
                            stringResource(R.string.settings_delivery_unifiedpush, distributorName)

                        state.relayAlertsDelivery?.active == true ->
                            stringResource(R.string.settings_delivery_relay_feed)

                        else -> stringResource(R.string.settings_delivery_bambuddy_log)
                    }
                    Text(
                        text = stringResource(R.string.settings_delivery_path),
                        fontSize = 12.sp,
                        color = NCColor.TextTertiary,
                    )
                    Text(
                        text = deliverySource,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = NCColor.TextPrimary,
                    )

                    state.alertFeedLastCheckedAt?.let { checkedAt ->
                        val rel = DateUtils.getRelativeTimeSpanString(
                            checkedAt.toEpochMilli(),
                            System.currentTimeMillis(),
                            DateUtils.MINUTE_IN_MILLIS,
                        )
                        Spacer(modifier = Modifier.height(2.dp))
                        Text(
                            text = stringResource(R.string.settings_last_checked, rel),
                            fontSize = 12.sp,
                            color = NCColor.TextTertiary,
                        )
                    }

                    state.alertFeedLastError?.let { feedErr ->
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = feedErr,
                            fontSize = 12.5.sp,
                            color = NCColor.StatusError,
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(if (notificationsGranted) R.string.settings_notifications_allowed else R.string.settings_notifications_blocked),
                                fontWeight = FontWeight.Medium,
                                fontSize = 13.5.sp,
                                color = if (notificationsGranted) NCColor.TextPrimary else NCColor.StatusWarning,
                            )
                            if (Build.VERSION.SDK_INT >= 36) {
                                Text(
                                    text = stringResource(
                                        if (promotedAllowed) {
                                            R.string.settings_live_updates_promoted
                                        } else {
                                            R.string.settings_live_updates_disabled
                                        },
                                    ),
                                    fontSize = 12.sp,
                                    color = NCColor.TextSecondary,
                                )
                            }
                        }
                        if (!notificationsGranted) {
                            OutlinedButton(
                                onClick = {
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                                    } else {
                                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                        }
                                        runCatching { context.startActivity(intent) }
                                    }
                                },
                            ) {
                                Text(stringResource(R.string.action_allow))
                            }
                        } else if (Build.VERSION.SDK_INT >= 36 && !promotedAllowed) {
                            OutlinedButton(
                                onClick = {
                                    val intent = Intent(Settings.ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS).apply {
                                        putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                    }
                                    runCatching { context.startActivity(intent) }.onFailure {
                                        val fallback = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                                            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                                        }
                                        runCatching { context.startActivity(fallback) }
                                    }
                                },
                            ) {
                                Text(stringResource(R.string.settings_enable_live))
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = { showUnifiedPushSheet = true },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(
                                text = stringResource(if (state.unifiedPushEndpoint != null) R.string.settings_unifiedpush else R.string.settings_set_up_push),
                                maxLines = 1,
                            )
                        }

                        if (!state.isShowingDemoData && bambuddyConfig.isConfigured) {
                            OutlinedButton(
                                onClick = {
                                    scope.launch {
                                        isCheckingAlerts = true
                                        appStore.checkAlertsNow(notify = true)
                                        isCheckingAlerts = false
                                    }
                                },
                                enabled = !isCheckingAlerts,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text(stringResource(if (isCheckingAlerts) R.string.settings_checking else R.string.settings_check_now), maxLines = 1)
                            }
                        }
                    }

                    val activePreviewId = previewPrinterId

                    Spacer(modifier = Modifier.height(8.dp))
                    if (activePreviewId != null && app.notificationHelper.hasActiveLivePrint(activePreviewId)) {
                        OutlinedButton(
                            onClick = {
                                app.notificationHelper.cancelLivePrint(activePreviewId)
                                previewPrinterId = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(stringResource(R.string.settings_dismiss_live_preview))
                        }
                    } else {
                        Button(
                            onClick = {
                                val targetPrinter = state.printers.firstOrNull {
                                    it.state == PrinterState.PRINTING || it.state == PrinterState.PAUSED
                                } ?: state.printers.firstOrNull()
                                val liveData = targetPrinter?.let { appStore.livePrintDataForPrinter(it.id) }
                                if (liveData != null && app.notificationHelper.postOrUpdateLivePrint(liveData)) {
                                    previewPrinterId = liveData.printerId
                                }
                                notificationsGranted = app.notificationHelper.canPostNotifications()
                                promotedAllowed = app.notificationHelper.canPostPromotedNotifications()
                            },
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = NCColor.Accent,
                                contentColor = NCColor.OnAccent,
                            ),
                        ) {
                            Text(stringResource(R.string.settings_preview_live), fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }

            item(key = "about-section") {
                SectionEyebrow(
                    text = stringResource(R.string.settings_section_about),
                    modifier = Modifier.padding(top = 6.dp, start = 4.dp, bottom = 4.dp),
                )
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    Text(
                        text = stringResource(R.string.settings_version_line, BuildConfig.VERSION_NAME),
                        fontWeight = FontWeight.SemiBold,
                        color = NCColor.TextPrimary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = stringResource(R.string.settings_about_body),
                        fontSize = 12.5.sp,
                        color = NCColor.TextSecondary,
                    )
                }
            }
        }
    }

    if (showServerSheet) {
        BambuddyConnectionSheet(
            initialUrl = bambuddyConfig.serverUrlString,
            initialApiKey = bambuddyConfig.apiKey,
            isConfigured = bambuddyConfig.isConfigured,
            appStore = appStore,
            onDismiss = { showServerSheet = false },
        )
    }

    if (showRelaySheet) {
        RelayConnectionSheet(
            initialUrl = relayConfig.config?.url.orEmpty(),
            initialSecret = relayConfig.config?.authSecret.orEmpty(),
            isConfigured = relayConfig.isConfigured,
            appStore = appStore,
            onDismiss = { showRelaySheet = false },
        )
    }

    if (showUnifiedPushSheet) {
        UnifiedPushSheet(
            endpoint = state.unifiedPushEndpoint,
            distributor = state.unifiedPushDistributor,
            isEncrypted = state.unifiedPushEncrypted,
            onRegister = { pkg ->
                scope.launch {
                    // Stays open if the token could not be saved, since nothing was registered.
                    if (UnifiedPushManager.register(context, pkg, app.unifiedPushTokenStore)) {
                        showUnifiedPushSheet = false
                    }
                }
            },
            onUnregister = {
                scope.launch {
                    // Stays open if the token could not be invalidated, since push is still on.
                    val unregistered = UnifiedPushManager.unregister(context, app.unifiedPushTokenStore) {
                        appStore.onUnifiedPushUnregistered()
                    }
                    if (unregistered) showUnifiedPushSheet = false
                }
            },
            onDismiss = { showUnifiedPushSheet = false },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnifiedPushSheet(
    endpoint: String?,
    distributor: String?,
    isEncrypted: Boolean,
    onRegister: (String) -> Unit,
    onUnregister: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val distributors = remember { UnifiedPushManager.installedDistributors(context) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NCColor.SheetBackground,
        contentColor = NCColor.TextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_unifiedpush),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
            )

            if (endpoint != null) {
                GlassCard(modifier = Modifier.fillMaxWidth()) {
                    val distributorLabel = distributor ?: stringResource(R.string.settings_delivery_distributor_fallback)
                    Text(
                        text = stringResource(
                            if (isEncrypted) R.string.settings_up_registered_encrypted else R.string.settings_up_registered,
                            distributorLabel,
                        ),
                        fontWeight = FontWeight.SemiBold,
                        color = NCColor.TextPrimary,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = endpoint,
                        fontSize = 12.sp,
                        color = NCColor.TextSecondary,
                    )
                }
                TextButton(
                    onClick = onUnregister,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.settings_up_unregister), color = NCColor.Destructive)
                }
            } else if (distributors.isEmpty()) {
                Text(
                    text = stringResource(R.string.settings_up_no_distributor),
                    fontSize = 13.sp,
                    color = NCColor.TextSecondary,
                )
            } else {
                Text(
                    text = stringResource(R.string.settings_up_choose_distributor),
                    fontSize = 13.sp,
                    color = NCColor.TextSecondary,
                )
                distributors.forEach { info ->
                    GlassCard(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { onRegister(info.packageName) },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = info.label,
                                    fontWeight = FontWeight.SemiBold,
                                    color = NCColor.TextPrimary,
                                )
                                Text(
                                    text = info.packageName,
                                    fontSize = 12.sp,
                                    color = NCColor.TextSecondary,
                                )
                            }
                            Text(
                                text = stringResource(R.string.action_select),
                                color = NCColor.AccentLight,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun BambuddyConnectionSheet(
    initialUrl: String,
    initialApiKey: String,
    isConfigured: Boolean,
    appStore: AppStore,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    var serverUrl by remember { mutableStateOf(initialUrl) }
    var apiKey by remember { mutableStateOf(initialApiKey) }
    var isTesting by remember { mutableStateOf(false) }
    var successUser by remember { mutableStateOf<String?>(null) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NCColor.SheetBackground,
        contentColor = NCColor.TextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_connect_bambuddy_title),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )

            OutlinedTextField(
                value = serverUrl,
                onValueChange = { serverUrl = it },
                label = { Text(stringResource(R.string.settings_server_url_label)) },
                placeholder = { Text(stringResource(R.string.settings_server_url_placeholder)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = apiKey,
                onValueChange = { apiKey = it },
                label = { Text(stringResource(R.string.settings_api_key_label)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )

            Text(
                text = stringResource(R.string.settings_api_key_hint),
                fontSize = 12.sp,
                color = NCColor.TextSecondary,
            )

            successUser?.let { user ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = NCColor.StatusPrinting,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(stringResource(R.string.settings_connected_as, user), color = NCColor.StatusPrinting, fontSize = 13.5.sp)
                }
            }

            errorMsg?.let { msg ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        imageVector = Icons.Filled.Error,
                        contentDescription = null,
                        tint = NCColor.StatusError,
                        modifier = Modifier.size(18.dp),
                    )
                    Text(msg, color = NCColor.StatusError, fontSize = 13.5.sp)
                }
            }

            val connectionFailedMsg = stringResource(R.string.settings_connection_failed)
            Button(
                onClick = {
                    scope.launch {
                        isTesting = true
                        successUser = null
                        errorMsg = null
                        val result = appStore.testAndSaveBambuddy(serverUrl, apiKey)
                        isTesting = false
                        result
                            .onSuccess { user ->
                                successUser = user
                                delay(500)
                                onDismiss()
                            }
                            .onFailure { err ->
                                errorMsg = err.message ?: connectionFailedMsg
                            }
                    }
                },
                enabled = serverUrl.isNotBlank() && apiKey.isNotBlank() && !isTesting,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = NCColor.Accent,
                    contentColor = NCColor.OnAccent,
                ),
            ) {
                if (isTesting) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = NCColor.OnAccent,
                    )
                } else {
                    Text(stringResource(R.string.settings_save_and_test), fontWeight = FontWeight.SemiBold)
                }
            }

            if (isConfigured) {
                OutlinedButton(
                    onClick = {
                        scope.launch {
                            appStore.disconnectBambuddy()
                            onDismiss()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = NCColor.Destructive),
                ) {
                    Text(stringResource(R.string.action_disconnect))
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RelayConnectionSheet(
    initialUrl: String,
    initialSecret: String,
    isConfigured: Boolean,
    appStore: AppStore,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()

    var url by remember { mutableStateOf(initialUrl) }
    var secret by remember { mutableStateOf(initialSecret) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var isSaving by remember { mutableStateOf(false) }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = NCColor.SheetBackground,
        contentColor = NCColor.TextPrimary,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.settings_relay_name),
                fontSize = 18.sp,
                fontWeight = FontWeight.Bold,
            )

            OutlinedTextField(
                value = url,
                onValueChange = { url = it },
                label = { Text(stringResource(R.string.settings_relay_url_label)) },
                placeholder = { Text(stringResource(R.string.settings_relay_url_placeholder)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )

            OutlinedTextField(
                value = secret,
                onValueChange = { secret = it },
                label = { Text(stringResource(R.string.settings_registration_secret_label)) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                modifier = Modifier.fillMaxWidth(),
            )

            Text(
                text = stringResource(R.string.settings_relay_hint),
                fontSize = 12.sp,
                color = NCColor.TextSecondary,
            )

            errorMsg?.let { msg ->
                Text(text = msg, color = NCColor.StatusError, fontSize = 13.sp)
            }

            val failedSaveRelayMsg = stringResource(R.string.settings_failed_save_relay)
            Button(
                onClick = {
                    scope.launch {
                        isSaving = true
                        errorMsg = null
                        val result = appStore.saveRelay(url, secret)
                        isSaving = false
                        result
                            .onSuccess { onDismiss() }
                            .onFailure { err -> errorMsg = err.message ?: failedSaveRelayMsg }
                    }
                },
                enabled = url.isNotBlank() && secret.isNotBlank() && !isSaving,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = NCColor.Accent,
                    contentColor = NCColor.OnAccent,
                ),
            ) {
                Text(stringResource(R.string.action_save), fontWeight = FontWeight.SemiBold)
            }

            if (isConfigured) {
                TextButton(
                    onClick = {
                        scope.launch {
                            appStore.disconnectRelay()
                            onDismiss()
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.action_disconnect), color = NCColor.Destructive)
                }
            }
        }
    }
}
