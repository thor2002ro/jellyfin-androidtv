package org.jellyfin.androidtv.ui.player.video

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import android.widget.Toast
import org.jellyfin.androidtv.ui.itemdetail.SubtitleDownload
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.ui.base.Icon
import org.jellyfin.androidtv.ui.base.LocalTextStyle
import org.jellyfin.androidtv.ui.base.Text
import org.jellyfin.androidtv.ui.base.button.Button
import org.jellyfin.androidtv.ui.base.button.IconButton
import org.jellyfin.androidtv.ui.base.list.ListButton
import org.jellyfin.androidtv.ui.livetv.LiveTvTrackCache
import org.jellyfin.androidtv.ui.playback.VideoQueueManager
import org.jellyfin.androidtv.ui.playback.overlay.action.formatSubtitleOffsetSeconds
import org.jellyfin.androidtv.util.TrackSelectionResolver
import org.jellyfin.androidtv.util.sdk.isLiveTv
import org.jellyfin.playback.jellyfin.livetv.liveTvChannelId
import org.jellyfin.androidtv.util.toIso2LanguageDisplayOrSelf
import org.jellyfin.androidtv.util.withoutUndeterminedLanguagePrefix
import org.jellyfin.playback.core.PlaybackManager
import org.jellyfin.playback.core.adjustSubtitleTimingSpeed
import org.jellyfin.playback.core.backend.PlayerTrack
import org.jellyfin.playback.core.backend.TrackType
import org.jellyfin.playback.core.mediastream.PlayableMediaStream
import org.jellyfin.playback.core.mediastream.mediaStream
import org.jellyfin.playback.core.mediastream.mediaStreamFlow
import org.jellyfin.playback.core.model.DEFAULT_SUBTITLE_TIMING_SPEED
import org.jellyfin.playback.core.resetSubtitleTiming
import org.jellyfin.playback.core.queue.queue
import org.jellyfin.playback.media3.exoplayer.mapping.getFfmpegSubtitleMimeType
import org.jellyfin.playback.media3.exoplayer.subtitle.isSubtitleTimingOffsetSupported
import org.jellyfin.playback.jellyfin.playsession.PlaySessionService
import org.jellyfin.playback.jellyfin.queue.baseItem
import org.jellyfin.playback.jellyfin.queue.mediaSourceId
import org.jellyfin.sdk.model.api.BaseItemDto
import org.koin.compose.koinInject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.Locale
import kotlin.time.Duration.Companion.microseconds

private const val SUBTITLE_OFFSET_STEP_SMALL_US = 100_000L
private const val SUBTITLE_OFFSET_STEP_LARGE_US = 500_000L
private const val SUBTITLE_TIMING_SPEED_STEP_SMALL = 0.001f
private const val SUBTITLE_TIMING_SPEED_STEP_LARGE = 0.01f
private const val PERCENT_MULTIPLIER = 100f

private fun formatSubtitleTimingSpeed(speed: Float): String =
	String.format(Locale.getDefault(), "%.1f%%", speed * PERCENT_MULTIPLIER)

private fun formatSubtitleTimingSpeedDelta(delta: Float): String =
	String.format(Locale.getDefault(), "%+.1f%%", delta * PERCENT_MULTIPLIER)

@Composable
fun AudioTrackButton(
	playbackManager: PlaybackManager,
	videoQueueManager: VideoQueueManager = koinInject(),
) {
	val trackBackend = playbackManager.trackSelection ?: return
	val currentStream = currentMediaStream(playbackManager)
	val coroutineScope = rememberCoroutineScope()

	var expanded by remember { mutableStateOf(false) }
	val trackRevision by playbackManager.state.trackRevision.collectAsState()

	val availableTracks = remember(currentStream, trackRevision) {
		trackBackend.getAvailableTracks(TrackType.AUDIO)
	}

	if (availableTracks.size < 2) return

	Box {
		val tooltip = stringResource(R.string.lbl_audio_track)
		val icon = ImageVector.vectorResource(R.drawable.ic_select_audio)
		IconButton(
			onClick = {
				expanded = true
			},
			tooltip = tooltip,
		) {
			Icon(
				imageVector = icon,
				contentDescription = tooltip,
			)
		}

		TrackSelectionPopover(
			expanded = expanded,
			onDismissRequest = { expanded = false },
			tracks = availableTracks,
			title = stringResource(R.string.lbl_audio_track),
			icon = icon,
			onTrackSelected = { track ->
				track?.let {
					it.streamIndex?.let { streamIndex ->
						playbackManager.saveSelectedAudioTrack(videoQueueManager, streamIndex)
						playbackManager.getService<PlaySessionService>()
							?.setSelectedStreamIndexes(audioStreamIndex = streamIndex)
					}

					if (!trackBackend.selectTrack(TrackType.AUDIO, it.index) && it.streamIndex != null) {
						reloadCurrentMediaStreamAfterTrackSelection(playbackManager, coroutineScope)
					}
				}
				expanded = false
			},
		)
	}
}

