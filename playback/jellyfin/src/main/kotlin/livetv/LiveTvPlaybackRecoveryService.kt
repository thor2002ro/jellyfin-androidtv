package org.jellyfin.playback.jellyfin.livetv

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import org.jellyfin.playback.core.backend.PlaybackError
import org.jellyfin.playback.core.backend.PlayerBackendEventListener
import org.jellyfin.playback.core.backend.matches
import org.jellyfin.playback.core.mediastream.PlayableMediaStream
import org.jellyfin.playback.core.mediastream.mediaStream
import org.jellyfin.playback.core.model.PlayState
import org.jellyfin.playback.core.plugin.PlayerService
import org.jellyfin.playback.core.queue.Queue
import org.jellyfin.playback.core.queue.QueueEntry
import org.jellyfin.playback.core.queue.metadata
import org.jellyfin.playback.core.queue.liveStreamTargetOffset
import org.jellyfin.playback.core.queue.queue
import org.jellyfin.playback.jellyfin.queue.baseItem
import org.jellyfin.playback.jellyfin.queue.forceTranscoding
import org.jellyfin.playback.jellyfin.queue.forceTranscodingRecoveryAttempts
import org.jellyfin.playback.jellyfin.recovery.doviTransformationFailureStatus
import org.jellyfin.playback.jellyfin.recovery.hasTranscodeFallback
import timber.log.Timber
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

