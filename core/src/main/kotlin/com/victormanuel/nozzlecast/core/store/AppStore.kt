package com.victormanuel.nozzlecast.core.store

import com.victormanuel.nozzlecast.core.model.AlertFeedState
import com.victormanuel.nozzlecast.core.model.AlertHistoryEntry
import com.victormanuel.nozzlecast.core.model.ArchiveCoverCandidate
import com.victormanuel.nozzlecast.core.model.ArchiveCoverMatcher
import com.victormanuel.nozzlecast.core.model.BambuddyMapper
import com.victormanuel.nozzlecast.core.model.LivePrintNotificationData
import com.victormanuel.nozzlecast.core.model.MaintenanceTask
import com.victormanuel.nozzlecast.core.model.MockData
import com.victormanuel.nozzlecast.core.model.PrintRecord
import com.victormanuel.nozzlecast.core.model.PrintVerdict
import com.victormanuel.nozzlecast.core.model.Printer
import com.victormanuel.nozzlecast.core.model.PrinterExtras
import com.victormanuel.nozzlecast.core.model.PrinterState
import com.victormanuel.nozzlecast.core.model.QueuedPrint
import com.victormanuel.nozzlecast.core.model.ShoppingListItem
import com.victormanuel.nozzlecast.core.model.SmartPlugPair
import com.victormanuel.nozzlecast.core.model.Spool
import com.victormanuel.nozzlecast.core.model.SpoolLocation
import com.victormanuel.nozzlecast.core.model.SpoolUsageRecord
import com.victormanuel.nozzlecast.core.network.BambuddyApiClient
import com.victormanuel.nozzlecast.core.network.BambuddyApiException
import com.victormanuel.nozzlecast.core.network.BambuddyAssignmentDto
import com.victormanuel.nozzlecast.core.network.BambuddyEventStream
import com.victormanuel.nozzlecast.core.network.BambuddyObicoStatusDto
import com.victormanuel.nozzlecast.core.network.BambuddyPrinterDto
import com.victormanuel.nozzlecast.core.network.BambuddySpoolUpdateBody
import com.victormanuel.nozzlecast.core.network.BambuddyStatusDto
import com.victormanuel.nozzlecast.core.network.BambuddyWsEvent
import com.victormanuel.nozzlecast.core.network.InventoryBackend
import com.victormanuel.nozzlecast.core.network.QueueStartFilamentHoldException
import com.victormanuel.nozzlecast.core.network.RelayAlertClient
import com.victormanuel.nozzlecast.core.network.RelayCoverClient
import com.victormanuel.nozzlecast.core.network.ShoppingListItemCreateBody
import com.victormanuel.nozzlecast.core.network.SpoolCreateExtras
import com.victormanuel.nozzlecast.core.network.TagLinkOrigin
import com.victormanuel.nozzlecast.core.network.WebPushCrypto
import com.victormanuel.nozzlecast.core.storage.AlertPersistence
import com.victormanuel.nozzlecast.core.storage.BambuddyConfigStore
import com.victormanuel.nozzlecast.core.storage.InMemoryAlertPersistence
import com.victormanuel.nozzlecast.core.storage.InMemoryCredentialStore
import com.victormanuel.nozzlecast.core.storage.RelayConfig
import com.victormanuel.nozzlecast.core.storage.RelayConfigStore
import com.victormanuel.nozzlecast.core.storage.WebPushKeyStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.Instant
import java.util.UUID
import kotlin.math.roundToInt

sealed interface ConnectionStatus {
    data object NotConfigured : ConnectionStatus
    data object Connecting : ConnectionStatus
    data class Connected(
        val username: String,
        val permissions: Set<String> = emptySet(),
    ) : ConnectionStatus

    data class Error(val message: String) : ConnectionStatus
}

data class FilamentHoldPrompt(
    val itemId: Int,
    val name: String,
    val destination: String,
    val hold: QueueStartFilamentHoldException,
)

data class AppState(
    val connectionStatus: ConnectionStatus = ConnectionStatus.NotConfigured,
    val printers: List<Printer> = emptyList(),
    val spools: List<Spool> = emptyList(),
    val archivedSpools: List<Spool> = emptyList(),
    val queue: List<QueuedPrint> = emptyList(),
    val printHistory: List<PrintRecord> = emptyList(),
    val printHistoryTotal: Int = 0,
    val serverRatesEachPrint: Boolean = false,
    val hasLoadedPrints: Boolean = false,
    val isLoadingPrints: Boolean = false,
    val printsLoadError: String? = null,
    val shoppingList: List<ShoppingListItem> = emptyList(),
    val filamentHold: FilamentHoldPrompt? = null,
    val isShowingDemoData: Boolean = false,
    val isRefreshing: Boolean = false,
    val lastRefreshedAt: Instant? = null,
    val inventoryBackend: InventoryBackend = InventoryBackend.BUILT_IN,
    val relayConfigured: Boolean = false,
    val relayAlertsDelivery: RelayAlertClient.Delivery? = null,
    val coverImages: Map<String, ByteArray> = emptyMap(),
    val archiveCovers: Map<Int, ByteArray> = emptyMap(),
    val queueThumbnails: Map<String, ByteArray> = emptyMap(),
    val alertHistory: List<AlertHistoryEntry> = emptyList(),
    val mutedAlerts: List<RelayAlertClient.MutedAlert> = emptyList(),
    val unreadAlertCount: Int = 0,
    val alertFeedLastError: String? = null,
    val alertFeedLastCheckedAt: Instant? = null,
    val unifiedPushEndpoint: String? = null,
    val unifiedPushDistributor: String? = null,
    val unifiedPushEncrypted: Boolean = false,
    val liveStreamState: BambuddyEventStream.State = BambuddyEventStream.State.Idle,
    val actionError: String? = null,
)

