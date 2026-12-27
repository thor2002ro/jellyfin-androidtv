package org.jellyfin.playback.jellyfin.playsession

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.jellyfin.playback.core.mediastream.MediaConversionMethod
import org.jellyfin.playback.core.mediastream.MediaStreamContainer
import org.jellyfin.playback.core.mediastream.PlayableMediaStream
import org.jellyfin.playback.core.mediastream.mediaStream
import org.jellyfin.playback.core.model.PlayState
import org.jellyfin.playback.core.queue.QueueEntry
import org.jellyfin.playback.jellyfin.livetv.canRetryEndedStream
import org.jellyfin.playback.jellyfin.queue.liveStreamId
import org.jellyfin.playback.jellyfin.queue.mediaSourceId
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.BaseItemKind
import java.time.LocalDateTime
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

class PlaybackRetryTests : FunSpec({
	test("Live TV retry keeps the tuner open across playback session IDs") {
		keepSessionOpenOnRetry("old", "new", sameLiveStream = true) shouldBe true
	}

	test("late replacement events must not stop a reused session") {
		keepSessionOpenOnRetry("same", "same", sameLiveStream = false) shouldBe true
	}

	test("different sessions and missing IDs do not imply tuner reuse") {
		keepSessionOpenOnRetry("old", "new", sameLiveStream = false) shouldBe false
		keepSessionOpenOnRetry("", "", sameLiveStream = false) shouldBe false
		keepSessionOpenOnRetry("old", null, sameLiveStream = false) shouldBe false
	}

	test("delayed Live TV end recovery leaves an accepted replacement alone, even with a reused ID") {
		val entry = QueueEntry()
		val ended = retryStream(entry)
		entry.mediaStream = ended
		canRetryEndedStream(entry, ended, entry, PlayState.STOPPED) shouldBe true
		canRetryEndedStream(entry, ended, entry, PlayState.PAUSED) shouldBe false
		entry.mediaStream = ended.copy()
		for (state in PlayState.entries) {
			canRetryEndedStream(entry, ended, entry, state) shouldBe false
			canRetryEndedStream(entry, ended, null, state) shouldBe false
		}
	}

	test("stop waits for an in-flight report and precedes the next start") {
		coroutineScope {
			val reports = PlaybackReportQueue()
			val response = CompletableDeferred<Unit>()
			val events = mutableListOf<String>()
			launch(start = CoroutineStart.UNDISPATCHED) {
				reports.serialized {
					response.await()
					events.add("progress")
				}
			}
			val stop = reports.enqueueStop(this) { events.add("stop") }
			val next = launch(start = CoroutineStart.UNDISPATCHED) {
				reports.serialized { events.add("start") }
			}
			stop.isCompleted shouldBe false
			response.complete(Unit)
			next.join()
			events shouldBe listOf("progress", "stop", "start")
		}
	}

	test("an accepted replacement cannot change the prior session's source, tuner or position") {
		val entry = QueueEntry().apply {
			mediaSourceId = "source-a"
			liveStreamId = "tuner-a"
		}
		val session = PlaybackReportSession(retryStream(entry), retryItem(), emptyList(), 17.seconds)
		entry.mediaStream = retryStream(entry).copy(identifier = "replacement")
		entry.mediaSourceId = "source-b"
		entry.liveStreamId = "tuner-b"
		session.recordStart(true)
		session.mediaSourceId shouldBe "source-a"
		session.liveStreamId shouldBe "tuner-a"
		session.lastPosition shouldBe 17.seconds
	}

	test("a lost session re-registers after repeated failures or a missing session response") {
		val session = PlaybackReportSession(retryStream(QueueEntry()), retryItem(), emptyList(), 0.seconds)
		session.recordStart(true)
		session.recordUpdate(progressSent = false, sessionMissing = false)
		session.registered shouldBe true
		session.recordUpdate(progressSent = true, sessionMissing = false)
		session.recordUpdate(progressSent = false, sessionMissing = false)
		session.registered shouldBe true
		session.recordUpdate(progressSent = false, sessionMissing = false)
		session.registered shouldBe false
		session.recordStart(false)
		session.registered shouldBe false
		session.recordStart(true)
		session.recordUpdate(progressSent = true, sessionMissing = true)
		session.registered shouldBe false
	}

	test("delayed Live TV start and re-registration preserve the program clock") {
		val now = LocalDateTime.of(2026, 1, 1, 12, 0)
		val item = retryItem().copy(startDate = now.minusMinutes(1))
		for (method in listOf(MediaConversionMethod.Remux, MediaConversionMethod.Transcode)) {
			val stream = retryStream(QueueEntry()).copy(conversionMethod = method)
			val session = PlaybackReportSession(stream, item, emptyList(), 7.seconds, now)
			session.recordStart(false)
			session.lastPosition = 10.seconds
			session.recordStart(true)
			item.getReportingPosition(method, session.lastPosition, session.streamStartedAt, now.plusSeconds(3)) shouldBe 63.seconds
		}
	}
})

private fun retryItem() = BaseItemDto(id = UUID.randomUUID(), type = BaseItemKind.TV_CHANNEL)

private fun retryStream(entry: QueueEntry) = PlayableMediaStream(
	identifier = "session",
	conversionMethod = MediaConversionMethod.None,
	container = MediaStreamContainer("ts"),
	tracks = emptyList(),
	queueEntry = entry,
	url = "https://example.test/live.ts",
)
