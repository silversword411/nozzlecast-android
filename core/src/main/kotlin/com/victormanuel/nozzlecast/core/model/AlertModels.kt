package com.victormanuel.nozzlecast.core.model

import com.victormanuel.nozzlecast.core.network.RelayAlertClient
import kotlinx.serialization.Serializable

@Serializable
data class AlertHistoryEntry(
    val id: String,
    val title: String,
    val body: String,
    val receivedAtEpochMs: Long,
    val isRead: Boolean = false,
    val printerName: String? = null,
    val timeSensitive: Boolean = false,
    val hasPhoto: Boolean = false,
)

@Serializable
data class AlertCursor(
    val sourceKey: String,
    val lastId: Int,
)

@Serializable
data class AlertFeedState(
    val history: List<AlertHistoryEntry> = emptyList(),
    val mutedAlerts: List<RelayAlertClient.MutedAlert> = emptyList(),
    val bambuddyCursor: AlertCursor? = null,
    val relayCursor: AlertCursor? = null,
    val deviceKey: String? = null,
    val unifiedPushEndpoint: String? = null,
    val unifiedPushDistributor: String? = null,
    val unifiedPushEncrypted: Boolean = false,
    /** True once this registration has delivered a payload that decrypted; plaintext is refused after that. */
    val unifiedPushEncryptionConfirmed: Boolean = false,
)

@Serializable
data class PushEventPayload(
    val type: String,
    val id: String? = null,
    val title: String? = null,
    val body: String? = null,
    val event: String? = null,
    val printer: String? = null,
    val printerId: String? = null,
    val printerName: String? = null,
    val photoID: String? = null,
    val timeSensitive: Boolean = false,
    val receivedAt: String? = null,
    val state: String? = null,
    val jobName: String? = null,
    val progress: Int? = null,
    val currentLayer: Int? = null,
    val totalLayers: Int? = null,
    val remainingMinutes: Int? = null,
    val hmsCount: Int = 0,
    val hmsSeverity: String? = null,
    val coverAvailable: Boolean = false,
)

/**
 * Sliced plate cover and progress details for Android 16 `Notification.ProgressStyle` and
 * API 31-35 ongoing progress notifications. Cover bytes must only ever come from sliced plate
 * renders (never live camera snapshots).
 */
data class LivePrintNotificationData(
    val printerId: String,
    val printerName: String,
    val state: String,
    val jobName: String?,
    val progressPercent: Int,
    val currentLayer: Int?,
    val totalLayers: Int?,
    val remainingMinutes: Int?,
    val hmsCount: Int = 0,
    val hmsSeverity: String? = null,
    val coverImageBytes: ByteArray? = null,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is LivePrintNotificationData) return false
        return printerId == other.printerId &&
            printerName == other.printerName &&
            state == other.state &&
            jobName == other.jobName &&
            progressPercent == other.progressPercent &&
            currentLayer == other.currentLayer &&
            totalLayers == other.totalLayers &&
            remainingMinutes == other.remainingMinutes &&
            hmsCount == other.hmsCount &&
            hmsSeverity == other.hmsSeverity &&
            coverImageBytes.contentEqualsNullable(other.coverImageBytes)
    }

    override fun hashCode(): Int {
        var result = printerId.hashCode()
        result = 31 * result + printerName.hashCode()
        result = 31 * result + state.hashCode()
        result = 31 * result + (jobName?.hashCode() ?: 0)
        result = 31 * result + progressPercent
        result = 31 * result + (currentLayer ?: 0)
        result = 31 * result + (totalLayers ?: 0)
        result = 31 * result + (remainingMinutes ?: 0)
        result = 31 * result + hmsCount
        result = 31 * result + (hmsSeverity?.hashCode() ?: 0)
        result = 31 * result + (coverImageBytes?.contentHashCode() ?: 0)
        return result
    }
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = when {
    this == null && other == null -> true
    this != null && other != null -> this.contentEquals(other)
    else -> false
}