@Composable
fun SubtitleTrackButton(
	playbackManager: PlaybackManager,
	videoQueueManager: VideoQueueManager = koinInject(),
) {
	val trackBackend = playbackManager.trackSelection ?: return
	val currentStream = currentMediaStream(playbackManager)
	val coroutineScope = rememberCoroutineScope()

	var expanded by remember { mutableStateOf(false) }
	var offsetControlsExpanded by remember { mutableStateOf(false) }
	val trackRevision by playbackManager.state.trackRevision.collectAsState()

	val availableTracks = remember(currentStream, trackRevision) {
		trackBackend.getAvailableTracks(TrackType.SUBTITLE)
	}
	val hasOffsetCapableSubtitle = remember(availableTracks) {
		availableTracks.any(PlayerTrack::supportsSubtitleTimingOffset)
	}
	val subtitleTimingOffsetSupported by playbackManager.state.subtitleTimingOffsetSupported.collectAsState()
	val subtitleTimingSpeedSupported = playbackManager.backend.supportsSubtitleTimingSpeed
	LaunchedEffect(subtitleTimingOffsetSupported) {
		if (!subtitleTimingOffsetSupported) offsetControlsExpanded = false
	}

	val entry by playbackManager.queue.entry.collectAsState()
	val currentEntry = entry
	val item = currentEntry?.baseItem
	val canDownload = SubtitleDownload.allowed(item)
	if (availableTracks.isEmpty() && !canDownload) return
	val context = LocalContext.current
	val owner = LocalLifecycleOwner.current

	Box {
		val tooltip = stringResource(R.string.lbl_subtitle_track)
		val icon = ImageVector.vectorResource(R.drawable.ic_select_subtitle)
		IconButton(
			onClick = {
				offsetControlsExpanded = false
				expanded = true
			},
			tooltip = tooltip,
		) {
			Icon(
				imageVector = icon,
				contentDescription = tooltip,
			)
		}

		TrackSelectionPopover(
			expanded = expanded,
			onDismissRequest = { expanded = false },
			tracks = availableTracks,
			title = stringResource(R.string.lbl_subtitle_track),
			icon = icon,
			showNoneOption = true,
			beforeTracks = {
				if (canDownload && item != null && currentEntry != null) {
					PlayerSelectionItem(
						label = stringResource(R.string.subtitle_download_action),
						isSelected = false,
						onClick = {
							expanded = false
							val sourceId = currentEntry.mediaSourceId
							SubtitleDownload(context, owner, item, sourceId) { updated, source, index ->
								if (playbackManager.queue.entry.value !== currentEntry ||
									currentEntry.baseItem?.id != updated.id || currentEntry.mediaSourceId != sourceId
								) return@SubtitleDownload
								currentEntry.baseItem = updated
								if (index == null) return@SubtitleDownload
								currentEntry.mediaSourceId = source.id
								TrackSelectionResolver.storeSelectedSubtitleTrack(updated, source, videoQueueManager, index)
								playbackManager.getService<PlaySessionService>()?.setSelectedStreamIndexes(subtitleStreamIndex = index)
								reloadCurrentMediaStreamAfterTrackSelection(playbackManager, owner.lifecycleScope) {
									Toast.makeText(context, R.string.subtitle_download_reload_error, Toast.LENGTH_LONG).show()
								}
							}.show()
						},
					)
				}
				if (hasOffsetCapableSubtitle) {
					SubtitleOffsetTrackItem(
						playbackManager = playbackManager,
						expanded = offsetControlsExpanded,
						enabled = subtitleTimingOffsetSupported,
						speedSupported = subtitleTimingSpeedSupported,
						onClick = {
							if (subtitleTimingOffsetSupported) {
								offsetControlsExpanded = !offsetControlsExpanded
							}
						},
					)
				}
			},
			onTrackSelected = { track ->
				val trackIndex = track?.index ?: -1
				// A native track without a server index can still be selected locally.
				val streamIndex = if (track == null) -1 else track.streamIndex
				if (streamIndex != null) {
					playbackManager.saveSelectedSubtitleTrack(videoQueueManager, streamIndex)
					playbackManager.getService<PlaySessionService>()
						?.setSelectedStreamIndexes(subtitleStreamIndex = streamIndex)
				}

				if (!trackBackend.selectTrack(TrackType.SUBTITLE, trackIndex) && streamIndex != null) {
					reloadCurrentMediaStreamAfterTrackSelection(playbackManager, coroutineScope)
				}
				offsetControlsExpanded = false
				expanded = false
			},
		)
	}
}

