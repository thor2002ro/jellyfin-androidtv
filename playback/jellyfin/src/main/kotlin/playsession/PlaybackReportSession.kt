package org.jellyfin.playback.jellyfin.playsession

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.jellyfin.playback.core.mediastream.PlayableMediaStream
import org.jellyfin.playback.jellyfin.queue.liveStreamId
import org.jellyfin.playback.jellyfin.queue.mediaSourceId
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.QueueItem
import java.time.LocalDateTime
import kotlin.time.Duration

// Explicit stops are requested synchronously just before the UI clears the queue.
// Join the same FIFO as start/progress before returning to the caller.
internal class PlaybackReportQueue {
	private val mutex = Mutex()

	suspend fun serialized(block: suspend () -> Unit) = mutex.withLock { block() }

	fun enqueueStop(scope: CoroutineScope, block: suspend () -> Unit) =
		scope.launch(start = CoroutineStart.UNDISPATCHED) {
			serialized { withContext(Dispatchers.Default) { block() } }
		}
}

internal class PlaybackReportSession(
	val stream: PlayableMediaStream,
	val item: BaseItemDto,
	val queue: List<QueueItem>,
	position: Duration,
	now: LocalDateTime = LocalDateTime.now(),
) {
	// The resolver mutates the same QueueEntry when a retry is accepted.
	val playSessionId = stream.identifier
	val mediaSourceId = stream.queueEntry.mediaSourceId
	val liveStreamId = stream.queueEntry.liveStreamId
	val playlistItemId = item.playlistItemId
	val conversionMethod = stream.conversionMethod
	val streamStartedAt = now.minusNanos(position.coerceAtLeast(Duration.ZERO).inWholeNanoseconds)
	var lastPosition = position
	var registered = false
		private set
	private var failedUpdates = 0

	fun recordStart(success: Boolean) {
		registered = success
		failedUpdates = 0
	}

	fun recordUpdate(progressSent: Boolean, sessionMissing: Boolean) {
		// A temporary transport failure shouldn't duplicate starts. A missing session
		// or repeated progress failures require a new start on the next active tick.
		failedUpdates = if (progressSent) 0 else failedUpdates + 1
		if (sessionMissing || failedUpdates >= 2) registered = false
	}
}