class AppStore(
    val bambuddyConfigStore: BambuddyConfigStore,
    val relayConfigStore: RelayConfigStore,
    private val bambuddyClientFactory: (baseUrl: String, apiKey: String, backend: InventoryBackend) -> BambuddyApiClient =
        { baseUrl, apiKey, backend ->
            BambuddyApiClient(baseUrl = baseUrl, apiKey = apiKey, inventory = backend)
        },
    private val relayCoverClient: RelayCoverClient = RelayCoverClient(),
    private val relayAlertClient: RelayAlertClient = RelayAlertClient(),
    private val alertSyncEngine: AlertSyncEngine = AlertSyncEngine(
        persistence = InMemoryAlertPersistence(),
        relayAlertClient = relayAlertClient,
        relayCoverClient = relayCoverClient,
    ),
    private val webPushKeyStore: WebPushKeyStore = WebPushKeyStore(InMemoryCredentialStore()),
    private val eventStreamFactory: (
        baseUrl: String,
        fetchToken: suspend () -> String?,
        onEvent: suspend (BambuddyWsEvent) -> Unit,
    ) -> BambuddyEventStream = { baseUrl, fetchToken, onEvent ->
        BambuddyEventStream(
            baseUrl = baseUrl,
            fetchToken = fetchToken,
            onEvent = onEvent,
        )
    },
) {
    var onNewAlerts: ((List<AlertHistoryEntry>) -> Unit)? = null
    var onPushEvent: ((AlertSyncEngine.PushHandleResult) -> Unit)? = null

    private val _state = MutableStateFlow(AppState())
    val state: StateFlow<AppState> = _state.asStateFlow()

    private val refreshMutex = Mutex()
    private val cacheMutex = Mutex()
    private val printsMutex = Mutex()
    private val alertCheckMutex = Mutex()
    private val streamTokenMutex = Mutex()
    private val liveStateLock = Any()

    private var cachedStreamToken: String? = null
    private var cachedStreamTokenAtMs: Long = 0L
    private val streamTokenMaxAgeMs = 50L * 60L * 1000L

    private var serverCacheKey: String? = null
    private var colorCatalog: Map<String, String> = emptyMap()
    private var locationNames: Map<Int, String> = emptyMap()
    private var lowStockThreshold: Double = 20.0
    private var coverJobKeys: Map<String, String> = emptyMap()
    private val missingArchiveCovers = mutableSetOf<Int>()

    /**
     * Bambuddy ids of printers whose `/cover` answered 404 (PrintBuddy has none for non-Bambu
     * printers). Remembered per server connection so the 404 isn't re-requested on every refresh;
     * other errors are not remembered.
     */
    private val printersWithoutCover: MutableSet<Int> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    private val missingQueueThumbs = mutableSetOf<String>()

    private var cachedPrinterDtos: Map<Int, BambuddyPrinterDto> = emptyMap()
    private var cachedPrinterExtras: Map<Int, PrinterExtras> = emptyMap()
    private var cachedObico: BambuddyObicoStatusDto? = null
    private var cachedAssignmentsByPrinterSlot: Map<String, BambuddyAssignmentDto> = emptyMap()

    private var liveStream: BambuddyEventStream? = null
    private var liveStreamStateJob: Job? = null
    private var liveStreamServerKey: String? = null
    private var liveStreamScope: CoroutineScope? = null
    private var isInForeground: Boolean = false
    private var wasBackgrounded: Boolean = false
    private var debouncedRefreshJob: Job? = null
    private var debouncedPrintsJob: Job? = null
    private val coverUpdateJobs = mutableMapOf<String, Job>()

    suspend fun initialize() {
        val bambuddy = bambuddyConfigStore.load()
        val relay = relayConfigStore.load()
        val persistedAlerts = alertSyncEngine.currentState()
        _state.update {
            it.copy(
                relayConfigured = relay.isConfigured,
                alertHistory = persistedAlerts.history,
                mutedAlerts = persistedAlerts.mutedAlerts,
                unreadAlertCount = persistedAlerts.history.count { entry -> !entry.isRead },
                unifiedPushEndpoint = persistedAlerts.unifiedPushEndpoint,
                unifiedPushDistributor = persistedAlerts.unifiedPushDistributor,
                unifiedPushEncrypted = persistedAlerts.unifiedPushEncrypted,
            )
        }

        if (persistedAlerts.unifiedPushEndpoint != null && !persistedAlerts.unifiedPushEncrypted) {
            upgradeUnifiedPushEncryptionIfNeeded()
        }

        if (bambuddy.isConfigured) {
            _state.update { it.copy(connectionStatus = ConnectionStatus.Connecting) }
            refresh()
            if (isInForeground) {
                liveStreamScope?.let { startLiveEventStream(it) }
            }
        } else if (!bambuddy.storageWasUnavailable) {
            loadMockData()
        }
    }

    suspend fun onForeground(streamScope: CoroutineScope? = null) {
        val wasBambuddyUnavailable = bambuddyConfigStore.state.value.storageWasUnavailable
        val wasRelayUnavailable = relayConfigStore.state.value.storageWasUnavailable
        val bambuddy = bambuddyConfigStore.reloadIfStorageWasUnavailable()
        val relay = relayConfigStore.reloadIfStorageWasUnavailable()

        _state.update { it.copy(relayConfigured = relay.isConfigured) }

        val shouldCatchUpRefresh = wasBackgrounded && bambuddy.isConfigured && !wasBambuddyUnavailable
        synchronized(liveStateLock) {
            if (streamScope != null) {
                liveStreamScope = streamScope
            }
            isInForeground = true
            wasBackgrounded = false
        }

        if (wasBambuddyUnavailable && bambuddy.isConfigured) {
            refresh()
        } else if (shouldCatchUpRefresh) {
            refresh()
        } else if (wasRelayUnavailable && relay.isConfigured && bambuddy.isConfigured) {
            refreshRelayStatus(relay.config)
        }

        if (bambuddy.isConfigured) {
            val activeScope = synchronized(liveStateLock) { liveStreamScope }
            activeScope?.let { startLiveEventStream(it) }
        }
        if (_state.value.unifiedPushEndpoint != null && !_state.value.unifiedPushEncrypted) {
            upgradeUnifiedPushEncryptionIfNeeded()
        }
    }

    fun onBackground() {
        synchronized(liveStateLock) {
            isInForeground = false
            wasBackgrounded = true
        }
        stopLiveEventStream()
    }

    fun loadMockData() {
        val mockHistory = PrintRecord.markingVerdictEligibility(MockData.makePrintHistory())
        val mockQueue = MockData.makeQueue()
        val nowMs = System.currentTimeMillis()
        val demoAlerts = listOf(
            AlertHistoryEntry(
                id = "demo-alert-1",
                title = "AMS filament runout warning",
                body = "Loft P3C Slot B2 has less than 80 g remaining on PETG-CF Slate.",
                receivedAtEpochMs = nowMs - 14 * 60_000L,
                isRead = false,
                printerName = "Loft P3C",
                timeSensitive = true,
            ),
            AlertHistoryEntry(
                id = "demo-alert-2",
                title = "Print finished",
                body = "Toolhead Bracket v4 finished cleanly on Studio H2C in 1h 42m.",
                receivedAtEpochMs = nowMs - 47 * 60_000L,
                isRead = false,
                printerName = "Studio H2C",
            ),
            AlertHistoryEntry(
                id = "demo-alert-3",
                title = "Print started",
                body = "Gridfinity 4x4 Base started on Lab H3C.",
                receivedAtEpochMs = nowMs - 3 * 3_600_000L,
                isRead = true,
                printerName = "Lab H3C",
            ),
        )
        _state.update {
            it.copy(
                connectionStatus = ConnectionStatus.NotConfigured,
                printers = MockData.makePrinters(),
                spools = MockData.makeSpools(),
                archivedSpools = emptyList(),
                queue = mockQueue,
                printHistory = mockHistory,
                printHistoryTotal = mockHistory.size,
                serverRatesEachPrint = false,
                hasLoadedPrints = true,
                isLoadingPrints = false,
                printsLoadError = null,
                shoppingList = emptyList(),
                filamentHold = null,
                isShowingDemoData = true,
                isRefreshing = false,
                coverImages = emptyMap(),
                archiveCovers = emptyMap(),
                queueThumbnails = emptyMap(),
                alertHistory = demoAlerts,
                mutedAlerts = emptyList(),
                unreadAlertCount = demoAlerts.count { entry -> !entry.isRead },
                alertFeedLastError = null,
                alertFeedLastCheckedAt = null,
                actionError = null,
            )
        }
        coverJobKeys = emptyMap()
        missingArchiveCovers.clear()
        missingQueueThumbs.clear()
    }

    fun clearActionError() {
        _state.update { it.copy(actionError = null) }
    }

    fun dismissFilamentHold() {
        _state.update { it.copy(filamentHold = null) }
    }

    suspend fun testAndSaveBambuddy(serverUrl: String, apiKey: String): Result<String> {
        val normalized = BambuddyConfigStore.normalizedServerUrl(serverUrl)
            ?: return Result.failure(IllegalArgumentException("Enter a valid http:// or https:// server URL."))
        val trimmedKey = apiKey.trim()
        if (trimmedKey.isEmpty()) {
            return Result.failure(IllegalArgumentException("Enter an API key."))
        }

        return try {
            val probe = bambuddyClientFactory(normalized, trimmedKey, InventoryBackend.BUILT_IN)
            val me = probe.me()
            if (!bambuddyConfigStore.save(serverUrl.trim(), trimmedKey)) {
                return Result.failure(IllegalStateException("Couldn't save server credentials to encrypted storage."))
            }
            clearStreamTokenCache()
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.Connected(
                        username = me.username,
                        permissions = me.permissions.toSet(),
                    ),
                    isShowingDemoData = false,
                )
            }
            refresh()
            val activeScope = synchronized(liveStateLock) { if (isInForeground) liveStreamScope else null }
            activeScope?.let { startLiveEventStream(it) }
            Result.success(me.username)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun disconnectBambuddy() {
        stopLiveEventStream()
        bambuddyConfigStore.clear()
        clearStreamTokenCache()
        resetServerCaches()
        loadMockData()
    }

    suspend fun saveRelay(urlString: String, authSecret: String): Result<RelayConfig> {
        return try {
            val previousUrl = relayConfigStore.state.value.config?.url
            val saved = relayConfigStore.save(urlString, authSecret)
            if (saved.url != previousUrl) {
                // A different relay may be an older one that cannot encrypt.
                alertSyncEngine.setUnifiedPushEncryptionConfirmed(false)
            }
            _state.update { it.copy(relayConfigured = true) }
            refreshRelayStatus(saved)
            if (_state.value.unifiedPushEndpoint != null && !_state.value.unifiedPushEncrypted) {
                upgradeUnifiedPushEncryptionIfNeeded()
            }
            if (bambuddyConfigStore.state.value.isConfigured) {
                refresh()
            }
            Result.success(saved)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Result.failure(e)
        }
    }

    suspend fun disconnectRelay() {
        relayConfigStore.clear()
        _state.update {
            it.copy(
                relayConfigured = false,
                relayAlertsDelivery = null,
            )
        }
    }

    private fun currentClient(backend: InventoryBackend = _state.value.inventoryBackend): BambuddyApiClient? {
        val cfg = bambuddyConfigStore.state.value
        val baseUrl = cfg.normalizedServerUrl ?: return null
        val apiKey = cfg.apiKey.trim().takeIf { it.isNotEmpty() } ?: return null
        return bambuddyClientFactory(baseUrl, apiKey, backend)
    }

    suspend fun refresh(): Unit = refreshMutex.withLock {
        val cfg = bambuddyConfigStore.state.value
        val baseUrl = cfg.normalizedServerUrl
        val apiKey = cfg.apiKey.trim()
        if (baseUrl == null || apiKey.isEmpty()) {
            loadMockData()
            return@withLock
        }

        val serverKey = "$baseUrl|$apiKey"
        cacheMutex.withLock {
            if (serverCacheKey != serverKey) {
                serverCacheKey = serverKey
                colorCatalog = emptyMap()
                locationNames = emptyMap()
                lowStockThreshold = 20.0
                coverJobKeys = emptyMap()
                missingArchiveCovers.clear()
                missingQueueThumbs.clear()
            }
        }

        val relayConfig = relayConfigStore.state.value.config
        _state.update {
            it.copy(
                isRefreshing = true,
                relayConfigured = relayConfig != null,
            )
        }

        try {
            val probeClient = bambuddyClientFactory(baseUrl, apiKey, _state.value.inventoryBackend)

            val (me, printerDtos, checkedBackend, obico, relayDelivery) = coroutineScope {
                val meDeferred = async { probeClient.me() }
                val printersDeferred = async { probeClient.printers() }
                val backendDeferred = async { probeClient.inventoryBackend() }
                val obicoDeferred = async { runCatching { probeClient.obicoStatus() }.getOrNull() }
                val relayDeliveryDeferred = async {
                    if (relayConfig != null) relayAlertClient.delivery(relayConfig) else null
                }
                Quintuple(
                    meDeferred.await(),
                    printersDeferred.await(),
                    backendDeferred.await(),
                    obicoDeferred.await(),
                    relayDeliveryDeferred.await(),
                )
            }

            val backend = checkedBackend ?: _state.value.inventoryBackend
            val client = bambuddyClientFactory(baseUrl, apiKey, backend)

            val (spoolDtos, assignmentDtos, fetchedLocations, fetchedCatalog, fetchedThreshold) = coroutineScope {
                val spoolsDeferred = async { runCatching { client.spools(includeArchived = true) }.getOrNull() }
                val assignmentsDeferred = async { runCatching { client.assignments() }.getOrNull() }
                val locationsDeferred = async { runCatching { client.locations() }.getOrNull() }
                val catalogDeferred = async {
                    if (colorCatalog.isEmpty()) runCatching { client.colorCatalogMap() }.getOrNull() else null
                }
                val thresholdDeferred = async { runCatching { client.lowStockThreshold() }.getOrNull() }
                Quintuple(
                    spoolsDeferred.await(),
                    assignmentsDeferred.await(),
                    locationsDeferred.await(),
                    catalogDeferred.await(),
                    thresholdDeferred.await(),
                )
            }

            cacheMutex.withLock {
                if (fetchedLocations != null) {
                    locationNames = fetchedLocations.associate { it.id to it.name }
                }
                if (fetchedCatalog != null) {
                    colorCatalog = fetchedCatalog
                }
                if (fetchedThreshold != null) {
                    lowStockThreshold = fetchedThreshold
                }
            }

            val extrasByPrinterId = coroutineScope {
                printerDtos.map { dto ->
                    async {
                        val statusDeferred = async { runCatching { client.status(dto.id) }.getOrNull() }
                        val maintDeferred = async { runCatching { client.maintenanceSummary(dto.id) }.getOrNull() }
                        val plugDeferred = async {
                            runCatching {
                                val summary = client.smartPlug(dto.id) ?: return@runCatching null
                                val plugStatus = client.smartPlugStatus(summary.id)
                                SmartPlugPair(summary, plugStatus)
                            }.getOrNull()
                        }
                        dto.id to PrinterExtras(
                            status = statusDeferred.await(),
                            maintenance = maintDeferred.await(),
                            smartPlug = plugDeferred.await(),
                        )
                    }
                }.awaitAll().toMap()
            }

            val assignmentsList = assignmentDtos.orEmpty()
            val assignmentsByPrinterSlot = assignmentsList.associateBy {
                "${it.printerId}-${it.amsId}-${it.trayId}"
            }
            val assignmentsBySpoolId = assignmentsList.associateBy { it.spoolId }

            val printers = printerDtos.map { dto ->
                BambuddyMapper.mapPrinter(
                    dto = dto,
                    extras = extrasByPrinterId[dto.id] ?: PrinterExtras(),
                    obico = obico,
                    assignmentsByPrinterSlot = assignmentsByPrinterSlot,
                )
            }

            synchronized(liveStateLock) {
                cachedPrinterDtos = printerDtos.associateBy { it.id }
                cachedPrinterExtras = extrasByPrinterId
                cachedObico = obico
                cachedAssignmentsByPrinterSlot = assignmentsByPrinterSlot
            }

            val allSpools = spoolDtos.orEmpty().map { dto ->
                BambuddyMapper.mapSpool(
                    dto = dto,
                    assignment = assignmentsBySpoolId[dto.id],
                    locationNames = locationNames,
                    colorCatalog = colorCatalog,
                    lowStockThreshold = lowStockThreshold,
                    backend = backend,
                )
            }
            val activeSpools = allSpools.filter { !it.isArchived }
            val archived = allSpools.filter { it.isArchived }

            val updatedCovers = fetchPrinterCovers(
                printers = printers,
                client = client,
                relayConfig = relayConfig,
            )

            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.Connected(
                        username = me.username,
                        permissions = me.permissions.toSet(),
                    ),
                    printers = printers,
                    spools = activeSpools,
                    archivedSpools = archived,
                    isShowingDemoData = false,
                    isRefreshing = false,
                    lastRefreshedAt = Instant.now(),
                    inventoryBackend = backend,
                    relayAlertsDelivery = relayDelivery ?: it.relayAlertsDelivery,
                    coverImages = updatedCovers,
                    actionError = null,
                )
            }
            checkAlertsNow(notify = true)
        } catch (e: CancellationException) {
            _state.update { it.copy(isRefreshing = false) }
            throw e
        } catch (e: Throwable) {
            _state.update {
                it.copy(
                    connectionStatus = ConnectionStatus.Error(e.message ?: "Connection failed"),
                    isRefreshing = false,
                )
            }
        }
    }

    // MARK: Printer controls & maintenance

    private fun refuseWithoutDeveloperMode(printerId: String): Boolean {
        val printer = printerById(printerId) ?: return false
        if (!printer.lacksDeveloperMode) return false
        _state.update {
            it.copy(
                actionError = "${printer.name} has Developer LAN mode turned off, so print control commands are refused by firmware.",
            )
        }
        return true
    }

    private suspend fun performPrinterAction(
        refreshAfter: Boolean = true,
        localChange: () -> Unit = {},
        operation: suspend (BambuddyApiClient) -> Unit,
    ) {
        if (_state.value.isShowingDemoData) {
            localChange()
            return
        }
        val client = currentClient()
        if (client == null) {
            _state.update { it.copy(actionError = "Not connected to your server. Refresh and try again.") }
            return
        }
        localChange()
        try {
            operation(client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _state.update { it.copy(actionError = e.message ?: "Action failed") }
        }
        if (refreshAfter) {
            refresh()
        }
    }

    suspend fun pausePrinter(printerId: String) {
        if (refuseWithoutDeveloperMode(printerId)) return
        val bbId = bambuddyId(printerId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction(
            localChange = {
                updatePrinter(printerId) { it.copy(state = PrinterState.PAUSED) }
            },
        ) { client ->
            client.pause(bbId)
        }
    }

    suspend fun resumePrinter(printerId: String) {
        if (refuseWithoutDeveloperMode(printerId)) return
        val bbId = bambuddyId(printerId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction(
            localChange = {
                updatePrinter(printerId) { it.copy(state = PrinterState.PRINTING) }
            },
        ) { client ->
            client.resume(bbId)
        }
    }

    suspend fun stopPrinter(printerId: String) {
        if (refuseWithoutDeveloperMode(printerId)) return
        val bbId = bambuddyId(printerId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction(
            localChange = {
                updatePrinter(printerId) {
                    it.copy(
                        state = PrinterState.IDLE,
                        jobFileName = null,
                        progress = null,
                        etaMinutesRemaining = null,
                        estimatedFinish = null,
                    )
                }
            },
        ) { client ->
            client.stop(bbId)
        }
    }

    suspend fun setChamberLight(printerId: String, on: Boolean) {
        val bbId = bambuddyId(printerId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction(
            refreshAfter = false,
            localChange = {
                updatePrinter(printerId) { it.copy(lightOn = on) }
            },
        ) { client ->
            client.setChamberLight(bbId, on)
        }
    }

    suspend fun homeAxes(printerId: String) {
        if (refuseWithoutDeveloperMode(printerId)) return
        val bbId = bambuddyId(printerId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction(refreshAfter = false) { client ->
            client.homeAxes(bbId)
        }
    }

    suspend fun clearPlate(printerId: String) {
        val bbId = bambuddyId(printerId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction(
            localChange = {
                updatePrinter(printerId) { it.copy(awaitingPlateClear = false) }
            },
        ) { client ->
            client.clearPlate(bbId)
        }
    }

    suspend fun rereadRfid(printerId: String, amsIndex: Int, trayIndex: Int) {
        if (refuseWithoutDeveloperMode(printerId)) return
        val bbId = bambuddyId(printerId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction { client ->
            client.rereadRfid(bbId, amsIndex, trayIndex)
        }
    }

    suspend fun setSmartPlug(printerId: String, on: Boolean) {
        val plug = printerById(printerId)?.smartPlug ?: return
        performPrinterAction(
            refreshAfter = false,
            localChange = {
                updatePrinter(printerId) { p ->
                    p.copy(smartPlug = p.smartPlug?.copy(isOn = on))
                }
            },
        ) { client ->
            client.setSmartPlug(plug.id, on)
        }
    }

    suspend fun performMaintenance(printerId: String, taskId: Int) {
        if (printerById(printerId) == null) return
        performPrinterAction(
            localChange = {
                updatePrinter(printerId) { printer ->
                    val updatedTasks = printer.maintenanceTasks.map { task ->
                        if (task.id != taskId) {
                            task
                        } else {
                            val length = when (val iv = task.interval) {
                                is MaintenanceTask.Interval.PrintHours -> iv.hours
                                is MaintenanceTask.Interval.Days -> iv.days
                            }
                            task.copy(
                                elapsed = 0.0,
                                remaining = length,
                                isDue = false,
                                isWarning = false,
                                lastPerformedAt = Instant.now(),
                            )
                        }
                    }
                    printer.copy(
                        maintenanceTasks = updatedTasks,
                        maintenanceOk = updatedTasks.none { it.isDue || it.isWarning },
                    )
                }
            },
        ) { client ->
            client.performMaintenance(taskId)
        }
    }

    // MARK: AMS slot assignment (never calls slot-configure)

    suspend fun assignSpool(spoolId: String, printerId: String, amsIndex: Int, trayIndex: Int) {
        val isDemo = _state.value.isShowingDemoData
        val bbPrinterId = bambuddyId(printerId)
        val bbSpoolId = bambuddyId(spoolId)
        if (!isDemo && (bbPrinterId == null || bbSpoolId == null)) return

        performPrinterAction(
            localChange = {
                _state.update { current ->
                    val updatedPrinters = current.printers.map { p ->
                        p.copy(
                            amsUnits = p.amsUnits.map { u ->
                                u.copy(
                                    trays = u.trays.map { t ->
                                        val isTarget = p.id == printerId && u.index == amsIndex && t.trayIndex == trayIndex
                                        when {
                                            isTarget -> t.copy(spoolId = spoolId)
                                            t.spoolId == spoolId -> t.copy(spoolId = null)
                                            else -> t
                                        }
                                    },
                                )
                            },
                        )
                    }
                    val updatedSpools = current.spools.map { s ->
                        if (s.id == spoolId) {
                            s.copy(location = SpoolLocation.Ams(printerId, amsIndex, trayIndex))
                        } else if (s.location is SpoolLocation.Ams &&
                            s.location.printerId == printerId &&
                            s.location.amsIndex == amsIndex &&
                            s.location.trayIndex == trayIndex
                        ) {
                            s.copy(location = SpoolLocation.Storage(null))
                        } else {
                            s
                        }
                    }
                    current.copy(printers = updatedPrinters, spools = updatedSpools)
                }
            },
        ) { client ->
            client.assignSpool(
                spoolId = bbSpoolId!!,
                printerId = bbPrinterId!!,
                amsId = amsIndex,
                trayId = trayIndex,
            )
        }
    }

    suspend fun unassignSlot(printerId: String, amsIndex: Int, trayIndex: Int) {
        val printer = printerById(printerId) ?: return
        val tray = printer.amsUnits.firstOrNull { it.index == amsIndex }
            ?.trays?.firstOrNull { it.trayIndex == trayIndex }
            ?: return
        val occupantId = tray.spoolId
        val bbPrinterId = bambuddyId(printerId) ?: if (_state.value.isShowingDemoData) 0 else return
        val bbSpoolId = occupantId?.let(::bambuddyId)

        performPrinterAction(
            localChange = {
                _state.update { current ->
                    val updatedPrinters = current.printers.map { p ->
                        if (p.id != printerId) {
                            p
                        } else {
                            p.copy(
                                amsUnits = p.amsUnits.map { u ->
                                    if (u.index != amsIndex) {
                                        u
                                    } else {
                                        u.copy(
                                            trays = u.trays.map { t ->
                                                if (t.trayIndex == trayIndex) t.copy(spoolId = null) else t
                                            },
                                        )
                                    }
                                },
                            )
                        }
                    }
                    val updatedSpools = current.spools.map { s ->
                        if (s.id == occupantId) s.copy(location = SpoolLocation.Storage(null)) else s
                    }
                    current.copy(printers = updatedPrinters, spools = updatedSpools)
                }
            },
        ) { client ->
            client.unassign(
                printerId = bbPrinterId,
                amsId = amsIndex,
                trayId = trayIndex,
                spoolId = bbSpoolId,
            )
        }
    }

    // MARK: Inventory & shopping list

    fun lowStockSpools(): List<Spool> = _state.value.spools.filter { it.isLowStock }

    fun shoppingListItemFor(spool: Spool): ShoppingListItem? =
        _state.value.shoppingList.firstOrNull { it.describes(spool) }

    suspend fun createSpool(
        material: String,
        colorName: String,
        colorHex: String,
        brand: String,
        netWeightGrams: Int,
        extras: SpoolCreateExtras = SpoolCreateExtras(),
    ): Spool? {
        val cleanHex = "#" + colorHex.trim().trimStart('#').uppercase().ifEmpty { "808080" }
        val placeholderId = if (_state.value.isShowingDemoData) {
            "mock-spool-${UUID.randomUUID()}"
        } else {
            "pending-${UUID.randomUUID()}"
        }
        val placeholder = Spool(
            id = placeholderId,
            material = material,
            colorName = colorName.ifBlank { material },
            colorHex = cleanHex,
            extraColorHexes = BambuddyMapper.parseExtraColors(extras.extraColors),
            brand = brand.ifBlank { "Unknown" },
            remainingPercent = 100,
            netWeightGrams = netWeightGrams,
            location = SpoolLocation.Storage(null),
            subtype = extras.subtype,
            effectType = extras.effectType,
            nozzleTempMin = extras.nozzleTempMin,
            nozzleTempMax = extras.nozzleTempMax,
        )

        if (_state.value.isShowingDemoData) {
            _state.update { it.copy(spools = listOf(placeholder) + it.spools) }
            return placeholder
        }
        val client = currentClient()
        if (client == null) {
            _state.update { it.copy(actionError = "Not connected to your server. Refresh and try again.") }
            return null
        }

        _state.update { it.copy(spools = listOf(placeholder) + it.spools) }
        val rgba = extras.rgba ?: BambuddyMapper.rgba(cleanHex, 1.0)
        return try {
            val created = client.createSpool(
                material = material,
                colorName = colorName,
                rgba = rgba,
                brand = brand,
                labelWeight = netWeightGrams,
                extras = extras,
            )
            refresh()
            spoolById("bb-${created.id}") ?: BambuddyMapper.mapSpool(
                dto = created,
                assignment = null,
                locationNames = locationNames,
                colorCatalog = colorCatalog,
                lowStockThreshold = lowStockThreshold,
                backend = _state.value.inventoryBackend,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _state.update { current ->
                current.copy(
                    spools = current.spools.filterNot { it.id == placeholderId },
                    actionError = e.message ?: "Couldn't add spool",
                )
            }
            refresh()
            null
        }
    }

    suspend fun linkTag(
        spoolId: String,
        tagUid: String,
        trayUuid: String?,
        origin: TagLinkOrigin,
    ): Boolean {
        val cleanUid = tagUid.trim()
        if (cleanUid.isEmpty()) return false
        if (_state.value.isShowingDemoData) {
            _state.update { current ->
                current.copy(
                    spools = current.spools.map { s ->
                        if (s.id == spoolId) s.copy(hasTag = true) else s
                    },
                )
            }
            return true
        }
        val bbId = bambuddyId(spoolId) ?: return false
        val client = currentClient() ?: return false
        return try {
            client.linkTag(
                spoolId = bbId,
                tagUid = cleanUid,
                trayUuid = trayUuid,
                origin = origin,
            )
            refresh()
            true
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _state.update { it.copy(actionError = e.message ?: "Couldn't link NFC tag") }
            false
        }
    }

    suspend fun updateSpool(
        spoolId: String,
        material: String,
        colorName: String,
        colorHex: String,
        brand: String,
        subtype: String?,
        netWeightGrams: Int,
        nozzleTempMin: Int?,
        nozzleTempMax: Int?,
        costPerKg: Double?,
        note: String?,
    ) {
        val existing = spoolById(spoolId) ?: return
        val bbId = bambuddyId(spoolId) ?: if (_state.value.isShowingDemoData) 0 else return
        val cleanHex = "#" + colorHex.trim().trimStart('#').uppercase().ifEmpty { "808080" }
        val rgba = BambuddyMapper.rgba(cleanHex, existing.colorAlpha)
        val body = BambuddySpoolUpdateBody(
            material = material,
            subtype = subtype?.takeIf { it.isNotBlank() },
            colorName = colorName,
            rgba = rgba,
            brand = brand,
            labelWeight = netWeightGrams,
            nozzleTempMin = nozzleTempMin,
            nozzleTempMax = nozzleTempMax,
            costPerKg = costPerKg,
            note = note,
        )

        performPrinterAction(
            localChange = {
                _state.update { current ->
                    current.copy(
                        spools = current.spools.map { s ->
                            if (s.id != spoolId) {
                                s
                            } else {
                                s.copy(
                                    material = material,
                                    colorName = colorName.ifBlank { material },
                                    colorHex = cleanHex,
                                    brand = brand.ifBlank { "Unknown" },
                                    subtype = subtype?.takeIf { it.isNotBlank() },
                                    netWeightGrams = netWeightGrams,
                                    nozzleTempMin = nozzleTempMin,
                                    nozzleTempMax = nozzleTempMax,
                                    costPerKg = costPerKg,
                                    note = note,
                                )
                            }
                        },
                    )
                }
            },
        ) { client ->
            client.updateSpool(bbId, body)
        }
    }

    suspend fun archiveSpool(spoolId: String) {
        val target = _state.value.spools.firstOrNull { it.id == spoolId } ?: return
        val bbId = bambuddyId(spoolId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction(
            localChange = {
                val archived = target.copy(
                    archivedAt = Instant.now(),
                    archivedDateIsKnown = true,
                    isLowStock = false,
                )
                removeSpoolLocally(spoolId)
                _state.update { current ->
                    current.copy(archivedSpools = listOf(archived) + current.archivedSpools)
                }
            },
        ) { client ->
            client.archiveSpool(bbId)
        }
    }

    suspend fun restoreSpool(spoolId: String) {
        val target = _state.value.archivedSpools.firstOrNull { it.id == spoolId } ?: return
        val bbId = bambuddyId(spoolId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction(
            localChange = {
                val restored = target.copy(archivedAt = null, location = SpoolLocation.Storage(null))
                _state.update { current ->
                    current.copy(
                        archivedSpools = current.archivedSpools.filterNot { it.id == spoolId },
                        spools = listOf(restored) + current.spools,
                    )
                }
            },
        ) { client ->
            client.restoreSpool(bbId)
        }
    }

    suspend fun deleteSpool(spoolId: String) {
        val bbId = bambuddyId(spoolId) ?: if (_state.value.isShowingDemoData) 0 else return
        performPrinterAction(
            localChange = { removeSpoolLocally(spoolId) },
        ) { client ->
            client.deleteSpool(bbId)
        }
    }

    private fun removeSpoolLocally(spoolId: String) {
        _state.update { current ->
            current.copy(
                spools = current.spools.filterNot { it.id == spoolId },
                archivedSpools = current.archivedSpools.filterNot { it.id == spoolId },
                printers = current.printers.map { p ->
                    p.copy(
                        amsUnits = p.amsUnits.map { u ->
                            u.copy(
                                trays = u.trays.map { t ->
                                    if (t.spoolId == spoolId) t.copy(spoolId = null) else t
                                },
                            )
                        },
                    )
                },
            )
        }
    }

    suspend fun loadSpoolUsage(spoolId: String, limit: Int = 25): List<SpoolUsageRecord>? {
        if (_state.value.isShowingDemoData || _state.value.inventoryBackend != InventoryBackend.BUILT_IN) {
            return null
        }
        val client = currentClient() ?: return null
        val bbId = bambuddyId(spoolId) ?: return null
        val dtos = runCatching { client.spoolUsage(bbId, limit) }.getOrNull() ?: return null
        return dtos.map { dto ->
            BambuddyMapper.mapSpoolUsage(dto) { printerId -> printerById(printerId)?.name }
        }
    }

    suspend fun loadShoppingList() {
        if (_state.value.isShowingDemoData) return
        val client = currentClient() ?: return
        val dtos = runCatching { client.shoppingList() }.getOrNull() ?: return
        _state.update { it.copy(shoppingList = dtos.map(BambuddyMapper::mapShoppingListItem)) }
    }

    suspend fun addToShoppingList(spool: Spool) {
        if (shoppingListItemFor(spool) != null) return
        val body = ShoppingListItemCreateBody(
            material = spool.material,
            subtype = spool.subtype?.takeIf { it.isNotEmpty() },
            brand = if (spool.brand == "Unknown") null else spool.brand,
            colorName = spool.colorName,
            quantitySpools = 1,
        )
        val placeholder = ShoppingListItem(
            id = "pending-${UUID.randomUUID()}",
            bambuddyId = -1,
            material = body.material,
            subtype = body.subtype,
            brand = body.brand,
            colorName = body.colorName,
            quantity = 1,
            status = ShoppingListItem.Status.PENDING,
            addedAt = Instant.now(),
        )
        performShoppingListAction(
            localChange = {
                _state.update { it.copy(shoppingList = listOf(placeholder) + it.shoppingList) }
            },
        ) { client ->
            client.addToShoppingList(body)
        }
    }

    suspend fun setShoppingListStatus(itemId: String, status: ShoppingListItem.Status) {
        val item = _state.value.shoppingList.firstOrNull { it.id == itemId } ?: return
        if (item.bambuddyId < 0 && !_state.value.isShowingDemoData) return
        if (item.status == status) return
        performShoppingListAction(
            localChange = {
                _state.update { current ->
                    current.copy(
                        shoppingList = current.shoppingList.map {
                            if (it.id == itemId) it.copy(status = status) else it
                        },
                    )
                }
            },
        ) { client ->
            client.setShoppingListStatus(item.bambuddyId, status.rawValue)
        }
    }

    suspend fun removeFromShoppingList(itemId: String) {
        val item = _state.value.shoppingList.firstOrNull { it.id == itemId } ?: return
        if (item.bambuddyId < 0 && !_state.value.isShowingDemoData) return
        performShoppingListAction(
            localChange = {
                _state.update { current ->
                    current.copy(shoppingList = current.shoppingList.filterNot { it.id == itemId })
                }
            },
        ) { client ->
            client.removeFromShoppingList(item.bambuddyId)
        }
    }

    private suspend fun performShoppingListAction(
        localChange: () -> Unit,
        operation: suspend (BambuddyApiClient) -> Unit,
    ) {
        if (_state.value.isShowingDemoData) {
            localChange()
            return
        }
        val client = currentClient()
        if (client == null) {
            _state.update { it.copy(actionError = "Not connected to your server. Refresh and try again.") }
            return
        }
        localChange()
        try {
            operation(client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _state.update { it.copy(actionError = e.message ?: "Shopping list update failed") }
        }
        loadShoppingList()
    }

    // MARK: Print queue & history

    suspend fun loadPrints(historyLimit: Int = 40): Unit = printsMutex.withLock {
        if (_state.value.isShowingDemoData) return
        val client = currentClient() ?: return

        _state.update { it.copy(isLoadingPrints = true, printsLoadError = null) }
        try {
            val (queueDtos, historyPage) = coroutineScope {
                val queueDeferred = async { client.queue() }
                val historyDeferred = async { client.printLog(limit = historyLimit, offset = 0) }
                queueDeferred.await() to historyDeferred.await()
            }
            val mappedQueue = BambuddyMapper.mapQueue(queueDtos) { printerById(it)?.name }
            val mappedHistory = historyPage.items.map {
                BambuddyMapper.mapPrintRecord(it) { printerId -> printerById(printerId)?.name }
            }
            val ratesEachPrint = historyPage.ratesEachPrint
            val marked = PrintRecord.markingVerdictEligibility(mappedHistory, eachPrint = ratesEachPrint)

            _state.update {
                it.copy(
                    queue = mappedQueue,
                    printHistory = marked,
                    printHistoryTotal = historyPage.total,
                    serverRatesEachPrint = ratesEachPrint,
                    hasLoadedPrints = true,
                    isLoadingPrints = false,
                    printsLoadError = null,
                )
            }
        } catch (e: CancellationException) {
            _state.update { it.copy(isLoadingPrints = false) }
            throw e
        } catch (e: Throwable) {
            _state.update {
                it.copy(
                    isLoadingPrints = false,
                    printsLoadError = e.message ?: "Couldn't load prints",
                )
            }
        }
    }

    suspend fun loadMoreHistory(pageSize: Int = 40): Boolean = printsMutex.withLock {
        if (_state.value.isShowingDemoData) return true
        val client = currentClient() ?: return false
        val current = _state.value.printHistory
        if (current.size >= _state.value.printHistoryTotal) return true

        return try {
            val page = client.printLog(limit = pageSize, offset = current.size)
            val existingIds = current.mapTo(mutableSetOf()) { it.id }
            val nextItems = page.items
                .map { BambuddyMapper.mapPrintRecord(it) { printerId -> printerById(printerId)?.name } }
                .filter { existingIds.add(it.id) }
            val ratesEachPrint = page.ratesEachPrint || _state.value.serverRatesEachPrint
            val combined = PrintRecord.markingVerdictEligibility(
                records = current + nextItems,
                eachPrint = ratesEachPrint,
            )
            _state.update {
                it.copy(
                    printHistory = combined,
                    printHistoryTotal = page.total,
                    serverRatesEachPrint = ratesEachPrint,
                )
            }
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            false
        }
    }

    suspend fun startQueuedPrint(itemId: String, skipFilamentCheck: Boolean = false) {
        val item = _state.value.queue.firstOrNull { it.id == itemId } ?: return
        if (!item.isStaged && !item.waitsForShortFilament) return
        val wasStaged = item.isStaged
        if (item.printerId != null && refuseWithoutDeveloperMode(item.printerId)) return

        performQueueAction(
            localChange = {
                _state.update { current ->
                    current.copy(
                        queue = current.queue.map {
                            if (it.id == itemId) it.copy(isStaged = false) else it
                        },
                        filamentHold = null,
                    )
                }
            },
            onError = { err ->
                if (err is QueueStartFilamentHoldException) {
                    _state.update { current ->
                        current.copy(
                            queue = current.queue.map {
                                if (it.id == itemId) it.copy(isStaged = wasStaged) else it
                            },
                            filamentHold = FilamentHoldPrompt(
                                itemId = item.bambuddyId,
                                name = item.name,
                                destination = item.destination,
                                hold = err,
                            ),
                        )
                    }
                    true
                } else {
                    false
                }
            },
        ) { client ->
            client.startQueueItem(item.bambuddyId, skipFilamentCheck = skipFilamentCheck)
        }
    }

    suspend fun startQueuedPrintByBambuddyId(bambuddyId: Int, skipFilamentCheck: Boolean = false) {
        val item = _state.value.queue.firstOrNull { it.bambuddyId == bambuddyId } ?: return
        startQueuedPrint(item.id, skipFilamentCheck = skipFilamentCheck)
    }

    suspend fun removeQueuedPrint(itemId: String) {
        val item = _state.value.queue.firstOrNull { it.id == itemId } ?: return
        if (item.status != QueuedPrint.Status.PENDING) return
        performQueueAction(
            localChange = {
                _state.update { current ->
                    current.copy(queue = current.queue.filterNot { it.id == itemId })
                }
            },
        ) { client ->
            client.removeQueueItem(item.bambuddyId)
        }
    }

    fun canMoveQueuedPrint(itemId: String, offset: Int): Boolean {
        val pending = _state.value.queue.filter { it.status == QueuedPrint.Status.PENDING }
        val index = pending.indexOfFirst { it.id == itemId }
        if (index < 0) return false
        return (index + offset) in pending.indices
    }

    suspend fun moveQueuedPrint(itemId: String, offset: Int) {
        val printing = _state.value.queue.filter { it.status == QueuedPrint.Status.PRINTING }
        val pending = _state.value.queue.filter { it.status == QueuedPrint.Status.PENDING }.toMutableList()
        val index = pending.indexOfFirst { it.id == itemId }
        val target = index + offset
        if (index < 0 || target !in pending.indices) return

        val moved = pending[index]
        pending[index] = pending[target]
        pending[target] = moved
        val renumbered = pending.mapIndexed { i, q -> q.copy(position = i + 1) }
        val positions = renumbered.map { it.bambuddyId to it.position }

        performQueueAction(
            localChange = {
                _state.update { it.copy(queue = printing + renumbered) }
            },
        ) { client ->
            client.reorderQueue(positions)
        }
    }

    private suspend fun performQueueAction(
        localChange: () -> Unit,
        onError: (Throwable) -> Boolean = { false },
        operation: suspend (BambuddyApiClient) -> Unit,
    ) {
        if (_state.value.isShowingDemoData) {
            localChange()
            return
        }
        val client = currentClient()
        if (client == null) {
            _state.update { it.copy(actionError = "Not connected to your server. Refresh and try again.") }
            return
        }
        localChange()
        try {
            operation(client)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (!onError(e)) {
                _state.update { it.copy(actionError = e.message ?: "Queue action failed") }
            }
        }
        loadPrints()
    }

    suspend fun setVerdict(recordId: String, verdict: PrintVerdict?) {
        val record = _state.value.printHistory.firstOrNull { it.id == recordId } ?: return
        if (!record.acceptsVerdict) return
        val archiveId = record.archiveId ?: return
        val previous = record.verdict
        if (previous == verdict) return

        if (_state.value.isShowingDemoData) {
            _state.update { current ->
                current.copy(
                    printHistory = current.printHistory.map {
                        if (it.id == recordId) it.copy(verdict = verdict) else it
                    },
                )
            }
            return
        }

        val client = currentClient()
        if (client == null) {
            _state.update { it.copy(actionError = "Not connected to your server. Refresh and try again.") }
            return
        }

        _state.update { current ->
            current.copy(
                printHistory = current.printHistory.map {
                    if (it.id == recordId) it.copy(verdict = verdict) else it
                },
            )
        }

        try {
            client.setVerdict(
                archiveId = archiveId,
                runId = if (_state.value.serverRatesEachPrint) record.logId else null,
                verdict = verdict,
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            _state.update { current ->
                current.copy(
                    printHistory = current.printHistory.map {
                        if (it.id == recordId) it.copy(verdict = previous) else it
                    },
                    actionError = e.message ?: "Couldn't save verdict",
                )
            }
        }
    }

    suspend fun loadArchiveCover(record: PrintRecord) {
        if (_state.value.isShowingDemoData) return
        if (_state.value.archiveCovers.containsKey(record.logId)) return
        if (missingArchiveCovers.contains(record.logId)) return
        val client = currentClient() ?: return
        val relayConfig = relayConfigStore.state.value.config

        val bytes = try {
            client.printLogThumbnailData(record.logId)
        } catch (e: BambuddyApiException.Http) {
            if (e.statusCode == 404 && record.archiveId != null && relayConfig != null) {
                relayCoverClient.archiveCoverData(relayConfig, record.archiveId)
            } else {
                if (e.statusCode == 404) missingArchiveCovers.add(record.logId)
                null
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

        if (bytes != null) {
            _state.update { it.copy(archiveCovers = it.archiveCovers + (record.logId to bytes)) }
        } else if (record.archiveId == null || relayConfig == null) {
            missingArchiveCovers.add(record.logId)
        }
    }

    suspend fun loadQueueThumbnail(item: QueuedPrint) {
        if (_state.value.isShowingDemoData) return
        val thumb = item.thumbnail ?: return
        if (_state.value.queueThumbnails.containsKey(item.id)) return
        if (missingQueueThumbs.contains(item.id)) return
        val client = currentClient() ?: return

        val bytes = try {
            when (thumb) {
                is QueuedPrint.Thumbnail.Archive -> client.archiveThumbnailData(thumb.id)
                is QueuedPrint.Thumbnail.LibraryFile -> client.libraryFileThumbnailData(thumb.id)
            }
        } catch (e: BambuddyApiException.Http) {
            if (e.statusCode == 404) missingQueueThumbs.add(item.id)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }

        if (bytes != null) {
            _state.update { it.copy(queueThumbnails = it.queueThumbnails + (item.id to bytes)) }
        }
    }

    // MARK: Covers & live stream

    private suspend fun fetchPrinterCovers(
        printers: List<Printer>,
        client: BambuddyApiClient,
        relayConfig: RelayConfig?,
    ): Map<String, ByteArray> {
        val currentCovers = _state.value.coverImages.toMutableMap()
        val nextJobKeys = coverJobKeys.toMutableMap()

        val fetched = coroutineScope {
            printers.map { printer ->
                async {
                    val jobName = printer.jobFileName
                    if (jobName == null) {
                        return@async printer.id to Pair<String?, ByteArray?>(null, null)
                    }
                    val cacheKey = "${printer.id}|$jobName|${relayConfig?.url.orEmpty()}"
                    if (nextJobKeys[printer.id] == cacheKey && currentCovers.containsKey(printer.id)) {
                        return@async printer.id to Pair(cacheKey, currentCovers[printer.id])
                    }
                    val bytes = fetchCoverBytes(printer, client, relayConfig)
                    printer.id to Pair(if (bytes != null) cacheKey else null, bytes)
                }
            }.awaitAll()
        }

        for ((printerId, result) in fetched) {
            val (key, bytes) = result
            if (bytes != null && key != null) {
                currentCovers[printerId] = bytes
                nextJobKeys[printerId] = key
            } else if (key == null) {
                currentCovers.remove(printerId)
                nextJobKeys.remove(printerId)
            }
        }
        coverJobKeys = nextJobKeys
        return currentCovers
    }

    private suspend fun fetchCoverBytes(
        printer: Printer,
        client: BambuddyApiClient,
        relayConfig: RelayConfig?,
    ): ByteArray? {
        if (relayConfig != null) {
            when (val display = relayCoverClient.displayCoverImageData(relayConfig, printer.name, 480, 480)) {
                is RelayCoverClient.DisplayCover.Image -> return display.bytes
                RelayCoverClient.DisplayCover.Unsupported -> {
                    relayCoverClient.coverImageData(relayConfig, printer.name, 480)?.let { return it }
                }

                RelayCoverClient.DisplayCover.Unavailable -> Unit
            }
        }
        val bbId = bambuddyId(printer.id) ?: return null
        if (bbId in printersWithoutCover) return null
        // A Klipper/Prusa/... printer on PrintBuddy never has a `/cover` (that renders a Bambu 3MF), so
        // don't ask: use the slicer thumbnail PrintBuddy saved on the print's archive. A job picture,
        // never a camera frame.
        if (!printer.isBambuProvider) return archiveThumbnailCover(printer, bbId, client)
        return try {
            client.coverImageData(bbId)
        } catch (error: CancellationException) {
            throw error
        } catch (error: BambuddyApiException.Http) {
            if (error.statusCode == 404) printersWithoutCover.add(bbId)
            null
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun archiveThumbnailCover(printer: Printer, bbId: Int, client: BambuddyApiClient): ByteArray? =
        try {
            val candidates = client.recentArchives(bbId).map {
                ArchiveCoverCandidate(it.id, it.printName ?: it.filename.orEmpty(), it.thumbnailPath != null)
            }
            ArchiveCoverMatcher.pick(candidates, printer.jobFileName)?.let { client.archiveThumbnailData(it) }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            null
        }

    private suspend fun refreshRelayStatus(config: RelayConfig?) {
        val delivery = if (config != null) relayAlertClient.delivery(config) else null
        _state.update { it.copy(relayAlertsDelivery = delivery) }
    }

    private suspend fun clearStreamTokenCache() {
        streamTokenMutex.withLock {
            cachedStreamToken = null
            cachedStreamTokenAtMs = 0L
        }
    }

    private suspend fun streamToken(client: BambuddyApiClient, forceFresh: Boolean = false): String =
        streamTokenMutex.withLock {
            val now = System.currentTimeMillis()
            val existing = cachedStreamToken
            if (!forceFresh && existing != null && (now - cachedStreamTokenAtMs) < streamTokenMaxAgeMs) {
                return@withLock existing
            }
            try {
                val fresh = client.cameraStreamToken()
                cachedStreamToken = fresh
                cachedStreamTokenAtMs = System.currentTimeMillis()
                fresh
            } catch (t: Throwable) {
                cachedStreamToken = null
                cachedStreamTokenAtMs = 0L
                throw t
            }
        }

    suspend fun cameraSnapshotBytes(printerId: String): ByteArray? {
        if (_state.value.isShowingDemoData) return null
        val client = currentClient() ?: return null
        val bbId = bambuddyId(printerId) ?: return null
        return try {
            try {
                client.cameraSnapshotData(bbId, streamToken(client))
            } catch (http: BambuddyApiException.Http) {
                if (http.statusCode == 401 || http.statusCode == 403) {
                    client.cameraSnapshotData(bbId, streamToken(client, forceFresh = true))
                } else {
                    throw http
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun liveStreamUrl(
        printerId: String,
        fps: Int = 15,
        forceFreshToken: Boolean = true,
    ): String? {
        val client = currentClient() ?: return null
        val bbId = bambuddyId(printerId) ?: return null
        return try {
            val token = streamToken(client, forceFresh = forceFreshToken)
            client.cameraStreamUrl(bbId, token, fps = fps)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun stopLiveStream(printerId: String) {
        val client = currentClient() ?: return
        val bbId = bambuddyId(printerId) ?: return
        runCatching { client.stopCameraStream(bbId) }
    }

    fun printerById(printerId: String): Printer? =
        _state.value.printers.firstOrNull { it.id == printerId }

    fun spoolById(spoolId: String?): Spool? {
        if (spoolId == null) return null
        return _state.value.spools.firstOrNull { it.id == spoolId }
            ?: _state.value.archivedSpools.firstOrNull { it.id == spoolId }
    }

    // MARK: Alerts, Notification History & UnifiedPush

    suspend fun checkAlertsNow(notify: Boolean = true): Int = alertCheckMutex.withLock {
        val current = _state.value
        if (current.isShowingDemoData) return 0

        val cfg = bambuddyConfigStore.state.value
        val serverUrl = cfg.normalizedServerUrl ?: return 0
        val client = currentClient() ?: return 0
        val relayConfig = relayConfigStore.state.value.config
        val delivery = current.relayAlertsDelivery

        val result = when {
            relayConfig != null && delivery?.active == true && current.unifiedPushEndpoint == null ->
                alertSyncEngine.checkRelayFeed(relayConfig)

            delivery?.active != true ->
                alertSyncEngine.checkBambuddyLog(client, serverUrl)

            else -> null
        } ?: return 0

        val persisted = alertSyncEngine.currentState()
        _state.update {
            it.copy(
                alertHistory = persisted.history,
                mutedAlerts = persisted.mutedAlerts,
                unreadAlertCount = persisted.history.count { entry -> !entry.isRead },
                alertFeedLastError = result.error,
                alertFeedLastCheckedAt = if (result.error == null) Instant.now() else it.alertFeedLastCheckedAt,
            )
        }
        if (notify && result.newAlerts.isNotEmpty()) {
            onNewAlerts?.invoke(result.newAlerts)
        }
        return result.newAlerts.size
    }

    suspend fun muteAlert(title: String, body: String) {
        if (_state.value.isShowingDemoData) {
            val target = RelayAlertClient.MutedAlert(title = title, body = body)
            _state.update { current ->
                val nextHistory = current.alertHistory.filterNot { it.title == title && it.body == body }
                val nextMutes = if (current.mutedAlerts.contains(target)) current.mutedAlerts else current.mutedAlerts + target
                current.copy(
                    alertHistory = nextHistory,
                    mutedAlerts = nextMutes,
                    unreadAlertCount = nextHistory.count { entry -> !entry.isRead },
                )
            }
            return
        }
        val next = alertSyncEngine.mute(title, body, relayConfigStore.state.value.config)
        applyAlertFeedState(next)
    }

    suspend fun unmuteAlert(alert: RelayAlertClient.MutedAlert) {
        if (_state.value.isShowingDemoData) {
            _state.update { current ->
                current.copy(mutedAlerts = current.mutedAlerts.filterNot { it == alert })
            }
            return
        }
        val next = alertSyncEngine.unmute(alert, relayConfigStore.state.value.config)
        applyAlertFeedState(next)
    }

    suspend fun markAllAlertsRead() {
        if (_state.value.isShowingDemoData) {
            _state.update { current ->
                current.copy(
                    alertHistory = current.alertHistory.map { if (it.isRead) it else it.copy(isRead = true) },
                    unreadAlertCount = 0,
                )
            }
            return
        }
        val next = alertSyncEngine.markAllRead()
        applyAlertFeedState(next)
    }

    suspend fun clearAlertHistory() {
        if (_state.value.isShowingDemoData) {
            _state.update { it.copy(alertHistory = emptyList(), unreadAlertCount = 0) }
            return
        }
        val next = alertSyncEngine.clearHistory()
        applyAlertFeedState(next)
    }

    suspend fun loadAlertPhoto(entryId: String): ByteArray? = alertSyncEngine.loadPhoto(entryId)

    suspend fun handleIncomingPushBytes(rawBytes: ByteArray): AlertSyncEngine.PushHandleResult {
        if (WebPushCrypto.looksLikePlaintextJson(rawBytes)) {
            return handleIncomingPush(rawBytes.toString(Charsets.UTF_8))
        }
        val keyPair = webPushKeyStore.currentKeyPair() ?: return AlertSyncEngine.PushHandleResult.Ignored
        val decrypted = runCatching {
            WebPushCrypto.decryptAes128Gcm(rawBytes, keyPair)
        }.getOrNull() ?: return AlertSyncEngine.PushHandleResult.Ignored
        alertSyncEngine.setUnifiedPushEncryptionConfirmed(true)
        return processPushJson(decrypted.toString(Charsets.UTF_8))
    }

    /**
     * Entry point for a plaintext push payload. Older relays never encrypt, so plaintext is
     * accepted until this registration has proven it encrypts; after that it is a downgrade and is
     * dropped.
     */
    suspend fun handleIncomingPush(rawJson: String): AlertSyncEngine.PushHandleResult {
        if (alertSyncEngine.currentState().unifiedPushEncryptionConfirmed) {
            return AlertSyncEngine.PushHandleResult.Ignored
        }
        return processPushJson(rawJson)
    }

    private suspend fun processPushJson(rawJson: String): AlertSyncEngine.PushHandleResult {
        val relayConfig = relayConfigStore.state.value.config
        val result = alertSyncEngine.handlePushPayload(rawJson, relayConfig)
        if (result is AlertSyncEngine.PushHandleResult.Alert) {
            applyAlertFeedState(alertSyncEngine.currentState())
        }
        onPushEvent?.invoke(result)
        return result
    }

    suspend fun onUnifiedPushEndpoint(endpoint: String, distributor: String?): Boolean {
        val keys = webPushKeyStore.getOrCreateKeyPair()
        val initialState = alertSyncEngine.setUnifiedPushRegistration(
            endpoint = endpoint,
            distributor = distributor,
            encrypted = false,
        )
        applyAlertFeedState(initialState)
        val deviceKey = initialState.deviceKey ?: return false
        val relayConfig = relayConfigStore.state.value.config ?: return false
        val registered = relayAlertClient.registerUnifiedPush(
            config = relayConfig,
            endpoint = endpoint,
            deviceKey = deviceKey,
            p256dh = keys?.p256dhBase64Url,
            auth = keys?.authBase64Url,
        )
        if (registered && keys != null) {
            val encryptedState = alertSyncEngine.setUnifiedPushRegistration(
                endpoint = endpoint,
                distributor = distributor,
                encrypted = true,
            )
            applyAlertFeedState(encryptedState)
        }
        return registered
    }

    private suspend fun upgradeUnifiedPushEncryptionIfNeeded() {
        val currentFeed = alertSyncEngine.currentState()
        val endpoint = currentFeed.unifiedPushEndpoint ?: return
        val deviceKey = currentFeed.deviceKey ?: return
        val relayConfig = relayConfigStore.state.value.config ?: return
        val keys = webPushKeyStore.getOrCreateKeyPair() ?: return
        val registered = relayAlertClient.registerUnifiedPush(
            config = relayConfig,
            endpoint = endpoint,
            deviceKey = deviceKey,
            p256dh = keys.p256dhBase64Url,
            auth = keys.authBase64Url,
        )
        if (registered) {
            val updated = alertSyncEngine.setUnifiedPushRegistration(
                endpoint = endpoint,
                distributor = currentFeed.unifiedPushDistributor,
                encrypted = true,
            )
            applyAlertFeedState(updated)
        }
    }

    suspend fun onUnifiedPushUnregistered() {
        val currentFeed = alertSyncEngine.currentState()
        val relayConfig = relayConfigStore.state.value.config
        val deviceKey = currentFeed.deviceKey
        if (relayConfig != null && !deviceKey.isNullOrBlank()) {
            relayAlertClient.unregisterUnifiedPush(relayConfig, deviceKey)
        }
        val next = alertSyncEngine.setUnifiedPushRegistration(
            endpoint = null,
            distributor = null,
            encrypted = false,
        )
        applyAlertFeedState(next)
    }

    fun livePrintDataForPrinter(printerId: String): LivePrintNotificationData? {
        val printer = printerById(printerId) ?: return null
        val isActive = printer.jobPhase?.isActive == true ||
            printer.state == PrinterState.PRINTING ||
            printer.state == PrinterState.PAUSED
        if (!isActive) return null
        val highestSeverity = printer.alertLevel?.name?.lowercase()
        val coverBytes = _state.value.coverImages[printer.id]
        return LivePrintNotificationData(
            printerId = printer.id,
            printerName = printer.name,
            state = printer.jobPhase?.liveNotificationLabel ?: printer.state.label,
            jobName = BambuddyMapper.printDisplayName(printer.jobFileName),
            progressPercent = ((printer.progress ?: 0.0) * 100.0).roundToInt().coerceIn(0, 100),
            currentLayer = printer.currentLayer,
            totalLayers = printer.totalLayers,
            remainingMinutes = printer.etaMinutesRemaining,
            hmsCount = printer.hmsErrors.size,
            hmsSeverity = highestSeverity,
            coverImageBytes = coverBytes,
        )
    }

    private fun applyAlertFeedState(feedState: AlertFeedState) {
        _state.update { current ->
            current.copy(
                alertHistory = feedState.history,
                mutedAlerts = feedState.mutedAlerts,
                unreadAlertCount = feedState.history.count { !it.isRead },
                unifiedPushEndpoint = feedState.unifiedPushEndpoint,
                unifiedPushDistributor = feedState.unifiedPushDistributor,
                unifiedPushEncrypted = feedState.unifiedPushEncrypted,
            )
        }
    }

    private fun updatePrinter(printerId: String, transform: (Printer) -> Printer) {
        _state.update { current ->
            current.copy(
                printers = current.printers.map { p ->
                    if (p.id == printerId) transform(p) else p
                },
            )
        }
    }

    private fun startLiveEventStream(scope: CoroutineScope) {
        val cfg = bambuddyConfigStore.state.value
        val baseUrl = cfg.normalizedServerUrl ?: run {
            stopLiveEventStream()
            return
        }
        val apiKey = cfg.apiKey.trim().takeIf { it.isNotEmpty() } ?: run {
            stopLiveEventStream()
            return
        }
        if (_state.value.isShowingDemoData) {
            stopLiveEventStream()
            return
        }

        val serverKey = "$baseUrl|$apiKey"
        synchronized(liveStateLock) {
            if (liveStream != null && liveStreamServerKey == serverKey) return
        }

        stopLiveEventStream()

        val stream = eventStreamFactory(
            baseUrl,
            { currentClient()?.webSocketToken() },
            { event -> handleLiveEvent(event, scope) },
        )
        val stateJob = scope.launch {
            stream.state.collect { streamState ->
                _state.update { it.copy(liveStreamState = streamState) }
            }
        }

        synchronized(liveStateLock) {
            liveStream = stream
            liveStreamStateJob = stateJob
            liveStreamServerKey = serverKey
        }
        stream.start(scope)
    }

    private fun stopLiveEventStream() {
        val streamToStop: BambuddyEventStream?
        val stateJobToCancel: Job?
        val jobsToCancel: List<Job>
        synchronized(liveStateLock) {
            streamToStop = liveStream
            liveStream = null
            liveStreamServerKey = null
            stateJobToCancel = liveStreamStateJob
            liveStreamStateJob = null
            jobsToCancel = buildList {
                debouncedRefreshJob?.let(::add)
                debouncedPrintsJob?.let(::add)
                addAll(coverUpdateJobs.values)
            }
            debouncedRefreshJob = null
            debouncedPrintsJob = null
            coverUpdateJobs.clear()
        }
        jobsToCancel.forEach { it.cancel() }
        stateJobToCancel?.cancel()
        streamToStop?.stop()
        _state.update { it.copy(liveStreamState = BambuddyEventStream.State.Idle) }
    }

    private suspend fun handleLiveEvent(event: BambuddyWsEvent, scope: CoroutineScope) {
        when (event) {
            is BambuddyWsEvent.PrinterStatus -> applyLivePrinterStatus(
                printerId = event.printerId,
                statusDto = event.status,
                scope = scope,
            )

            is BambuddyWsEvent.PrintStart,
            is BambuddyWsEvent.PrintComplete,
            is BambuddyWsEvent.ArchiveChanged,
            -> {
                if (_state.value.hasLoadedPrints) {
                    scheduleDebouncedPrintsRefresh(scope)
                }
            }

            BambuddyWsEvent.InventoryChanged -> scheduleDebouncedFullRefresh(scope)
            BambuddyWsEvent.Pong,
            is BambuddyWsEvent.Other,
            -> Unit
        }
    }

    private fun applyLivePrinterStatus(
        printerId: Int,
        statusDto: BambuddyStatusDto,
        scope: CoroutineScope,
    ) {
        val dto: BambuddyPrinterDto?
        val mergedExtras: PrinterExtras?
        val obico: BambuddyObicoStatusDto?
        val assignments: Map<String, BambuddyAssignmentDto>
        synchronized(liveStateLock) {
            dto = cachedPrinterDtos[printerId]
            if (dto == null) {
                mergedExtras = null
                obico = null
                assignments = emptyMap()
            } else {
                val previousExtras = cachedPrinterExtras[printerId] ?: PrinterExtras()
                mergedExtras = previousExtras.copy(status = statusDto)
                cachedPrinterExtras = cachedPrinterExtras + (printerId to mergedExtras)
                obico = cachedObico
                assignments = cachedAssignmentsByPrinterSlot
            }
        }
        if (dto == null || mergedExtras == null) {
            scheduleDebouncedFullRefresh(scope)
            return
        }

        val updatedPrinter = BambuddyMapper.mapPrinter(
            dto = dto,
            extras = mergedExtras,
            obico = obico,
            assignmentsByPrinterSlot = assignments,
        )
        val previousPrinter = _state.value.printers.firstOrNull { it.id == updatedPrinter.id }
        _state.update { current ->
            val exists = current.printers.any { it.id == updatedPrinter.id }
            val nextPrinters = if (exists) {
                current.printers.map { if (it.id == updatedPrinter.id) updatedPrinter else it }
            } else {
                current.printers + updatedPrinter
            }
            val nextCovers = if (updatedPrinter.jobFileName == null && current.coverImages.containsKey(updatedPrinter.id)) {
                current.coverImages - updatedPrinter.id
            } else {
                current.coverImages
            }
            current.copy(
                printers = nextPrinters,
                coverImages = nextCovers,
                lastRefreshedAt = Instant.now(),
            )
        }

        val jobChanged = previousPrinter?.jobFileName != updatedPrinter.jobFileName
        val jobName = updatedPrinter.jobFileName
        if (jobName == null) {
            synchronized(liveStateLock) {
                coverUpdateJobs.remove(updatedPrinter.id)?.cancel()
            }
            coverJobKeys = coverJobKeys - updatedPrinter.id
        } else if (jobChanged || !_state.value.coverImages.containsKey(updatedPrinter.id)) {
            val relayConfig = relayConfigStore.state.value.config
            val cacheKey = "${updatedPrinter.id}|$jobName|${relayConfig?.url.orEmpty()}"
            if (coverJobKeys[updatedPrinter.id] != cacheKey) {
                val client = currentClient() ?: return
                val job = scope.launch {
                    val bytes = fetchCoverBytes(updatedPrinter, client, relayConfig)
                    if (bytes != null) {
                        coverJobKeys = coverJobKeys + (updatedPrinter.id to cacheKey)
                        _state.update { it.copy(coverImages = it.coverImages + (updatedPrinter.id to bytes)) }
                    }
                }
                synchronized(liveStateLock) {
                    coverUpdateJobs.remove(updatedPrinter.id)?.cancel()
                    coverUpdateJobs[updatedPrinter.id] = job
                }
            }
        }
    }

    private fun scheduleDebouncedFullRefresh(scope: CoroutineScope) {
        synchronized(liveStateLock) {
            debouncedRefreshJob?.cancel()
            debouncedRefreshJob = scope.launch {
                delay(1_500L)
                refresh()
            }
        }
    }

    private fun scheduleDebouncedPrintsRefresh(scope: CoroutineScope) {
        synchronized(liveStateLock) {
            debouncedPrintsJob?.cancel()
            debouncedPrintsJob = scope.launch {
                delay(1_000L)
                loadPrints()
            }
        }
    }

    private suspend fun resetServerCaches() {
        cacheMutex.withLock {
            serverCacheKey = null
            colorCatalog = emptyMap()
            locationNames = emptyMap()
            lowStockThreshold = 20.0
            coverJobKeys = emptyMap()
            missingArchiveCovers.clear()
            missingQueueThumbs.clear()
            printersWithoutCover.clear()
        }
        synchronized(liveStateLock) {
            cachedPrinterDtos = emptyMap()
            cachedPrinterExtras = emptyMap()
            cachedObico = null
            cachedAssignmentsByPrinterSlot = emptyMap()
        }
    }

    private fun bambuddyId(id: String): Int? =
        id.removePrefix("bb-").toIntOrNull()

    private data class Quintuple<A, B, C, D, E>(
        val first: A,
        val second: B,
        val third: C,
        val fourth: D,
        val fifth: E,
    )
}
