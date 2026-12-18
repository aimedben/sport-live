package com.vivid.feature.streaming.youtube

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.OpenInNew
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.LiveTv
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.vivid.core.ui.LocalWindowWidthClass
import com.vivid.core.ui.adaptiveContentMaxWidth
import com.vivid.core.ui.theme.VividSpacing
import com.vivid.feature.streaming.R
import kotlinx.coroutines.launch

@Composable
fun YouTubeLiveRoute(
    onBack: () -> Unit,
    onOpenCameraPreview: () -> Unit,
    viewModel: YouTubeLiveViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val pendingConsent by viewModel.pendingConsentIntent.collectAsStateWithLifecycle(initialValue = null)

    val consentLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartIntentSenderForResult(),
    ) { result ->
        viewModel.onConsentResult(
            resultOk = result.resultCode == Activity.RESULT_OK,
            data = result.data,
        )
    }

    LaunchedEffect(pendingConsent) {
        val intentSender = pendingConsent ?: return@LaunchedEffect
        viewModel.consumePendingConsentIntent()
        consentLauncher.launch(IntentSenderRequest.Builder(intentSender).build())
    }

    val context = LocalContext.current
    var permissionErrorMessage by remember { mutableStateOf<String?>(null) }
    val permissionMsg = stringResource(R.string.yt_live_permission_required)
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { results ->
        val allGranted = requiredStreamPermissions().all { perm ->
            results[perm] == true ||
                ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
        if (allGranted) {
            permissionErrorMessage = null
            viewModel.startLive()
        } else {
            permissionErrorMessage = permissionMsg
        }
    }

    fun requestPermissionsAndStartLive() {
        val missing = requiredStreamPermissions().filter {
            ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            permissionErrorMessage = null
            viewModel.startLive()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    YouTubeLiveScreen(
        state = state,
        permissionError = permissionErrorMessage,
        onBack = onBack,
        onOpenCameraPreview = onOpenCameraPreview,
        onConnect = viewModel::connectAccount,
        onDisconnect = viewModel::disconnectAccount,
        onSelectChannel = viewModel::selectChannel,
        onTitleChange = viewModel::updateTitle,
        onDescriptionChange = viewModel::updateDescription,
        onPrivacyChange = viewModel::updatePrivacy,
        onResolutionChange = viewModel::updateResolution,
        onFrameRateChange = viewModel::updateFrameRate,
        onStartLive = ::requestPermissionsAndStartLive,
        onStopLive = viewModel::stopLive,
        onDismissError = {
            permissionErrorMessage = null
            viewModel.clearError()
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun YouTubeLiveScreen(
    state: YouTubeLiveUiState,
    permissionError: String? = null,
    onBack: () -> Unit,
    onOpenCameraPreview: () -> Unit,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSelectChannel: (String) -> Unit,
    onTitleChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    onPrivacyChange: (YouTubePrivacyStatus) -> Unit,
    onResolutionChange: (YouTubeResolution) -> Unit,
    onFrameRateChange: (YouTubeFrameRate) -> Unit,
    onStartLive: () -> Unit,
    onStopLive: () -> Unit,
    onDismissError: () -> Unit,
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val coroutineScope = rememberCoroutineScope()
    val copiedMessage = stringResource(R.string.yt_live_link_copied)
    var confirmStopVisible by rememberSaveable { mutableStateOf(false) }

    val activeStreaming = state.status.isStreamingActive()

    if (confirmStopVisible) {
        AlertDialog(
            onDismissRequest = { confirmStopVisible = false },
            title = { Text(stringResource(R.string.yt_live_stop_confirm_title)) },
            text = { Text(stringResource(R.string.yt_live_stop_confirm_message)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmStopVisible = false
                        onStopLive()
                    },
                    modifier = Modifier.testTag("yt_confirm_stop_button"),
                ) {
                    Text(stringResource(R.string.yt_live_stop_confirm))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmStopVisible = false }) {
                    Text(stringResource(R.string.yt_live_keep_live))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.yt_live_screen_title)) },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier.testTag("yt_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.yt_live_nav_back),
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onOpenCameraPreview,
                        modifier = Modifier.testTag("yt_open_camera_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Videocam,
                            contentDescription = stringResource(R.string.yt_live_open_camera_button),
                        )
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
    ) { paddingValues ->
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = adaptiveContentMaxWidth(LocalWindowWidthClass.current))
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(paddingValues)
                    .padding(VividSpacing.x4),
                verticalArrangement = Arrangement.spacedBy(VividSpacing.x4),
            ) {
                StatusBannerCard(
                    state = state,
                    permissionError = permissionError,
                    onDismissError = onDismissError,
                    onCopyLink = { url ->
                        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        clipboard?.setPrimaryClip(ClipData.newPlainText("YouTube Live", url))
                        coroutineScope.launch { snackbarHostState.showSnackbar(copiedMessage) }
                    },
                    onOpenLink = { url ->
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                        runCatching { context.startActivity(intent) }
                    },
                )

                AccountAndChannelCard(
                    state = state,
                    controlsLocked = activeStreaming,
                    onConnect = onConnect,
                    onDisconnect = onDisconnect,
                    onSelectChannel = onSelectChannel,
                )

                BroadcastConfigCard(
                    config = state.config,
                    enabled = state.isAuthenticated && !activeStreaming,
                    onTitleChange = onTitleChange,
                    onDescriptionChange = onDescriptionChange,
                    onPrivacyChange = onPrivacyChange,
                    onResolutionChange = onResolutionChange,
                    onFrameRateChange = onFrameRateChange,
                )

                BroadcastActionButtons(
                    state = state,
                    onStartLive = onStartLive,
                    onRequestStop = {
                        if (state.status == YouTubeLiveStatus.LIVE) {
                            confirmStopVisible = true
                        } else {
                            onStopLive()
                        }
                    },
                    onOpenCameraPreview = onOpenCameraPreview,
                )
            }
        }
    }
}

@Composable
private fun StatusBannerCard(
    state: YouTubeLiveUiState,
    permissionError: String?,
    onDismissError: () -> Unit,
    onCopyLink: (String) -> Unit,
    onOpenLink: (String) -> Unit,
) {
    val containerColor = when (state.status) {
        YouTubeLiveStatus.LIVE -> MaterialTheme.colorScheme.errorContainer
        YouTubeLiveStatus.YOUTUBE_RECEIVING_VIDEO,
        YouTubeLiveStatus.CONNECTED,
        -> MaterialTheme.colorScheme.secondaryContainer
        YouTubeLiveStatus.RECONNECTING,
        YouTubeLiveStatus.PREPARING_BROADCAST,
        YouTubeLiveStatus.CONNECTING_ENCODER,
        YouTubeLiveStatus.SENDING_VIDEO,
        YouTubeLiveStatus.AUTHENTICATING,
        -> MaterialTheme.colorScheme.tertiaryContainer
        YouTubeLiveStatus.ERROR -> MaterialTheme.colorScheme.errorContainer
        YouTubeLiveStatus.DISCONNECTED -> MaterialTheme.colorScheme.surfaceContainerHigh
    }
    val contentColor = when (state.status) {
        YouTubeLiveStatus.LIVE, YouTubeLiveStatus.ERROR -> MaterialTheme.colorScheme.onErrorContainer
        YouTubeLiveStatus.YOUTUBE_RECEIVING_VIDEO, YouTubeLiveStatus.CONNECTED -> MaterialTheme.colorScheme.onSecondaryContainer
        YouTubeLiveStatus.DISCONNECTED -> MaterialTheme.colorScheme.onSurface
        else -> MaterialTheme.colorScheme.onTertiaryContainer
    }

    Card(
        modifier = Modifier.fillMaxWidth().testTag("yt_status_card"),
        colors = CardDefaults.cardColors(
            containerColor = containerColor,
            contentColor = contentColor,
        ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(VividSpacing.x4),
            verticalArrangement = Arrangement.spacedBy(VividSpacing.x2),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(VividSpacing.x2),
            ) {
                when (state.status) {
                    YouTubeLiveStatus.AUTHENTICATING,
                    YouTubeLiveStatus.PREPARING_BROADCAST,
                    YouTubeLiveStatus.CONNECTING_ENCODER,
                    YouTubeLiveStatus.RECONNECTING,
                    -> CircularProgressIndicator(
                        modifier = Modifier.size(20.dp),
                        strokeWidth = 2.dp,
                        color = contentColor,
                    )
                    YouTubeLiveStatus.LIVE -> Icon(Icons.Filled.LiveTv, contentDescription = null)
                    YouTubeLiveStatus.CONNECTED,
                    YouTubeLiveStatus.YOUTUBE_RECEIVING_VIDEO,
                    -> Icon(Icons.Filled.CheckCircle, contentDescription = null)
                    YouTubeLiveStatus.ERROR -> Icon(Icons.Filled.ErrorOutline, contentDescription = null)
                    YouTubeLiveStatus.DISCONNECTED -> Icon(Icons.Filled.CloudOff, contentDescription = null)
                    YouTubeLiveStatus.SENDING_VIDEO -> Icon(Icons.Filled.Refresh, contentDescription = null)
                }
                Text(
                    text = statusLabel(state.status),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("yt_status_label"),
                )
                Spacer(Modifier.weight(1f))
                state.measuredBitrateKbps?.let { kbps ->
                    Text(
                        text = stringResource(R.string.yt_live_bitrate_value, kbps),
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
            }

            if (state.status == YouTubeLiveStatus.RECONNECTING) {
                Text(
                    text = stringResource(
                        R.string.yt_live_reconnecting_progress,
                        state.reconnectAttempt.coerceAtLeast(1),
                        state.maxReconnectAttempts,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            state.activeSession?.healthStatus?.takeIf { it.isNotBlank() }?.let { health ->
                Text(
                    text = stringResource(R.string.yt_live_stream_health, health),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            val errorToShow = permissionError ?: (state.error ?: state.completionNotice)?.let { resolveErrorText(it) }
            if (errorToShow != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = errorToShow,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.weight(1f).testTag("yt_error_text"),
                    )
                    TextButton(
                        onClick = onDismissError,
                        modifier = Modifier.testTag("yt_dismiss_error_button"),
                    ) {
                        Text(stringResource(R.string.yt_live_dismiss_error))
                    }
                }
            }

            state.activeSession?.let { session ->
                HorizontalDivider(color = contentColor.copy(alpha = 0.2f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(VividSpacing.x2),
                ) {
                    Icon(Icons.Filled.Link, contentDescription = null)
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.yt_live_watch_link_label),
                            style = MaterialTheme.typography.labelMedium,
                        )
                        Text(
                            text = session.watchUrl,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("yt_watch_url_text"),
                        )
                    }
                    IconButton(
                        onClick = { onCopyLink(session.watchUrl) },
                        modifier = Modifier.testTag("yt_copy_link_button"),
                    ) {
                        Icon(
                            Icons.Filled.ContentCopy,
                            contentDescription = stringResource(R.string.yt_live_copy_link),
                        )
                    }
                    IconButton(
                        onClick = { onOpenLink(session.watchUrl) },
                        modifier = Modifier.testTag("yt_open_link_button"),
                    ) {
                        Icon(
                            Icons.AutoMirrored.Filled.OpenInNew,
                            contentDescription = stringResource(R.string.yt_live_open_link),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AccountAndChannelCard(
    state: YouTubeLiveUiState,
    controlsLocked: Boolean,
    onConnect: () -> Unit,
    onDisconnect: () -> Unit,
    onSelectChannel: (String) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(VividSpacing.x4),
            verticalArrangement = Arrangement.spacedBy(VividSpacing.x3),
        ) {
            Text(
                text = stringResource(R.string.yt_live_account_title),
                style = MaterialTheme.typography.titleMedium,
            )

            val selected = state.selectedChannel
            if (!state.isAuthenticated || selected == null) {
                Text(
                    text = stringResource(R.string.yt_live_connect_desc),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(
                    onClick = onConnect,
                    enabled = state.status != YouTubeLiveStatus.AUTHENTICATING,
                    modifier = Modifier.fillMaxWidth().testTag("yt_connect_button"),
                ) {
                    Text(stringResource(R.string.yt_live_connect_button))
                }
            } else {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(VividSpacing.x3),
                ) {
                    if (!selected.thumbnailUrl.isNullOrBlank()) {
                        AsyncImage(
                            model = selected.thumbnailUrl,
                            contentDescription = stringResource(R.string.yt_live_channel_avatar_desc),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.surfaceVariant),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.AccountCircle,
                                contentDescription = stringResource(R.string.yt_live_channel_avatar_desc),
                                modifier = Modifier.size(32.dp),
                            )
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = selected.title,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("yt_channel_name"),
                        )
                        Text(
                            text = stringResource(R.string.yt_live_channel_id, selected.id),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.testTag("yt_channel_id"),
                        )
                    }

                    OutlinedButton(
                        onClick = onDisconnect,
                        enabled = !controlsLocked,
                        modifier = Modifier.testTag("yt_disconnect_button"),
                    ) {
                        Text(stringResource(R.string.yt_live_disconnect_button))
                    }
                }

                if (state.channels.size > 1) {
                    Text(
                        text = stringResource(R.string.yt_live_select_channel),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(VividSpacing.x2),
                        verticalArrangement = Arrangement.spacedBy(VividSpacing.x1),
                    ) {
                        state.channels.forEach { channel ->
                            FilterChip(
                                selected = channel.id == selected.id,
                                enabled = !controlsLocked,
                                onClick = { onSelectChannel(channel.id) },
                                label = { Text(channel.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                modifier = Modifier.testTag("yt_channel_chip_${channel.id}"),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BroadcastConfigCard(
    config: YouTubeBroadcastConfig,
    enabled: Boolean,
    onTitleChange: (String) -> Unit,
    onDescriptionChange: (String) -> Unit,
    onPrivacyChange: (YouTubePrivacyStatus) -> Unit,
    onResolutionChange: (YouTubeResolution) -> Unit,
    onFrameRateChange: (YouTubeFrameRate) -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(VividSpacing.x4),
            verticalArrangement = Arrangement.spacedBy(VividSpacing.x3),
        ) {
            Text(
                text = stringResource(R.string.yt_live_broadcast_section),
                style = MaterialTheme.typography.titleMedium,
            )

            OutlinedTextField(
                value = config.title,
                onValueChange = onTitleChange,
                enabled = enabled,
                singleLine = true,
                label = { Text(stringResource(R.string.yt_live_title_label)) },
                placeholder = { Text(stringResource(R.string.yt_live_title_placeholder)) },
                modifier = Modifier.fillMaxWidth().testTag("yt_title_input"),
            )

            OutlinedTextField(
                value = config.description,
                onValueChange = onDescriptionChange,
                enabled = enabled,
                minLines = 2,
                maxLines = 4,
                label = { Text(stringResource(R.string.yt_live_description_label)) },
                placeholder = { Text(stringResource(R.string.yt_live_description_placeholder)) },
                modifier = Modifier.fillMaxWidth().testTag("yt_description_input"),
            )

            Text(
                text = stringResource(R.string.yt_live_privacy_label),
                style = MaterialTheme.typography.labelLarge,
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                val privacies = YouTubePrivacyStatus.entries
                privacies.forEachIndexed { index, privacy ->
                    SegmentedButton(
                        selected = config.privacyStatus == privacy,
                        enabled = enabled,
                        onClick = { onPrivacyChange(privacy) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = privacies.size),
                        modifier = Modifier.testTag("yt_privacy_${privacy.name}"),
                    ) {
                        Text(
                            text = when (privacy) {
                                YouTubePrivacyStatus.PUBLIC -> stringResource(R.string.yt_live_privacy_public)
                                YouTubePrivacyStatus.UNLISTED -> stringResource(R.string.yt_live_privacy_unlisted)
                                YouTubePrivacyStatus.PRIVATE -> stringResource(R.string.yt_live_privacy_private)
                            },
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            Text(
                text = stringResource(R.string.yt_live_resolution_label),
                style = MaterialTheme.typography.labelLarge,
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(VividSpacing.x2),
                verticalArrangement = Arrangement.spacedBy(VividSpacing.x1),
            ) {
                YouTubeResolution.entries.forEach { res ->
                    FilterChip(
                        selected = config.resolution == res,
                        enabled = enabled,
                        onClick = { onResolutionChange(res) },
                        label = { Text(res.apiValue) },
                        modifier = Modifier.testTag("yt_res_${res.name}"),
                    )
                }
            }

            Text(
                text = stringResource(R.string.yt_live_fps_label),
                style = MaterialTheme.typography.labelLarge,
            )
            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                val fpsEntries = YouTubeFrameRate.entries
                fpsEntries.forEachIndexed { index, fps ->
                    SegmentedButton(
                        selected = config.frameRate == fps,
                        enabled = enabled,
                        onClick = { onFrameRateChange(fps) },
                        shape = SegmentedButtonDefaults.itemShape(index = index, count = fpsEntries.size),
                        modifier = Modifier.testTag("yt_fps_${fps.fps}"),
                    ) {
                        Text(stringResource(R.string.yt_live_fps_option, fps.fps))
                    }
                }
            }
        }
    }
}

@Composable
private fun BroadcastActionButtons(
    state: YouTubeLiveUiState,
    onStartLive: () -> Unit,
    onRequestStop: () -> Unit,
    onOpenCameraPreview: () -> Unit,
) {
    val active = state.status.isStreamingActive()
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(VividSpacing.x2),
    ) {
        if (!active) {
            Button(
                onClick = onStartLive,
                enabled = state.isAuthenticated && state.status != YouTubeLiveStatus.AUTHENTICATING,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("yt_start_live_button"),
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null)
                Spacer(Modifier.width(VividSpacing.x2))
                Text(stringResource(R.string.yt_live_start_button))
            }
        } else {
            Button(
                onClick = onRequestStop,
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.error,
                    contentColor = MaterialTheme.colorScheme.onError,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp)
                    .testTag("yt_stop_live_button"),
            ) {
                Icon(Icons.Filled.Stop, contentDescription = null)
                Spacer(Modifier.width(VividSpacing.x2))
                Text(stringResource(R.string.yt_live_stop_button))
            }

            OutlinedButton(
                onClick = onOpenCameraPreview,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("yt_return_camera_button"),
            ) {
                Icon(Icons.Filled.Videocam, contentDescription = null)
                Spacer(Modifier.width(VividSpacing.x2))
                Text(stringResource(R.string.yt_live_open_camera_button))
            }
        }
    }
}

@Composable
internal fun statusLabel(status: YouTubeLiveStatus): String = when (status) {
    YouTubeLiveStatus.DISCONNECTED -> stringResource(R.string.yt_live_status_disconnected)
    YouTubeLiveStatus.AUTHENTICATING -> stringResource(R.string.yt_live_status_authenticating)
    YouTubeLiveStatus.CONNECTED -> stringResource(R.string.yt_live_status_connected)
    YouTubeLiveStatus.PREPARING_BROADCAST -> stringResource(R.string.yt_live_status_preparing_broadcast)
    YouTubeLiveStatus.CONNECTING_ENCODER -> stringResource(R.string.yt_live_status_connecting_encoder)
    YouTubeLiveStatus.SENDING_VIDEO -> stringResource(R.string.yt_live_status_sending_video)
    YouTubeLiveStatus.YOUTUBE_RECEIVING_VIDEO -> stringResource(R.string.yt_live_status_receiving_video)
    YouTubeLiveStatus.LIVE -> stringResource(R.string.yt_live_status_live)
    YouTubeLiveStatus.RECONNECTING -> stringResource(R.string.yt_live_status_reconnecting)
    YouTubeLiveStatus.ERROR -> stringResource(R.string.yt_live_status_error)
}

@Composable
private fun resolveErrorText(error: YouTubeError): String = when (error) {
    YouTubeError.AuthCancelled -> stringResource(R.string.yt_live_error_auth_cancelled)
    YouTubeError.AuthorizationRequired -> stringResource(R.string.yt_live_error_auth_required)
    YouTubeError.TokenExpired -> stringResource(R.string.yt_live_error_token_expired)
    YouTubeError.PlayServicesUnavailable -> stringResource(R.string.yt_live_error_play_services)
    YouTubeError.NoYouTubeChannel -> stringResource(R.string.yt_live_error_no_channel)
    is YouTubeError.LiveStreamingNotEnabled -> stringResource(
        R.string.yt_live_error_live_not_enabled,
        error.detail ?: "liveStreamingNotEnabled",
    )
    YouTubeError.QuotaExceeded -> stringResource(R.string.yt_live_error_quota)
    YouTubeError.MissingBroadcastTitle -> stringResource(R.string.yt_live_error_missing_title)
    is YouTubeError.NetworkError -> stringResource(R.string.yt_live_error_network)
    is YouTubeError.ApiError -> stringResource(
        R.string.yt_live_error_api,
        error.httpCode,
        error.detail ?: error.reason ?: "",
    )
    is YouTubeError.EncoderError -> stringResource(
        R.string.yt_live_error_encoder,
        error.detail ?: "",
    )
    is YouTubeError.BroadcastTransitionFailed -> stringResource(
        R.string.yt_live_error_transition,
        error.detail ?: "",
    )
    YouTubeError.InvalidIngestionInfo -> stringResource(R.string.yt_live_error_ingestion)
}

private fun requiredStreamPermissions(): List<String> = buildList {
    add(Manifest.permission.CAMERA)
    add(Manifest.permission.RECORD_AUDIO)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        add(Manifest.permission.POST_NOTIFICATIONS)
    }
}