@Composable
private fun currentMediaStream(playbackManager: PlaybackManager): PlayableMediaStream? {
	val entry by playbackManager.queue.entry.collectAsState()
	val currentEntry = entry ?: return null
	val mediaStream by currentEntry.mediaStreamFlow.collectAsState(initial = currentEntry.mediaStream)
	return mediaStream
}

private fun PlaybackManager.saveSelectedAudioTrack(
	videoQueueManager: VideoQueueManager,
	streamIndex: Int,
) {
	val entry = queue.entry.value
	val item = entry?.baseItem ?: return
	val mediaSource = item.findMediaSource(entry.mediaSourceId)
	TrackSelectionResolver.storeSelectedAudioTrack(item, mediaSource, videoQueueManager, streamIndex)
	LiveTvTrackCache.updateSelectedAudioTrack(item.liveTvChannelId(), streamIndex)
}

private fun PlaybackManager.saveSelectedSubtitleTrack(
	videoQueueManager: VideoQueueManager,
	streamIndex: Int,
) {
	val entry = queue.entry.value
	val item = entry?.baseItem ?: return
	val mediaSource = item.findMediaSource(entry.mediaSourceId)
	TrackSelectionResolver.storeSelectedSubtitleTrack(item, mediaSource, videoQueueManager, streamIndex)
	LiveTvTrackCache.updateSelectedSubtitleTrack(item.liveTvChannelId(), streamIndex)
}

private fun BaseItemDto.findMediaSource(mediaSourceId: String?) = mediaSources
	?.firstOrNull { mediaSource -> mediaSourceId == null || mediaSource.id == mediaSourceId }

private fun reloadCurrentMediaStreamAfterTrackSelection(
	playbackManager: PlaybackManager,
	coroutineScope: CoroutineScope,
	onFailure: () -> Unit = {},
) {
	val isLiveTv = playbackManager.queue.entry.value?.baseItem?.isLiveTv() == true
	val position = playbackManager.state.positionInfo.active.takeUnless { isLiveTv }
	val playWhenReady = playbackManager.state.playWhenReady.value

	coroutineScope.launch {
		try {
			val reloaded = playbackManager.reloadCurrentMediaStream(
				position = position,
				playWhenReady = playWhenReady,
			)
			if (!reloaded) {
				Timber.w("Unable to reload stream after track selection")
				onFailure()
			}
		} catch (error: CancellationException) {
			throw error
		} catch (error: Exception) {
			Timber.e(error, "Failed to reload stream after track selection")
			onFailure()
		}
	}
}

@Composable
@Suppress("LongParameterList")
private fun TrackSelectionPopover(
	expanded: Boolean,
	onDismissRequest: () -> Unit,
	tracks: List<PlayerTrack>,
	title: String,
	icon: ImageVector,
	showNoneOption: Boolean = false,
	beforeTracks: @Composable () -> Unit = {},
	onTrackSelected: (PlayerTrack?) -> Unit,
) {
	PlayerSelectionPopover(
		expanded = expanded,
		onDismissRequest = onDismissRequest,
		title = title,
		icon = icon,
	) {
		beforeTracks()

		if (showNoneOption) {
			PlayerSelectionItem(
				label = stringResource(R.string.lbl_none),
				isSelected = tracks.none { it.isSelected },
				onClick = { onTrackSelected(null) },
			)
		}

		tracks.forEach { track ->
			PlayerSelectionItem(
				label = track.displayLabel,
				isSelected = track.isSelected,
				onClick = { onTrackSelected(track) },
			)
		}
	}
}

@Composable
private fun SubtitleOffsetTrackItem(
	playbackManager: PlaybackManager,
	expanded: Boolean,
	enabled: Boolean,
	speedSupported: Boolean,
	onClick: () -> Unit,
) {
	val subtitleTimingOffset by playbackManager.state.subtitleTimingOffset.collectAsState()
	val subtitleTimingSpeed by playbackManager.state.subtitleTimingSpeed.collectAsState()
	val itemMinHeight = dimensionResource(R.dimen.player_popup_menu_item_min_height)
	val popupMinWidth = dimensionResource(R.dimen.player_popup_menu_wide_min_width)
	val popupMaxWidth = dimensionResource(R.dimen.player_popup_menu_wide_max_width)
	val label = subtitleTimingLabel(subtitleTimingOffset, subtitleTimingSpeed, speedSupported)

	ListButton(
		onClick = onClick,
		enabled = enabled,
		headingContent = {
			Text(
				text = label,
				maxLines = 1,
				overflow = TextOverflow.Ellipsis,
			)
		},
		leadingContent = {
			Icon(
				imageVector = ImageVector.vectorResource(R.drawable.ic_time),
				contentDescription = null,
				modifier = Modifier.size(20.dp),
			)
		},
		modifier = Modifier
			.fillMaxWidth()
			.heightIn(min = itemMinHeight),
	)

	if (expanded) {
		SubtitleOffsetControls(
			playbackManager = playbackManager,
			speedSupported = speedSupported,
			modifier = Modifier.widthIn(min = popupMinWidth, max = popupMaxWidth),
		)
	}
}

