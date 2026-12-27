package org.jellyfin.playback.jellyfin.playsession

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jellyfin.playback.core.backend.PlayerBackendEvent
import org.jellyfin.playback.core.backend.PlayerTrack
import org.jellyfin.playback.core.backend.TrackType
import org.jellyfin.playback.core.mediastream.MediaConversionMethod
import org.jellyfin.playback.core.mediastream.PlayableMediaStream
import org.jellyfin.playback.core.mediastream.mediaStream
import org.jellyfin.playback.core.model.PlayState
import org.jellyfin.playback.core.model.RepeatMode
import org.jellyfin.playback.core.plugin.PlayerService
import org.jellyfin.playback.core.queue.QueueEntry
import org.jellyfin.playback.core.queue.QueueService
import org.jellyfin.playback.core.queue.queue
import org.jellyfin.playback.jellyfin.livetv.liveTvChannelId
import org.jellyfin.playback.jellyfin.queue.baseItem
import org.jellyfin.playback.jellyfin.queue.liveStreamId
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.exception.InvalidStatusException
import org.jellyfin.sdk.api.client.extensions.liveTvApi
import org.jellyfin.sdk.api.client.extensions.sessionApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.PlayMethod
import org.jellyfin.sdk.model.api.PlaybackOrder
import org.jellyfin.sdk.model.api.PlaybackProgressInfo
import org.jellyfin.sdk.model.api.PlaybackStartInfo
import org.jellyfin.sdk.model.api.PlaybackStopInfo
import org.jellyfin.sdk.model.api.QueueItem
import timber.log.Timber
import java.time.LocalDateTime
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import org.jellyfin.sdk.model.api.RepeatMode as SdkRepeatMode

