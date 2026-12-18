package com.vivid.feature.streaming.destinations

import android.content.Intent
import kotlinx.coroutines.flow.StateFlow

/**
 * Common abstraction for broadcasting destinations (YouTube, Facebook, Instagram, TikTok).
 * Implementations manage real OAuth or encrypted RTMP ingestion without fake states.
 */
interface LiveDestinationAdapter {
    val platform: LivePlatform
    val destinationState: StateFlow<DestinationUiState>
    val broadcastStatus: StateFlow<ActiveBroadcastStatus>

    suspend fun connect(): ConnectOutcome
    suspend fun onGoogleConsentResult(resultOk: Boolean, data: Intent?) {}
    suspend fun disconnect()
    suspend fun selectTarget(targetId: String)
    suspend fun saveRtmpConfiguration(serverUrl: String, streamKey: String, accountLabel: String = ""): Result<Unit> =
        Result.failure(UnsupportedOperationException("RTMP configuration not used for $platform"))

    suspend fun startBroadcast(config: BroadcastFormConfig): BroadcastStartResult
    suspend fun stopBroadcast(): Result<BroadcastEndedSummary>
    fun clearError() {}
}
