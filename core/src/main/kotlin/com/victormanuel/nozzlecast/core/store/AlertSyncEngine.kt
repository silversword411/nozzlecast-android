package com.victormanuel.nozzlecast.core.store

import com.victormanuel.nozzlecast.core.model.AlertCursor
import com.victormanuel.nozzlecast.core.model.AlertFeedState
import com.victormanuel.nozzlecast.core.model.AlertHistoryEntry
import com.victormanuel.nozzlecast.core.model.BambuddyMapper
import com.victormanuel.nozzlecast.core.model.LivePrintNotificationData
import com.victormanuel.nozzlecast.core.model.PushEventPayload
import com.victormanuel.nozzlecast.core.network.BambuddyApiClient
import com.victormanuel.nozzlecast.core.network.BambuddyApiException
import com.victormanuel.nozzlecast.core.network.BambuddyNotificationLogDto
import com.victormanuel.nozzlecast.core.network.NozzleCastJson
import com.victormanuel.nozzlecast.core.network.RelayAlertClient
import com.victormanuel.nozzlecast.core.network.RelayCoverClient
import com.victormanuel.nozzlecast.core.storage.AlertPersistence
import com.victormanuel.nozzlecast.core.storage.RelayConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import kotlin.math.abs

class AlertSyncEngine(
    private val persistence: AlertPersistence,
    private val relayAlertClient: RelayAlertClient,
    private val relayCoverClient: RelayCoverClient,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    data class SyncResult(
        val newAlerts: List<AlertHistoryEntry>,
        val error: String? = null,
    )

    sealed interface PushHandleResult {
        data class Alert(
            val entry: AlertHistoryEntry,
            val photoBytes: ByteArray?,
        ) : PushHandleResult {
            override fun equals(other: Any?): Boolean =
                this === other || (other is Alert && entry == other.entry && photoBytes.contentEqualsNullable(other.photoBytes))

            override fun hashCode(): Int = 31 * entry.hashCode() + (photoBytes?.contentHashCode() ?: 0)
        }

        data class PrintUpdate(
            val data: LivePrintNotificationData,
        ) : PushHandleResult

        data class PrintEnd(
            val printerId: String,
            val printerName: String,
            val state: String,
            val jobName: String?,
        ) : PushHandleResult

        data object Ignored : PushHandleResult
    }

    private val mutex = Mutex()

    suspend fun currentState(): AlertFeedState = mutex.withLock {
        loadOrCreateDeviceKeyLocked()
    }

    suspend fun checkBambuddyLog(
        client: BambuddyApiClient,
        serverUrl: String,
    ): SyncResult = mutex.withLock {
        val entries = try {
            client.notificationLog(limit = BAMBUDDY_PAGE_SIZE)
        } catch (e: CancellationException) {
            throw e
        } catch (e: BambuddyApiException.Http) {
            val message = if (e.statusCode == 403) {
                "Your API key can't read your server's notifications. Give it the notifications:read permission."
            } else {
                e.message ?: "Failed to read notifications (${e.statusCode})."
            }
            return SyncResult(emptyList(), error = message)
        } catch (e: Throwable) {
            return SyncResult(emptyList(), error = e.message ?: "Failed to read notifications.")
        }

        val state = loadOrCreateDeviceKeyLocked()
        val newestId = entries.maxOfOrNull { it.id } ?: 0
        val cursor = state.bambuddyCursor

        if (cursor == null || cursor.sourceKey != serverUrl) {
            val seeded = deduplicateBambuddyLogs(entries)
                .filterNot { isMuted(state.mutedAlerts, it.title, it.message) }
                .take(INITIAL_HISTORY_LIMIT)
                .map { toHistoryEntry(it, isRead = true) }
            val merged = mergeHistory(existing = state.history, incoming = seeded)
            persistence.saveState(
                state.copy(
                    history = merged,
                    bambuddyCursor = AlertCursor(sourceKey = serverUrl, lastId = newestId),
                ),
            )
            return SyncResult(emptyList())
        }

        if (newestId > 0 && newestId < cursor.lastId) {
            persistence.saveState(
                state.copy(
                    bambuddyCursor = AlertCursor(sourceKey = serverUrl, lastId = newestId),
                ),
            )
            return SyncResult(emptyList())
        }

        val advanced = AlertCursor(sourceKey = serverUrl, lastId = maxOf(cursor.lastId, newestId))
        val unviewed = entries.filter { it.id > cursor.lastId }
        if (unviewed.isEmpty()) {
            return SyncResult(emptyList())
        }

        val fresh = deduplicateBambuddyLogs(unviewed)
            .reversed() // Oldest first so history preserves chronological order
            .filterNot { isMuted(state.mutedAlerts, it.title, it.message) }
            .map { toHistoryEntry(it, isRead = false) }

        val updatedHistory = if (fresh.isEmpty()) {
            state.history
        } else {
            mergeHistory(existing = state.history, incoming = fresh.reversed())
        }
        persistence.saveState(
            state.copy(
                history = updatedHistory,
                bambuddyCursor = advanced,
            ),
        )
        return SyncResult(fresh)
    }

    suspend fun checkRelayFeed(relayConfig: RelayConfig): SyncResult {
        val (deviceKey, savedCursor, mutedAlerts) = mutex.withLock {
            val state = loadOrCreateDeviceKeyLocked()
            Triple(
                state.deviceKey!!,
                state.relayCursor?.takeIf { it.sourceKey == relayConfig.url }?.lastId,
                state.mutedAlerts,
            )
        }

        val feed = try {
            relayAlertClient.fetchAlerts(relayConfig, deviceKey = deviceKey, after = savedCursor)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            return SyncResult(emptyList(), error = e.message ?: "Failed to read relay alerts.")
        }

        if (savedCursor == null || feed.latestId < savedCursor) {
            mutex.withLock {
                val latest = loadOrCreateDeviceKeyLocked()
                persistence.saveState(
                    latest.copy(
                        relayCursor = AlertCursor(sourceKey = relayConfig.url, lastId = feed.latestId),
                    ),
                )
            }
            return SyncResult(emptyList())
        }

        val freshItems = feed.items
            .filter { it.id > savedCursor && !isMuted(mutedAlerts, it.title, it.body) }
            .sortedBy { it.id }

        if (freshItems.isEmpty()) {
            mutex.withLock {
                val latest = loadOrCreateDeviceKeyLocked()
                persistence.saveState(
                    latest.copy(
                        relayCursor = AlertCursor(
                            sourceKey = relayConfig.url,
                            lastId = maxOf(savedCursor, feed.latestId),
                        ),
                    ),
                )
            }
            return SyncResult(emptyList())
        }

        val photos = fetchPhotos(relayConfig, freshItems)
        val entries = freshItems.map { item ->
            val id = relayHistoryId(item.id)
            val bytes = photos[item.id]
            if (bytes != null) {
                persistence.saveImage(id, bytes)
            }
            AlertHistoryEntry(
                id = id,
                title = item.title,
                body = item.body,
                receivedAtEpochMs = BambuddyMapper.parseBambuddyTimestamp(item.receivedAt)?.toEpochMilli() ?: nowMs(),
                isRead = false,
                printerName = item.printer,
                timeSensitive = item.timeSensitive == true,
                hasPhoto = bytes != null,
            )
        }

        mutex.withLock {
            val latest = loadOrCreateDeviceKeyLocked()
            val merged = mergeHistory(existing = latest.history, incoming = entries.reversed())
            persistence.saveState(
                latest.copy(
                    history = merged,
                    relayCursor = AlertCursor(
                        sourceKey = relayConfig.url,
                        lastId = maxOf(savedCursor, feed.latestId),
                    ),
                ),
            )
        }

        return SyncResult(entries)
    }

    suspend fun handlePushPayload(
        rawJson: String,
        relayConfig: RelayConfig?,
    ): PushHandleResult {
        val payload = runCatching {
            NozzleCastJson.decodeFromString<PushEventPayload>(rawJson)
        }.getOrNull() ?: return PushHandleResult.Ignored

        return when (payload.type) {
            "alert" -> {
                val title = payload.title?.takeIf { it.isNotBlank() } ?: return PushHandleResult.Ignored
                val body = payload.body.orEmpty()
                val muted = mutex.withLock {
                    isMuted(loadOrCreateDeviceKeyLocked().mutedAlerts, title, body)
                }
                if (muted) return PushHandleResult.Ignored

                val entryId = payload.id?.takeIf { it.isNotBlank() } ?: "push-${nowMs()}-${UUID.randomUUID().toString().take(8)}"
                val photoBytes = payload.photoID?.takeIf { it.isNotBlank() }?.let { photoId ->
                    relayAlertClient.photo(relayConfig, photoId)
                }
                if (photoBytes != null) {
                    persistence.saveImage(entryId, photoBytes)
                }
                val entry = AlertHistoryEntry(
                    id = entryId,
                    title = title,
                    body = body,
                    receivedAtEpochMs = payload.receivedAt?.let {
                        BambuddyMapper.parseBambuddyTimestamp(it)?.toEpochMilli()
                    } ?: nowMs(),
                    isRead = false,
                    printerName = payload.printer ?: payload.printerName,
                    timeSensitive = payload.timeSensitive,
                    hasPhoto = photoBytes != null,
                )
                mutex.withLock {
                    val latest = loadOrCreateDeviceKeyLocked()
                    persistence.saveState(
                        latest.copy(
                            history = mergeHistory(existing = latest.history, incoming = listOf(entry)),
                        ),
                    )
                }
                PushHandleResult.Alert(entry = entry, photoBytes = photoBytes)
            }

            "print_update" -> {
                val printerName = (payload.printerName ?: payload.printer)?.takeIf { it.isNotBlank() }
                    ?: return PushHandleResult.Ignored
                val printerId = payload.printerId?.takeIf { it.isNotBlank() } ?: printerName
                val coverBytes = if (payload.coverAvailable && relayConfig != null) {
                    when (val display = relayCoverClient.displayCoverImageData(relayConfig, printerName, 480, 480)) {
                        is RelayCoverClient.DisplayCover.Image -> display.bytes
                        RelayCoverClient.DisplayCover.Unsupported -> relayCoverClient.coverImageData(relayConfig, printerName, 480)
                        RelayCoverClient.DisplayCover.Unavailable -> null
                    }
                } else {
                    null
                }
                PushHandleResult.PrintUpdate(
                    LivePrintNotificationData(
                        printerId = printerId,
                        printerName = printerName,
                        state = payload.state ?: "PRINTING",
                        jobName = payload.jobName,
                        progressPercent = (payload.progress ?: 0).coerceIn(0, 100),
                        currentLayer = payload.currentLayer,
                        totalLayers = payload.totalLayers,
                        remainingMinutes = payload.remainingMinutes,
                        hmsCount = payload.hmsCount,
                        hmsSeverity = payload.hmsSeverity,
                        coverImageBytes = coverBytes,
                    ),
                )
            }

            "print_end" -> {
                val printerName = (payload.printerName ?: payload.printer)?.takeIf { it.isNotBlank() }
                    ?: return PushHandleResult.Ignored
                val printerId = payload.printerId?.takeIf { it.isNotBlank() } ?: printerName
                PushHandleResult.PrintEnd(
                    printerId = printerId,
                    printerName = printerName,
                    state = payload.state ?: "FINISHED",
                    jobName = payload.jobName,
                )
            }

            else -> PushHandleResult.Ignored
        }
    }

    suspend fun mute(
        title: String,
        body: String,
        relayConfig: RelayConfig?,
    ): AlertFeedState {
        val (updatedState, deviceKey, mutes) = mutex.withLock {
            val state = loadOrCreateDeviceKeyLocked()
            val target = RelayAlertClient.MutedAlert(title = title, body = body)
            val nextMutes = if (state.mutedAlerts.contains(target)) {
                state.mutedAlerts
            } else {
                state.mutedAlerts + target
            }
            val removedIds = state.history
                .filter { it.title == title && it.body == body }
                .map { it.id }
            removedIds.forEach { persistence.deleteImage(it) }
            val nextHistory = state.history.filterNot { it.title == title && it.body == body }
            val next = state.copy(
                mutedAlerts = nextMutes,
                history = nextHistory,
            )
            persistence.saveState(next)
            Triple(next, next.deviceKey!!, next.mutedAlerts)
        }
        if (relayConfig != null) {
            relayAlertClient.syncMutes(relayConfig, deviceKey = deviceKey, mutedAlerts = mutes)
        }
        return updatedState
    }

    suspend fun unmute(
        alert: RelayAlertClient.MutedAlert,
        relayConfig: RelayConfig?,
    ): AlertFeedState {
        val (updatedState, deviceKey, mutes) = mutex.withLock {
            val state = loadOrCreateDeviceKeyLocked()
            val nextMutes = state.mutedAlerts.filterNot { it == alert }
            val next = state.copy(mutedAlerts = nextMutes)
            persistence.saveState(next)
            Triple(next, next.deviceKey!!, next.mutedAlerts)
        }
        if (relayConfig != null) {
            relayAlertClient.syncMutes(relayConfig, deviceKey = deviceKey, mutedAlerts = mutes)
        }
        return updatedState
    }

    suspend fun markAllRead(): AlertFeedState = mutex.withLock {
        val state = loadOrCreateDeviceKeyLocked()
        if (state.history.none { !it.isRead }) return@withLock state
        val next = state.copy(
            history = state.history.map { if (it.isRead) it else it.copy(isRead = true) },
        )
        persistence.saveState(next)
        next
    }

    suspend fun clearHistory(): AlertFeedState = mutex.withLock {
        val state = loadOrCreateDeviceKeyLocked()
        persistence.clearImages()
        val next = state.copy(history = emptyList())
        persistence.saveState(next)
        next
    }

    suspend fun setUnifiedPushRegistration(
        endpoint: String?,
        distributor: String?,
        encrypted: Boolean = false,
    ): AlertFeedState = mutex.withLock {
        val state = loadOrCreateDeviceKeyLocked()
        // Confirmation belongs to the endpoint: it survives updates to the same registration (a
        // re-sent endpoint, the encrypted flag flipping) and resets when the endpoint changes.
        val sameEndpoint = endpoint != null && endpoint == state.unifiedPushEndpoint
        val next = state.copy(
            unifiedPushEndpoint = endpoint,
            unifiedPushDistributor = distributor,
            unifiedPushEncrypted = encrypted,
            unifiedPushEncryptionConfirmed = sameEndpoint && state.unifiedPushEncryptionConfirmed,
        )
        persistence.saveState(next)
        next
    }

    suspend fun setUnifiedPushEncryptionConfirmed(confirmed: Boolean): AlertFeedState = mutex.withLock {
        val state = loadOrCreateDeviceKeyLocked()
        if (state.unifiedPushEncryptionConfirmed == confirmed) return@withLock state
        val next = state.copy(unifiedPushEncryptionConfirmed = confirmed)
        persistence.saveState(next)
        next
    }

    suspend fun loadPhoto(entryId: String): ByteArray? = withContext(Dispatchers.IO) {
        persistence.loadImage(entryId)
    }

    private fun loadOrCreateDeviceKeyLocked(): AlertFeedState {
        val loaded = persistence.loadState()
        if (!loaded.deviceKey.isNullOrBlank()) return loaded
        val generated = loaded.copy(deviceKey = "android-${UUID.randomUUID()}")
        persistence.saveState(generated)
        return generated
    }

    private suspend fun fetchPhotos(
        relayConfig: RelayConfig,
        items: List<RelayAlertClient.FeedItem>,
    ): Map<Int, ByteArray> {
        val targets = items.mapNotNull { item ->
            val pid = item.photoID?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            item.id to pid
        }
        if (targets.isEmpty()) return emptyMap()

        val semaphore = Semaphore(MAX_CONCURRENT_PHOTO_DOWNLOADS)
        return withContext(Dispatchers.IO) {
            withTimeoutOrNull(PHOTO_FETCH_TIMEOUT_MS) {
                coroutineScope {
                    targets.map { (alertId, photoId) ->
                        async {
                            semaphore.withPermit {
                                val bytes = relayAlertClient.photo(relayConfig, photoId)
                                if (bytes != null) alertId to bytes else null
                            }
                        }
                    }.mapNotNull { it.await() }.toMap()
                }
            }
        } ?: emptyMap()
    }

    private fun toHistoryEntry(
        dto: BambuddyNotificationLogDto,
        isRead: Boolean,
    ): AlertHistoryEntry = AlertHistoryEntry(
        id = "bblog-${dto.id}",
        title = dto.title,
        body = dto.message,
        receivedAtEpochMs = BambuddyMapper.parseBambuddyTimestamp(dto.createdAt)?.toEpochMilli() ?: nowMs(),
        isRead = isRead,
        printerName = dto.printerName,
        timeSensitive = false,
        hasPhoto = false,
    )

    private fun isMuted(
        muted: List<RelayAlertClient.MutedAlert>,
        title: String,
        body: String,
    ): Boolean = muted.any { it.title == title && it.body == body }

    private fun mergeHistory(
        existing: List<AlertHistoryEntry>,
        incoming: List<AlertHistoryEntry>,
    ): List<AlertHistoryEntry> {
        val seenIds = HashSet<String>(existing.size + incoming.size)
        val merged = ArrayList<AlertHistoryEntry>(minOf(MAX_HISTORY_ENTRIES, existing.size + incoming.size))
        for (entry in incoming + existing) {
            if (seenIds.add(entry.id)) {
                merged.add(entry)
                if (merged.size >= MAX_HISTORY_ENTRIES) break
            }
        }
        return merged
    }

    private fun relayHistoryId(id: Int): String = "relayfeed-$id"

    private data class DedupeKey(
        val title: String,
        val message: String,
        val printerId: Int?,
    )

    companion object {
        private const val BAMBUDDY_PAGE_SIZE = 30
        private const val INITIAL_HISTORY_LIMIT = 20
        private const val MAX_HISTORY_ENTRIES = 200
        private const val DEDUPE_WINDOW_MS = 60_000L
        private const val MAX_CONCURRENT_PHOTO_DOWNLOADS = 4
        private const val PHOTO_FETCH_TIMEOUT_MS = 12_000L

        /**
         * One alert sent to two providers is two log rows a moment apart — keep one of each.
         * Returns newest first.
         */
        fun deduplicateBambuddyLogs(entries: List<BambuddyNotificationLogDto>): List<BambuddyNotificationLogDto> {
            val kept = mutableListOf<BambuddyNotificationLogDto>()
            val seenTimestamps = mutableMapOf<DedupeKey, MutableList<Long>>()
            for (entry in entries.sortedByDescending { it.id }) {
                val epochMs = BambuddyMapper.parseBambuddyTimestamp(entry.createdAt)?.toEpochMilli()
                    ?: Long.MIN_VALUE / 2
                val key = DedupeKey(entry.title, entry.message, entry.printerId)
                val prior = seenTimestamps[key]
                val isDuplicate = prior?.any { abs(it - epochMs) < DEDUPE_WINDOW_MS } == true
                if (!isDuplicate) {
                    kept.add(entry)
                    seenTimestamps.getOrPut(key) { mutableListOf() }.add(epochMs)
                }
            }
            return kept
        }
    }
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this == null && other == null -> true
    this != null && other != null -> this.contentEquals(other)
    else -> false
}