class LiveTvPlaybackRecoveryService(
	private val liveTvPlaybackPolicy: LiveTvPlaybackPolicy,
	private val networkAvailable: () -> Boolean = { true },
) : PlayerService() {
	private var playbackErrorRecoveryJob: Job? = null
	private var streamEndRecoveryJob: Job? = null
	private var stalledBufferRecoveryJob: Job? = null
	private var lastPlaybackError: PlaybackError? = null
	private var doviTransformationErrorEntry: QueueEntry? = null

	override suspend fun onInitialize() {
		manager.addBackendEventListener(object : PlayerBackendEventListener() {
			override fun onPlayWhenReadyRequested(playWhenReady: Boolean) {
				if (!playWhenReady) {
					cancelPlaybackErrorRecovery()
					cancelStalledBufferRecovery()
					streamEndRecoveryJob?.cancel()
				} else when (state.playState.value) {
					PlayState.BUFFERING -> startStalledBufferRecovery()
					PlayState.ERROR -> startPlaybackErrorRecovery()
					else -> Unit
				}
			}
			override fun onPlaybackError(error: PlaybackError) {
				val entry = manager.queue.entry.value
				if (entry?.hasTranscodeFallback == true) {
					cancelPlaybackErrorRecovery()
					cancelStalledBufferRecovery()
					streamEndRecoveryJob?.cancel()
					return
				}
				if (shouldSuppressLiveTvGenericRecovery(error, entry)) {
					doviTransformationErrorEntry = entry
					lastPlaybackError = null
					return
				}
				if (error.origin?.matches(entry) != true) return
				if (doviTransformationErrorEntry !== entry) doviTransformationErrorEntry = null
				lastPlaybackError = error.takeIf { entry?.let(liveTvPlaybackPolicy::isLiveTv) == true }
			}

			override fun onMediaStreamEnd(mediaStream: PlayableMediaStream, position: kotlin.time.Duration) {
				startStreamEndRecovery(mediaStream)
			}
		})

		state.playState.onEach { playState ->
			when (playState) {
				PlayState.ERROR -> {
					cancelStalledBufferRecovery()
					startPlaybackErrorRecovery()
				}

				PlayState.BUFFERING -> {
					lastPlaybackError = null
					cancelPlaybackErrorRecovery()
					if (manager.queue.entry.value?.hasTranscodeFallback != true) startStalledBufferRecovery()
				}

				PlayState.PLAYING -> {
					if (manager.queue.entry.value?.hasTranscodeFallback != true) {
						doviTransformationErrorEntry = null
					}
					manager.queue.entry.value?.let { entry ->
						resetLiveTvRecoveryAttempts(entry, liveTvPlaybackPolicy)
					}
					lastPlaybackError = null
					cancelPlaybackErrorRecovery()
					cancelStalledBufferRecovery()
				}

				PlayState.PAUSED -> {
					if (manager.queue.entry.value?.hasTranscodeFallback != true) {
						doviTransformationErrorEntry = null
					}
					lastPlaybackError = null
					cancelPlaybackErrorRecovery()
					cancelStalledBufferRecovery()
				}

				PlayState.STOPPED -> {
					cancelStalledBufferRecovery()
					if (lastPlaybackError != null) {
						startPlaybackErrorRecovery()
					} else {
						cancelPlaybackErrorRecovery()
					}
				}
			}
		}.launchIn(coroutineScope)
	}

	private fun startPlaybackErrorRecovery() {
		if (!state.playWhenReady.value) return
		val currentEntry = manager.queue.entry.value
		if (currentEntry?.hasTranscodeFallback == true || doviTransformationErrorEntry === currentEntry) return
		if (playbackErrorRecoveryJob?.isActive == true) return
		streamEndRecoveryJob?.cancel()
		streamEndRecoveryJob = null

		playbackErrorRecoveryJob = coroutineScope.launch(Dispatchers.Main) {
			try {
				while (state.playState.value != PlayState.PLAYING && state.playState.value != PlayState.BUFFERING) {
					val entry = manager.queue.entry.value ?: return@launch
					if (entry.hasTranscodeFallback || !liveTvPlaybackPolicy.isLiveTv(entry)) return@launch

					delay(PLAYBACK_ERROR_RETRY_INTERVAL)

					if (state.playState.value == PlayState.PLAYING || state.playState.value == PlayState.BUFFERING) return@launch
					val delayedEntry = manager.queue.entry.value ?: return@launch
					if (
						delayedEntry !== entry ||
						delayedEntry.hasTranscodeFallback ||
						!liveTvPlaybackPolicy.isLiveTv(delayedEntry)
					) return@launch

					recoverPlaybackError(delayedEntry, lastPlaybackError)
				}
			} finally {
				if (playbackErrorRecoveryJob === coroutineContext[Job]) {
					playbackErrorRecoveryJob = null
				}
			}
		}
	}

	private suspend fun recoverPlaybackError(entry: QueueEntry, playbackError: PlaybackError?) {
		if (entry.hasTranscodeFallback) return
		if (playbackError?.recoverWithIncreasedLiveTvOffset == true) {
			val liveStreamTargetOffset = liveTvPlaybackPolicy.increaseLiveStreamTargetOffset(entry)
			reloadCurrentLiveTvStream(
				startMessage = "Reloading Live TV queue entry after ${playbackError.codeName}; target offset $liveStreamTargetOffset",
				successMessage = "Reloaded Live TV queue entry after ${playbackError.codeName}",
				failureMessage = "Unable to reload Live TV queue entry after ${playbackError.codeName}",
			)
			return
		}

		if (entry.forceTranscoding == true) {
			val attempts = entry.forceTranscodingRecoveryAttempts ?: 0
			if (attempts >= MAX_FORCE_TRANSCODING_RECOVERY_ATTEMPTS) {
				Timber.w("Live TV quality-forced transcoding recovery exhausted; retrying current transcode")
			} else {
				entry.forceTranscodingRecoveryAttempts = attempts + 1
			}

			reloadCurrentLiveTvStream(
				startMessage = "Reloading Live TV quality-forced transcode after playback error",
				successMessage = "Reloaded Live TV quality-forced transcode after playback error",
				failureMessage = "Unable to reload Live TV quality-forced transcode after playback error",
			)
			return
		}
		if (!liveTvPlaybackPolicy.isLiveTv(entry)) return

		reloadCurrentLiveTvStream(
			startMessage = "Reloading Live TV queue entry after playback error without changing playback method",
			successMessage = "Reloaded Live TV queue entry after playback error",
			failureMessage = "Unable to reload Live TV queue entry after playback error",
		)
	}

	private fun startStreamEndRecovery(ended: PlayableMediaStream) {
		if (!state.playWhenReady.value) return
		if (streamEndRecoveryJob?.isActive == true) return
		if (lastPlaybackError != null) return

		val entry = manager.queue.entry.value ?: return
		if (entry.hasTranscodeFallback || doviTransformationErrorEntry === entry) return
		if (!liveTvPlaybackPolicy.isLiveTv(entry)) return

		val entryIndex = manager.queue.entryIndex.value
		if (entryIndex == Queue.INDEX_NONE) return

		streamEndRecoveryJob = coroutineScope.launch(Dispatchers.Main) {
			try {
				while (true) {
					delay(PLAYBACK_ERROR_RETRY_INTERVAL)

					if (entry.hasTranscodeFallback) return@launch
					if (manager.queue.entries.value.getOrNull(entryIndex) !== entry) return@launch

					val currentEntry = manager.queue.entry.value
					if (currentEntry != null && currentEntry !== entry) return@launch

					if (!liveTvPlaybackPolicy.isLiveTv(entry)) return@launch
					if (manager.preparingEntry?.value === entry) continue
					if (!canRetryEndedStream(entry, ended, currentEntry, state.playState.value)) return@launch

					if (currentEntry == null) {
						// Reselecting a cached entry must resolve a fresh stream.
						if (entry.mediaStream === ended) entry.mediaStream = null
						Timber.i("Restarting Live TV queue entry after stream ended")
						manager.queue.setIndex(entryIndex)
					} else {
						// Reload resolves a new stream itself. Keep the current one until it succeeds.
						if (reloadCurrentLiveTvStream(
								startMessage = "Reloading Live TV queue entry after stream ended",
								successMessage = "Reloaded Live TV queue entry after stream ended",
								failureMessage = "Unable to reload Live TV queue entry after stream ended",
							)
						) return@launch
					}
				}
			} finally {
				if (streamEndRecoveryJob === coroutineContext[Job]) {
					streamEndRecoveryJob = null
				}
			}
		}
	}

	private fun startStalledBufferRecovery() {
		if (!state.playWhenReady.value) return
		if (stalledBufferRecoveryJob?.isActive == true) return
		if (!manager.backend.reportsBufferedPosition) {
			Timber.i("Skipping Live TV stalled-buffer recovery; backend does not report buffered position")
			return
		}

		val entry = manager.queue.entry.value ?: return
		if (entry.hasTranscodeFallback) return
		if (entry.mediaStream?.identifier == null) return
		if (!liveTvPlaybackPolicy.isLiveTv(entry)) return

		stalledBufferRecoveryJob = coroutineScope.launch(Dispatchers.Main) {
			try {
				var bufferedRecoveryAttempts = 0
				var streamIdentifier: String? = null
				var lastPosition = state.positionInfo.active
				var lastBuffer = state.positionInfo.buffer

				while (state.playState.value == PlayState.BUFFERING) {
					val currentEntry = manager.queue.entry.value
					if (currentEntry?.hasTranscodeFallback == true) return@launch
					val currentStreamIdentifier = currentEntry?.mediaStream?.identifier
					if (currentEntry?.let(liveTvPlaybackPolicy::isLiveTv) != true || currentStreamIdentifier == null) {
						return@launch
					}

					if (currentStreamIdentifier != streamIdentifier) {
						streamIdentifier = currentStreamIdentifier
						val positionInfo = state.positionInfo
						lastPosition = positionInfo.active
						lastBuffer = positionInfo.buffer
					}

					val recoveryPosition = state.positionInfo
					val recoveryInterval = if (recoveryPosition.active == Duration.ZERO && recoveryPosition.buffer == Duration.ZERO) {
						LIVE_TV_STARTUP_RECOVERY_INTERVAL
					} else {
						STALLED_BUFFER_RECOVERY_INTERVAL
					}
					delay(recoveryInterval)

					val delayedEntry = manager.queue.entry.value
					if (delayedEntry?.hasTranscodeFallback == true) return@launch
					val delayedStreamIdentifier = delayedEntry?.mediaStream?.identifier
					if (state.playState.value != PlayState.BUFFERING) return@launch
					if (delayedEntry?.let(liveTvPlaybackPolicy::isLiveTv) != true || delayedStreamIdentifier == null) return@launch

					if (delayedStreamIdentifier != streamIdentifier) {
						streamIdentifier = delayedStreamIdentifier
						val positionInfo = state.positionInfo
						lastPosition = positionInfo.active
						lastBuffer = positionInfo.buffer
						continue
					}

					val positionInfo = state.positionInfo
					if (positionInfo.active > lastPosition || positionInfo.buffer > lastBuffer) {
						bufferedRecoveryAttempts = 0
						lastPosition = positionInfo.active
						lastBuffer = positionInfo.buffer
						continue
					}

					val hasBufferedDataAhead = positionInfo.buffer > positionInfo.active
					if (!hasBufferedDataAhead) {
						val reloaded = reloadCurrentLiveTvStream(
							startMessage = "Live TV buffering stalled without incoming data at position ${positionInfo.active}; " +
								"reloading current stream without changing target offset",
							successMessage = "Reloaded Live TV queue entry after stalled connection",
							failureMessage = "Unable to reload Live TV queue entry after stalled connection; retrying",
						)
						if (reloaded) {
							val reloadedPositionInfo = state.positionInfo
							lastPosition = reloadedPositionInfo.active
							lastBuffer = reloadedPositionInfo.buffer
						}
						continue
					}

					val stalledDuration = recoveryInterval
					bufferedRecoveryAttempts += 1
					if (!shouldReloadBufferedLiveTvStall(bufferedRecoveryAttempts, BUFFERED_STALL_RECOVERY_ATTEMPTS_BEFORE_RELOAD)) {
						continue
					}

					val liveStreamTargetOffset = liveTvPlaybackPolicy.increaseLiveStreamTargetOffset(delayedEntry)
					val startMessage = "Live TV buffering stalled for $stalledDuration at position ${positionInfo.active} " +
						"with buffer ${positionInfo.buffer}; target offset $liveStreamTargetOffset; reloading current stream attempt " +
						"$bufferedRecoveryAttempts"
					val reloaded = reloadCurrentLiveTvStream(
						startMessage = startMessage,
						successMessage = "Reloaded Live TV queue entry after stalled buffering",
						failureMessage = "Unable to reload Live TV queue entry after stalled buffering",
					)
					if (!reloaded) continue

					val reloadedPositionInfo = state.positionInfo
					lastPosition = reloadedPositionInfo.active
					lastBuffer = reloadedPositionInfo.buffer
					bufferedRecoveryAttempts = 0
				}
			} finally {
				if (stalledBufferRecoveryJob === coroutineContext[Job]) {
					stalledBufferRecoveryJob = null
				}
			}
		}
	}

	private suspend fun reloadCurrentLiveTvStream(
		startMessage: String,
		successMessage: String,
		failureMessage: String,
	): Boolean {
		val entry = manager.queue.entry.value ?: return false
		if (entry.hasTranscodeFallback) return false
		if (!liveTvPlaybackPolicy.isLiveTv(entry)) return false
		if (!waitForNetworkAvailable(entry, startMessage) || entry.hasTranscodeFallback) return false

		val itemId = entry.metadata.mediaId
		Timber.i("Live TV recovery attempt itemId=%s reason=%s", itemId, startMessage)
		val reloaded = try {
			manager.reloadCurrentMediaStream(position = null, playWhenReady = true)
		} catch (error: CancellationException) {
			Timber.i("Live TV recovery canceled itemId=%s", itemId)
			throw error
		} catch (error: Exception) {
			Timber.w("Live TV recovery request threw itemId=%s cause=%s", itemId, error.javaClass.simpleName)
			throw error
		}
		if (reloaded) {
			// At this point the replacement has been submitted; the player may still be buffering.
			Timber.i("Live TV recovery result itemId=%s outcome=STREAM_REPLACED detail=%s", itemId, successMessage)
		} else {
			Timber.w("Live TV recovery result itemId=%s outcome=RELOAD_NOT_APPLIED detail=%s", itemId, failureMessage)
		}
		return reloaded
	}

	private suspend fun waitForNetworkAvailable(entry: QueueEntry, reason: String): Boolean {
		var logged = false
		while (!isNetworkAvailable()) {
			val currentEntry = manager.queue.entry.value
			if (
				currentEntry !== entry ||
				entry.hasTranscodeFallback ||
				!liveTvPlaybackPolicy.isLiveTv(currentEntry) ||
				state.playState.value == PlayState.STOPPED
			) {
				return false
			}

			if (!logged) {
				Timber.i("Live TV recovery waiting for network itemId=%s reason=%s", entry.metadata.mediaId, reason)
				logged = true
			}
			delay(PLAYBACK_ERROR_RETRY_INTERVAL)
		}

		return true
	}

	private fun isNetworkAvailable(): Boolean =
		runCatching(networkAvailable).getOrElse { error ->
			Timber.w(error, "Unable to read network state; assuming network is available")
			true
		}

	private fun cancelStalledBufferRecovery() {
		stalledBufferRecoveryJob?.cancel()
		stalledBufferRecoveryJob = null
	}

	private fun cancelPlaybackErrorRecovery() {
		playbackErrorRecoveryJob?.cancel()
		playbackErrorRecoveryJob = null
	}

	private companion object {
		private const val MAX_FORCE_TRANSCODING_RECOVERY_ATTEMPTS = 1
		private const val BUFFERED_STALL_RECOVERY_ATTEMPTS_BEFORE_RELOAD = 3
		private val PLAYBACK_ERROR_RETRY_INTERVAL = 3.seconds
		// Allow server-generated HLS to start before treating an empty buffer as a stalled connection.
		private val LIVE_TV_STARTUP_RECOVERY_INTERVAL = 30.seconds
		private val STALLED_BUFFER_RECOVERY_INTERVAL = 3.seconds
	}
}