class PlaySessionService(
	private val api: ApiClient,
) : PlayerService() {
	private companion object {
		val PROGRESS_REPORTING_INTERVAL = 3.seconds
		val PAUSED_REPORTING_INTERVAL = 15.seconds
		val LIVE_TV_PROGRAM_REFRESH_RETRY_INTERVAL = 30.seconds
	}

	private var selectedAudioStreamIndex: Int? = null
	private var selectedSubtitleStreamIndex: Int? = null
	private var observedTrackSelection: Pair<Int?, Int?>? = null
	private var lastStoppedStream: PlayableMediaStream? = null
	private var activeSession: PlaybackReportSession? = null
	private val reports = PlaybackReportQueue()
	@Volatile private var explicitlyStoppedStream: PlayableMediaStream? = null
	private var liveTvReportingState: LiveTvReportingState? = null

	override suspend fun onInitialize() {
		state.backendEvents.onEach { event ->
			reports.serialized { handleBackendEvent(event) }
		}.launchIn(coroutineScope)

		// A retry can replace the stream without a new PLAYING transition.
		coroutineScope.launch {
			while (isActive) {
				val playState = state.playState.first { it != PlayState.STOPPED && it != PlayState.ERROR }
				delay(if (playState == PlayState.PAUSED) PAUSED_REPORTING_INTERVAL else PROGRESS_REPORTING_INTERVAL)
				reports.serialized { sendStreamUpdate() }
			}
		}

		manager.queue.entry.onEach {
			selectedAudioStreamIndex = null
			selectedSubtitleStreamIndex = null
			observedTrackSelection = null
			liveTvReportingState = null
		}.launchIn(coroutineScope)

		state.trackRevision
			.drop(1)
			.onEach { reportTrackSelectionChange() }
			.launchIn(coroutineScope)
	}

	private suspend fun handleBackendEvent(event: PlayerBackendEvent) {
		when (event) {
			is PlayerBackendEvent.PlayStateChanged -> when (event.state) {
				PlayState.PLAYING, PlayState.PAUSED -> {
					val stream = event.stream ?: return
					if (manager.queue.entry.value?.mediaStream !== stream) return
					sendStreamUpdate()
				}
				PlayState.BUFFERING -> Unit
				PlayState.STOPPED, PlayState.ERROR -> {
					val stream = event.stream ?: return
					val session = activeSession?.takeIf { it.stream === stream } ?: return
					val entry = manager.queue.entry.value
					if (entry?.mediaStream != null && entry.mediaStream !== stream) {
						retireSession(session, entry, event.position)
						return
					}
					val failed = event.state == PlayState.ERROR
					if (failed || !controlsTimedCompletion(stream)) {
						stopReportedStream(stream, event.position, failed = failed)
					}
				}
			}
			is PlayerBackendEvent.MediaStreamEnded -> {
				if (!controlsTimedCompletion(event.stream)) {
					val session = activeSession?.takeIf { it.stream === event.stream } ?: return
					retireSession(session, manager.queue.entry.value, event.position)
				}
			}
			is PlayerBackendEvent.MediaStreamReplaced -> {
				val session = activeSession?.takeIf { it.stream === event.stream } ?: return
				retireSession(session, manager.queue.entry.value, event.position)
			}
		}
	}

	private data class LiveTvReportingState(
		val itemId: java.util.UUID,
		val item: BaseItemDto,
		val refreshAt: LocalDateTime,
	)

	private data class PlaybackReportingState(
		val item: BaseItemDto?,
		val positionTicks: Long,
	)

	private val MediaConversionMethod.playMethod
		get() = when (this) {
			MediaConversionMethod.None -> PlayMethod.DIRECT_PLAY
			MediaConversionMethod.Remux -> PlayMethod.DIRECT_STREAM
			MediaConversionMethod.Transcode -> PlayMethod.TRANSCODE
		}

	private val RepeatMode.remoteRepeatMode
		get() = when (this) {
			RepeatMode.NONE -> SdkRepeatMode.REPEAT_NONE
			RepeatMode.REPEAT_ENTRY_ONCE -> SdkRepeatMode.REPEAT_ONE
			RepeatMode.REPEAT_ENTRY_INFINITE -> SdkRepeatMode.REPEAT_ALL
		}

	fun sendUpdateIfActive() {
		coroutineScope.launch { reports.serialized { sendStreamUpdate() } }
	}

	fun sendStopIfActive(positionOverride: Duration? = null) {
		val entry = manager.queue.entry.value
		val stream = entry?.mediaStream
		explicitlyStoppedStream = stream
		val position = positionOverride ?: state.positionInfo.active
		val failed = state.playState.value == PlayState.ERROR
		// The caller can clear the queue immediately after this call.
		val fallback = entry?.baseItem?.let { item ->
			if (stream == null) return@let null
			val queue = manager.queue.entries.value.mapNotNull { it.baseItem }
				.map { QueueItem(id = it.id, playlistItemId = it.playlistItemId) }
			PlaybackReportSession(stream, item, queue, position)
		}

		reports.enqueueStop(coroutineScope) {
			val session = activeSession
			if (session != null && (stream == null || session.stream === stream)) {
				stopReportedStream(session.stream, position, failed)
			} else if (fallback != null) {
				if (session != null && !session.sharesSessionWith(fallback.playSessionId, fallback.item, fallback.liveStreamId)) {
					stopReportedStream(session.stream, null, failed)
				}
				activeSession = null
				sendStreamStop(fallback, failed = true, position = position)
			}
		}
	}

	private suspend fun retireSession(session: PlaybackReportSession, entry: QueueEntry?, position: Duration?) {
		val replacement = entry?.mediaStream
		val keepOpen = session.sharesSessionWith(replacement?.identifier, entry?.baseItem, entry?.liveStreamId)
		if (replacement !== session.stream && keepOpen) {
			// A stop would close the tuner or stop the replacement using the same session ID.
			activeSession = null
		} else {
			stopReportedStream(session.stream, position)
		}
	}

	fun setSelectedStreamIndexes(
		audioStreamIndex: Int? = selectedAudioStreamIndex,
		subtitleStreamIndex: Int? = selectedSubtitleStreamIndex,
	) {
		selectedAudioStreamIndex = audioStreamIndex
		selectedSubtitleStreamIndex = subtitleStreamIndex
		sendUpdateIfActive()
	}

	private suspend fun reportTrackSelectionChange() {
		val audioStreamIndex = getSelectedAudioStreamIndex()
		val subtitleStreamIndex = getSelectedSubtitleStreamIndex()
		val selection = audioStreamIndex to subtitleStreamIndex
		if (selection == observedTrackSelection) return

		observedTrackSelection = selection
		selectedAudioStreamIndex = audioStreamIndex
		selectedSubtitleStreamIndex = subtitleStreamIndex
		reports.serialized { if (activeSession != null) sendStreamUpdate() }
	}

	private suspend fun getSelectedAudioStreamIndex() = withContext(Dispatchers.Main) {
		val tracks = manager.trackSelection?.getAvailableTracks(TrackType.AUDIO) ?: return@withContext selectedAudioStreamIndex
		tracks.selectedJellyfinStreamIndex(selectedAudioStreamIndex)
	}

	private suspend fun getSelectedSubtitleStreamIndex(): Int? = withContext(Dispatchers.Main) {
		val tracks = manager.trackSelection?.getAvailableTracks(TrackType.SUBTITLE) ?: return@withContext selectedSubtitleStreamIndex
		tracks.selectedJellyfinStreamIndex(-1)
	}

	private suspend fun getQueue(): List<QueueItem> {
		// The queues are lazy loaded so we only load a small amount of items to set as queue on the
		// backend.
		return manager.queue
			.peekNext(15)
			.mapNotNull { it.baseItem }
			.map { QueueItem(id = it.id, playlistItemId = it.playlistItemId) }
	}

	private suspend fun sendStreamUpdate() {
		val entry = manager.queue.entry.value ?: return
		val stream = entry.mediaStream ?: return
		if (!canReport(stream)) return
		val previous = activeSession
		if (previous != null && previous.stream !== stream) {
			if (!canStart()) return
			retireSession(previous, entry, null)
		}

		val existing = activeSession
		if (existing?.registered != true && !canStart()) return
		val queue = try {
			getQueue()
		} catch (error: CancellationException) {
			throw error
		} catch (error: Exception) {
			Timber.w(error, "Unable to load upcoming items for playback reporting")
			emptyList()
		}
		val session = withContext(Dispatchers.Main) {
			if (!canReport(stream)) return@withContext null
			val position = state.positionInfo.active
			if (existing != null) {
				existing.lastPosition = position
				existing
			} else {
				val item = entry.baseItem ?: return@withContext null
				PlaybackReportSession(stream, item, queue, position)
			}
		} ?: return

		activeSession = session
		lastStoppedStream = null
		val reporting = getPlaybackReportingState(
			item = session.item,
			conversionMethod = session.conversionMethod,
			streamStartedAt = session.streamStartedAt,
			playerPosition = session.lastPosition,
		)
		val playMethod = session.conversionMethod.playMethod
		val audioStreamIndex = getSelectedAudioStreamIndex()
		val subtitleStreamIndex = getSelectedSubtitleStreamIndex()
		val repeatMode = state.repeatMode.value.remoteRepeatMode
		val canSeek = withContext(Dispatchers.Main) { state.canSeek }
		val playbackOrder = when (state.playbackOrder.value) {
			org.jellyfin.playback.core.model.PlaybackOrder.DEFAULT -> PlaybackOrder.DEFAULT
			org.jellyfin.playback.core.model.PlaybackOrder.RANDOM -> PlaybackOrder.SHUFFLE
			org.jellyfin.playback.core.model.PlaybackOrder.SHUFFLE -> PlaybackOrder.SHUFFLE
		}
		if (!canReport(stream)) return
		val isPaused = state.playState.value == PlayState.PAUSED
		if (!session.registered) {
			if (!canStart()) return
			val error = reportError("start") {
				api.sessionApi.reportPlaybackStart(
					PlaybackStartInfo(
						itemId = session.item.id,
						item = reporting.item,
						playSessionId = session.playSessionId,
						mediaSourceId = session.mediaSourceId,
						liveStreamId = session.liveStreamId,
						playlistItemId = session.playlistItemId,
						canSeek = canSeek,
						isMuted = state.volume.muted,
						volumeLevel = (state.volume.volume * 100).roundToInt(),
						isPaused = isPaused,
						aspectRatio = state.videoGeometry.value.videoAspectRatio.toString(),
						positionTicks = reporting.positionTicks,
						playMethod = playMethod,
						audioStreamIndex = audioStreamIndex,
						subtitleStreamIndex = subtitleStreamIndex,
						repeatMode = repeatMode,
						nowPlayingQueue = queue,
						playbackOrder = playbackOrder,
					)
				)
			}
			session.recordStart(error == null)
			if (error == null) Timber.i("Reported playback start for ${session.item.id} session ${session.playSessionId}")
			return
		}

		val progressError = reportError("progress") {
			api.sessionApi.reportPlaybackProgress(
				PlaybackProgressInfo(
					itemId = session.item.id,
					item = reporting.item,
					playSessionId = session.playSessionId,
					mediaSourceId = session.mediaSourceId,
					liveStreamId = session.liveStreamId,
					playlistItemId = session.playlistItemId,
					canSeek = canSeek,
					isMuted = state.volume.muted,
					volumeLevel = (state.volume.volume * 100).roundToInt(),
					isPaused = isPaused,
					aspectRatio = state.videoGeometry.value.videoAspectRatio.toString(),
					positionTicks = reporting.positionTicks,
					playMethod = playMethod,
					audioStreamIndex = audioStreamIndex,
					subtitleStreamIndex = subtitleStreamIndex,
					repeatMode = repeatMode,
					nowPlayingQueue = queue,
					playbackOrder = playbackOrder,
				)
			)
		}
		val pingError = if (session.playSessionId.isNotBlank() && canReport(stream)) {
			reportError("ping") { api.sessionApi.pingPlaybackSession(session.playSessionId) }
		} else null
		session.recordUpdate(progressError == null, progressError.isMissingSession() || pingError.isMissingSession())
	}

	private fun canStart() = state.playState.value == PlayState.PLAYING || state.playState.value == PlayState.PAUSED

	private fun canReport(stream: PlayableMediaStream): Boolean =
		stream !== explicitlyStoppedStream && manager.queue.entry.value?.mediaStream === stream &&
			manager.preparingEntry?.value !== stream.queueEntry &&
			state.playState.value != PlayState.ERROR && state.playState.value != PlayState.STOPPED

	private fun Exception?.isMissingSession() = this is InvalidStatusException && (status == 404 || status == 410)

	private suspend fun reportError(event: String, send: suspend () -> Unit): Exception? = try {
		send()
		null
	} catch (error: CancellationException) {
		throw error
	} catch (error: Exception) {
		Timber.w(error, "Failed to send playback %s", event)
		error
	}

	private suspend fun getPlaybackReportingState(
		item: BaseItemDto,
		conversionMethod: MediaConversionMethod,
		streamStartedAt: LocalDateTime?,
		now: LocalDateTime = LocalDateTime.now(),
		playerPosition: Duration,
	): PlaybackReportingState {
		val reportingItem = getLiveTvReportingItem(item)
		val positionItem = reportingItem ?: item
		val positionTicks = positionItem.getReportingPositionTicks(conversionMethod, playerPosition, streamStartedAt, now)

		return PlaybackReportingState(
			item = reportingItem,
			positionTicks = positionTicks,
		)
	}

	private suspend fun getLiveTvReportingItem(item: BaseItemDto): BaseItemDto? {
		val initialReportingItem = item.getLiveTvReportingItem() ?: run {
			liveTvReportingState = null
			return null
		}
		val now = LocalDateTime.now()
		val cached = liveTvReportingState?.takeIf { it.itemId == item.id }
		if (cached?.refreshAt?.isAfter(now) == true) return cached.item

		val reportingItem = if (cached != null || initialReportingItem.shouldRefreshLiveTvProgram(now)) {
			refreshLiveTvReportingItem(item) ?: initialReportingItem
		} else {
			initialReportingItem
		}

		liveTvReportingState = LiveTvReportingState(
			itemId = item.id,
			item = reportingItem,
			refreshAt = reportingItem.nextLiveTvProgramRefreshAt(now),
		)

		return reportingItem
	}

	private suspend fun refreshLiveTvReportingItem(item: BaseItemDto): BaseItemDto? {
		val channelId = item.liveTvChannelId() ?: return null

		val channel = withContext(Dispatchers.IO) {
			runCatching {
				api.liveTvApi.getChannel(channelId).content
			}.onFailure { error ->
				if (error is CancellationException) throw error
				Timber.w(error, "Failed to refresh Live TV reporting program")
			}.getOrNull()
		} ?: return null

		return item.getLiveTvReportingItem(channel)
	}

	private fun BaseItemDto.shouldRefreshLiveTvProgram(now: LocalDateTime): Boolean {
		val program = currentProgram ?: return true
		val end = program.endDate ?: endDate ?: return true

		return !end.isAfter(now)
	}

	private fun BaseItemDto.nextLiveTvProgramRefreshAt(now: LocalDateTime): LocalDateTime {
		val program = currentProgram
		val end = program?.endDate ?: endDate

		return if (program != null && end != null && end.isAfter(now)) {
			end.plusSeconds(1)
		} else {
			now.plusNanos(LIVE_TV_PROGRAM_REFRESH_RETRY_INTERVAL.inWholeNanoseconds)
		}
	}

	private fun PlaybackReportSession.sharesSessionWith(
		replacementId: String?,
		replacementItem: BaseItemDto?,
		replacementLiveStreamId: String?,
	): Boolean = keepSessionOpenOnRetry(
		playSessionId, replacementId,
		sameLiveStream = item.id == replacementItem?.id && !liveStreamId.isNullOrBlank() && liveStreamId == replacementLiveStreamId,
	)

	private suspend fun controlsTimedCompletion(stream: PlayableMediaStream): Boolean = withContext(Dispatchers.Main.immediate) {
		manager.queue.entry.value?.mediaStream === stream &&
			manager.getService<QueueService>()?.controlsTimedCompletion() == true
	}

	private suspend fun stopReportedStream(stream: PlayableMediaStream, position: Duration?, failed: Boolean = state.playState.value == PlayState.ERROR) {
		val session = activeSession?.takeIf { it.stream === stream } ?: return
		sendStreamStop(session, failed = failed, position = position)
		if (activeSession === session) {
			activeSession = null
		}
	}

	private suspend fun sendStreamStop(
		session: PlaybackReportSession,
		failed: Boolean = state.playState.value == PlayState.ERROR,
		position: Duration? = null,
	) {
		if (lastStoppedStream === session.stream) return
		lastStoppedStream = session.stream
		val reporting = getPlaybackReportingState(
			item = session.item,
			conversionMethod = session.conversionMethod,
			streamStartedAt = session.streamStartedAt,
			playerPosition = position ?: session.lastPosition,
		)

		val error = reportError("stop") {
			api.sessionApi.reportPlaybackStopped(
				PlaybackStopInfo(
					itemId = session.item.id,
					item = reporting.item,
					playSessionId = session.playSessionId,
					mediaSourceId = session.mediaSourceId,
					liveStreamId = session.liveStreamId,
					playlistItemId = session.playlistItemId,
					positionTicks = reporting.positionTicks,
					failed = failed,
					nowPlayingQueue = session.queue,
				)
			)
		}
		if (error == null) Timber.i("Reported playback stopped for ${session.item.id} session ${session.playSessionId}")
	}
}

internal fun keepSessionOpenOnRetry(previousId: String, replacementId: String?, sameLiveStream: Boolean): Boolean =
	sameLiveStream || (previousId.isNotBlank() && previousId == replacementId)

internal fun List<PlayerTrack>.selectedJellyfinStreamIndex(fallback: Int?): Int? {
	val selected = firstOrNull(PlayerTrack::isSelected) ?: return fallback
	return selected.streamIndex
}
