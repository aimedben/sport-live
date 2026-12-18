package com.vivid.feature.streaming.youtube

import android.content.Intent
import android.content.IntentSender
import androidx.lifecycle.ViewModel
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import javax.inject.Inject

@HiltViewModel
class YouTubeLiveViewModel @Inject constructor(
    private val coordinator: YouTubeLiveCoordinator,
    private val authManager: YouTubeAuthManager,
) : ViewModel() {

    val uiState: StateFlow<YouTubeLiveUiState> = coordinator.uiState

    val pendingConsentIntent = authManager.state.map { it.pendingConsentIntent }

    fun connectAccount() = coordinator.connectAccount()

    fun onConsentResult(resultOk: Boolean, data: Intent?) = coordinator.onConsentResult(resultOk, data)

    fun consumePendingConsentIntent() = authManager.consumePendingConsentIntent()

    fun selectChannel(channelId: String) = coordinator.selectChannel(channelId)

    fun disconnectAccount() = coordinator.disconnectAccount()

    fun updateTitle(title: String) = coordinator.updateTitle(title)

    fun updateDescription(description: String) = coordinator.updateDescription(description)

    fun updatePrivacy(privacy: YouTubePrivacyStatus) = coordinator.updatePrivacy(privacy)

    fun updateResolution(resolution: YouTubeResolution) = coordinator.updateResolution(resolution)

    fun updateFrameRate(frameRate: YouTubeFrameRate) = coordinator.updateFrameRate(frameRate)

    fun startLive() = coordinator.startLive()

    fun stopLive() = coordinator.stopLive()

    fun clearError() = coordinator.clearError()
}