@Composable
private fun SubtitleOffsetControls(
	playbackManager: PlaybackManager,
	speedSupported: Boolean,
	modifier: Modifier = Modifier,
) {
	val subtitleTimingOffset by playbackManager.state.subtitleTimingOffset.collectAsState()
	val subtitleTimingSpeed by playbackManager.state.subtitleTimingSpeed.collectAsState()

	Column(
		verticalArrangement = Arrangement.spacedBy(6.dp),
		modifier = modifier.padding(horizontal = 10.dp, vertical = 6.dp),
	) {
		Text(
			text = subtitleTimingLabel(subtitleTimingOffset, subtitleTimingSpeed, speedSupported),
			style = LocalTextStyle.current.copy(fontSize = 12.sp),
		)

		Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
			listOf(
				-SUBTITLE_OFFSET_STEP_LARGE_US,
				-SUBTITLE_OFFSET_STEP_SMALL_US,
				SUBTITLE_OFFSET_STEP_SMALL_US,
				SUBTITLE_OFFSET_STEP_LARGE_US,
			).chunked(2).forEach { amounts ->
				Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
					amounts.forEach { amountUs ->
						AdjustmentButton(
							label = stringResource(R.string.lbl_subtitle_offset_seconds, formatSubtitleOffsetSeconds(amountUs)),
							onClick = { playbackManager.state.adjustSubtitleTimingOffset(amountUs.microseconds) },
						)
					}
				}
			}
		}

		if (speedSupported) {
			Text(
				text = stringResource(R.string.lbl_subtitle_speed),
				style = LocalTextStyle.current.copy(fontSize = 12.sp),
			)
			Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
				listOf(
					-SUBTITLE_TIMING_SPEED_STEP_LARGE,
					-SUBTITLE_TIMING_SPEED_STEP_SMALL,
					SUBTITLE_TIMING_SPEED_STEP_SMALL,
					SUBTITLE_TIMING_SPEED_STEP_LARGE,
				).chunked(2).forEach { amounts ->
					Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
						amounts.forEach { amount ->
							AdjustmentButton(
								label = formatSubtitleTimingSpeedDelta(amount),
								onClick = { playbackManager.state.adjustSubtitleTimingSpeed(amount) },
							)
						}
					}
				}
			}
		}
		Button(
			onClick = { playbackManager.state.resetSubtitleTiming() },
			contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
			modifier = Modifier.fillMaxWidth(),
		) {
			Text(stringResource(R.string.lbl_reset), fontSize = 12.sp)
		}
	}
}

@Composable
private fun subtitleTimingLabel(
	offset: kotlin.time.Duration,
	speed: Float,
	speedSupported: Boolean,
): String {
	val formattedOffset = stringResource(R.string.lbl_subtitle_offset_seconds, formatSubtitleOffsetSeconds(offset))
	return when {
		offset == kotlin.time.Duration.ZERO && (!speedSupported || speed == DEFAULT_SUBTITLE_TIMING_SPEED) ->
			stringResource(R.string.lbl_subtitle_sync)
		speedSupported -> stringResource(
			R.string.lbl_subtitle_sync_current,
			formattedOffset,
			formatSubtitleTimingSpeed(speed),
		)
		else -> stringResource(R.string.lbl_subtitle_offset_current, formattedOffset)
	}
}

@Composable
private fun AdjustmentButton(
	label: String,
	onClick: () -> Unit,
) {
	Button(
		onClick = onClick,
		contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
	) {
		Text(label, fontSize = 12.sp)
	}
}

private val PlayerTrack.displayLabel: String
	get() {
		val displayLanguage = language.toIso2LanguageDisplayOrSelf()
		val displayLabel = label.withoutUndeterminedLanguagePrefix()

		return buildString {
			when {
				displayLabel != null -> append(displayLabel)
				!displayLanguage.isNullOrBlank() -> append(displayLanguage)
				else -> append("Track ${index + 1}")
			}
		}
	}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private fun PlayerTrack.supportsSubtitleTimingOffset(): Boolean {
	if (type != TrackType.SUBTITLE) return false
	val codec = codec ?: return false
	return isSubtitleTimingOffsetSupported(getFfmpegSubtitleMimeType(codec, ""))
}