internal fun canRetryEndedStream(
	entry: QueueEntry,
	ended: PlayableMediaStream,
	currentEntry: QueueEntry?,
	playState: PlayState,
): Boolean {
	val stream = entry.mediaStream
	if (stream != null && stream !== ended) return false
	return currentEntry == null || (currentEntry === entry && (playState == PlayState.STOPPED || playState == PlayState.ERROR))
}

internal fun shouldReloadBufferedLiveTvStall(
	bufferedRecoveryAttempts: Int,
	attemptsBeforeReload: Int,
) = bufferedRecoveryAttempts >= attemptsBeforeReload

internal fun shouldSuppressLiveTvGenericRecovery(error: PlaybackError, currentEntry: QueueEntry?): Boolean =
	doviTransformationFailureStatus(error.codeName) != null &&
		error.origin?.matches(currentEntry) == true

internal suspend fun cancelAndJoinLiveTvRecoveryJobs(jobs: Collection<Job>, currentJob: Job?) {
	jobs.distinct().forEach { job ->
		if (job !== currentJob) job.cancelAndJoin()
	}
}

internal fun resetLiveTvRecoveryAttempts(
	entry: QueueEntry,
	liveTvPlaybackPolicy: LiveTvPlaybackPolicy,
) {
	if (!liveTvPlaybackPolicy.isLiveTv(entry)) return

	entry.liveStreamTargetOffset = LiveTvPlaybackPolicy.INITIAL_LIVE_STREAM_TARGET_OFFSET
	entry.forceTranscodingRecoveryAttempts = null
}
