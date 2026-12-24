package org.jellyfin.playback.media3.exoplayer

import android.content.Context
import android.graphics.Color
import android.media.MediaCodecList
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.core.net.toUri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Timeline
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.decoder.ffmpeg.ExperimentalFfmpegVideoRenderer
import androidx.media3.decoder.ffmpeg.FfmpegAudioRenderer
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.ExoPlaybackException
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.RendererCapabilities
import androidx.media3.exoplayer.RenderersFactory
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioCapabilities
import androidx.media3.exoplayer.audio.AudioCapabilitiesReceiver
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.MediaCodecAudioRenderer
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.hls.DefaultHlsExtractorFactory
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import androidx.media3.exoplayer.util.EventLogger
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.SubtitleView
import io.github.peerless2012.ass.media.AssHandler
import io.github.peerless2012.ass.media.AssHandlerConfig
import io.github.peerless2012.ass.media.AssPerformanceStats
import io.github.peerless2012.ass.media.AssPerformanceStatsCollector
import io.github.peerless2012.ass.media.factory.AssRenderersFactory
import io.github.peerless2012.ass.media.kt.withAssMkvSupport
import io.github.peerless2012.ass.media.parser.AssSubtitleParserFactory
import io.github.peerless2012.ass.media.type.AssRenderType
import io.github.peerless2012.ass.media.widget.AssSubtitleView
import io.github.thor2002ro.libdovi.DoviException
import io.github.thor2002ro.libdovi.DoviTransformSessionState
import io.github.thor2002ro.libdovi.DoviTransformStrategy
import org.jellyfin.playback.core.PlaybackBufferOptions
import org.jellyfin.playback.core.playbackCacheCeiling
import org.jellyfin.playback.core.backend.BasePlayerBackend
import org.jellyfin.playback.core.backend.HARDWARE_VIDEO_DECODER_ERROR_CODE
import org.jellyfin.playback.core.backend.PlaybackError
import org.jellyfin.playback.core.backend.PlaybackErrorOrigin
import org.jellyfin.playback.core.backend.activate
import org.jellyfin.playback.core.backend.PlayerTrack
import org.jellyfin.playback.core.backend.TrackSelectionBackend
import org.jellyfin.playback.core.backend.TrackType
import org.jellyfin.playback.core.backend.VideoDecoderOption
import org.jellyfin.playback.core.font.SubtitleFontProvider
import org.jellyfin.playback.core.mediastream.ExternalSubtitle
import org.jellyfin.playback.core.mediastream.MediaConversionMethod
import org.jellyfin.playback.core.mediastream.MediaStream
import org.jellyfin.playback.core.mediastream.PlayableMediaStream
import org.jellyfin.playback.core.mediastream.MediaStreamAudioTrack
import org.jellyfin.playback.core.mediastream.MediaStreamTrack
import org.jellyfin.playback.core.mediastream.MediaStreamSubtitleTrack
import org.jellyfin.playback.core.mediastream.MediaStreamVideoTrack
import org.jellyfin.playback.core.mediastream.allowsLocalSubtitleDisable
import org.jellyfin.playback.core.mediastream.allowsLocalTrackSelection
import org.jellyfin.playback.core.mediastream.mediaStream
import org.jellyfin.playback.core.mediastream.startPosition
import org.jellyfin.playback.core.mediastream.totalBitrate
import org.jellyfin.playback.core.mediastream.mediatype.MediaType
import org.jellyfin.playback.core.mediastream.mediatype.mediaType
import org.jellyfin.playback.core.mediastream.normalizationGain
import org.jellyfin.playback.core.model.PlaybackFrameStats
import org.jellyfin.playback.core.model.PlaybackDoviTransformStats
import org.jellyfin.playback.core.model.PlaybackDoviTransformProcessor
import org.jellyfin.playback.core.model.formatBufferBytes
import org.jellyfin.playback.core.model.PlaybackLibassStats
import org.jellyfin.playback.core.model.PlayState
import org.jellyfin.playback.core.model.PositionInfo
import org.jellyfin.playback.core.model.VideoGeometry
import org.jellyfin.playback.core.queue.QueueEntry
import org.jellyfin.playback.core.queue.liveStreamTargetOffset
import org.jellyfin.playback.core.queue.metadata
import org.jellyfin.playback.core.support.PlaySupportReport
import org.jellyfin.playback.core.timedevent.TimedEvent
import org.jellyfin.playback.core.ui.PlayerSubtitleStyle
import org.jellyfin.playback.core.ui.PlayerSubtitleView
import org.jellyfin.playback.core.ui.PlayerSurfaceView
import org.jellyfin.playback.media3.exoplayer.subtitle.SubtitleTimingOffsetRenderersFactory
import org.jellyfin.playback.media3.exoplayer.subtitle.SubtitleTimingOffsetState
import org.jellyfin.playback.media3.exoplayer.subtitle.SubtitleTimingRendererInvalidator
import org.jellyfin.playback.media3.exoplayer.subtitle.isSubtitleTimingAdjustmentSupported
import org.jellyfin.playback.media3.exoplayer.support.getPlaySupportReport
import org.jellyfin.playback.media3.exoplayer.support.toFormats
import org.jellyfin.playback.exoplayer.dovi.DoviExtractorsFactory
import org.jellyfin.playback.exoplayer.dovi.DoviHlsExtractorFactory
import org.jellyfin.playback.exoplayer.dovi.HlsVideoCopyPlaylistParserFactory
import org.jellyfin.playback.exoplayer.dovi.DoviMediaSourceFactory
import org.jellyfin.playback.exoplayer.dovi.DoviSampleTransformationException
import org.jellyfin.playback.exoplayer.dovi.DoviTransformContext
import org.jellyfin.playback.dovi.DOVI_VIDEO_DECODER_ERROR_CODE
import org.jellyfin.playback.dovi.DoviDecision
import org.jellyfin.playback.dovi.DoviRoute
import org.jellyfin.playback.dovi.doviDecision
import org.jellyfin.playback.dovi.DoviSourceLayer
import org.jellyfin.playback.dovi.DoviSourceProfile
import org.jellyfin.playback.dovi.requiresHardwareVideoDecoder
import org.jellyfin.playback.dovi.toPlaybackDoviTransformStats
import timber.log.Timber
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit

enum class VideoDecoder {
	HARDWARE,
	SOFTWARE,
	FFMPEG,
}

internal fun media3TransformStrategy(decision: DoviDecision): DoviTransformStrategy =
	(decision.route as? DoviRoute.SourceBase)?.strategy ?: DoviTransformStrategy.LIBDOVI

internal fun forcedVideoDecoderFallbacks(
	selected: VideoDecoder,
	previous: VideoDecoder?,
) = listOfNotNull(previous, VideoDecoder.SOFTWARE, VideoDecoder.FFMPEG, VideoDecoder.HARDWARE)
	.filter { decoder -> decoder != selected }
	.distinct()

internal fun VideoDecoder?.prefersFfmpeg(defaultPreference: Boolean) =
	this?.let { decoder -> decoder == VideoDecoder.FFMPEG } ?: defaultPreference

internal fun VideoDecoder.forDoviPlayback(hasDoviDecision: Boolean): VideoDecoder =
	if (hasDoviDecision) VideoDecoder.HARDWARE else this

internal fun shouldRecoverDoviBeforeDecoderFallback(
	hasDoviDecision: Boolean,
	nextDecoder: VideoDecoder,
): Boolean = hasDoviDecision && nextDecoder != VideoDecoder.HARDWARE

internal fun shouldPreferFfmpeg(
	globalPreference: Boolean,
	liveTvPreference: Boolean,
	isLiveTv: Boolean,
) = globalPreference || (isLiveTv && liveTvPreference)

internal data class FfmpegRendererPreferences(
	val audio: Boolean,
	val video: Boolean,
)

internal fun rendererPreferencesChanged(
	applied: FfmpegRendererPreferences?,
	desired: FfmpegRendererPreferences,
) = applied != desired

internal fun VideoDecoder?.effectiveVideoDecoder(
	stage: VideoDecoder,
	preferFfmpeg: Boolean,
	decoderName: String?,
	fallback: VideoDecoder? = null,
): VideoDecoder = fallback ?: this ?: when {
	decoderName?.startsWith("ffmpeg", ignoreCase = true) == true -> VideoDecoder.FFMPEG
	decoderName != null -> stage
	preferFfmpeg -> VideoDecoder.FFMPEG
	else -> stage
}

internal fun shouldStartLivePlayback(
	isReady: Boolean,
	bufferedDurationMs: Long,
	targetBufferDurationMs: Long,
	timedOut: Boolean,
) = timedOut || (isReady && bufferedDurationMs >= targetBufferDurationMs)

internal fun hasDecoderStalled(
	queuedInputBufferCount: Int,
	renderedOutputBufferCount: Int,
	currentQueuedInputBufferCount: Int,
	currentRenderedOutputBufferCount: Int,
) = currentQueuedInputBufferCount > queuedInputBufferCount &&
	currentRenderedOutputBufferCount <= renderedOutputBufferCount

internal fun shouldWatchVideoDecoderStall(playWhenReady: Boolean, playbackState: Int) =
	playWhenReady && playbackState == Player.STATE_READY

internal fun shouldWatchAudioDecoderStall(
	playWhenReady: Boolean,
	playbackState: Int,
	decoderName: String?,
	isLoading: Boolean,
) = playWhenReady && (playbackState == Player.STATE_READY || playbackState == Player.STATE_BUFFERING) &&
	decoderName?.startsWith("ffmpeg", ignoreCase = true) == false &&
	!isLoading

internal fun hasAudioDecoderStalled(
	queuedInputBufferCount: Int,
	renderedOutputBufferCount: Int,
	sinkBufferAttempted: Boolean,
	currentQueuedInputBufferCount: Int,
	currentRenderedOutputBufferCount: Int,
) = hasDecoderStalled(
	queuedInputBufferCount,
	renderedOutputBufferCount,
	currentQueuedInputBufferCount,
	currentRenderedOutputBufferCount,
) && !sinkBufferAttempted

internal class AudioDecoderStallObservation {
	private sealed interface State
	private data object Idle : State
	private class Armed : State
	private data object SinkBufferAttempted : State

	private val state = AtomicReference<State>(Idle)

	fun arm() {
		state.set(Armed())
	}

	fun cancel() {
		state.set(Idle)
	}

	fun onSinkBufferAttempt() {
		val armed = state.get() as? Armed ?: return
		state.compareAndSet(armed, SinkBufferAttempted)
	}

	fun expireWithSinkBufferAttempted() = state.getAndSet(Idle) === SinkBufferAttempted
}

internal fun targetLiveTvBufferDuration(
	liveStreamOffset: Duration?,
	configuredOffset: Duration?,
	initialLiveStreamOffset: Duration = 5.seconds,
): Duration? {
	if (liveStreamOffset == null) return null
	if (configuredOffset != null) return maxOf(liveStreamOffset, configuredOffset)
	return liveStreamOffset.takeIf { it > initialLiveStreamOffset }
}

internal fun isAmlogicDevice(fields: Iterable<String?> = amlogicDeviceFields()) =
	fields.any { field -> field?.contains("amlogic", ignoreCase = true) == true }

@UnstableApi
internal fun liveTvTsExtractorFlags(
	isAmlogic: Boolean,
	hardwareVideoDecoding: Boolean,
	container: String?,
	videoCodecs: Iterable<String>,
) = when {
	!isAmlogic -> DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES
	!hardwareVideoDecoding -> 0
	isH264TransportStream(container, videoCodecs) -> DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS
	else -> 0
}

internal fun shouldRecreateLiveTvMediaSource(
	appliedTsExtractorFlags: Int?,
	nextDecoder: VideoDecoder,
) = nextDecoder != VideoDecoder.HARDWARE &&
	(appliedTsExtractorFlags ?: 0) and DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS != 0

private fun amlogicDeviceFields() = buildList {
	add(Build.MANUFACTURER)
	add(Build.BRAND)
	add(Build.HARDWARE)
	add(Build.BOARD)
	add(Build.PRODUCT)
	add(Build.DEVICE)
	if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Build.SOC_MODEL)
	addAll(codecNames())
}

private fun codecNames() = runCatching {
	MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.map { it.name }
}.getOrDefault(emptyList())

private fun isH264TransportStream(container: String?, videoCodecs: Iterable<String>) =
	container.tokens().any { it in transportStreamContainers } &&
		videoCodecs.any(::isH264Codec)

private val transportStreamContainers = setOf("ts", "mpegts", "mpeg-ts", "mpeg_ts", "mpegtsraw")

private fun String?.tokens() = this
	?.lowercase()
	?.split(',', '|', ';', ' ')
	?.map(String::trim)
	?.filter(String::isNotEmpty)
	.orEmpty()

private fun isH264Codec(codec: String) = codec.lowercase().let { value ->
	value.contains("h264") || value.contains("avc")
}

internal fun canPreloadNextItem(libassEnabled: Boolean) = !libassEnabled

internal fun canMeasureLibassPerformance(libassEnabled: Boolean, renderType: AssRenderType) =
	libassEnabled && renderType != AssRenderType.CUES

internal fun PlayableMediaStream.initialLocalSubtitleStreamIndex(): Int? =
	selectedSubtitleStreamIndex?.takeIf { streamIndex ->
		if (streamIndex < 0) {
			allowsLocalSubtitleDisable()
		} else {
			subtitleTrack(streamIndex)
				?.let { track -> allowsLocalTrackSelection(TrackType.SUBTITLE, track) } == true
		}
	}

private fun PlayableMediaStream.subtitleTrack(streamIndex: Int) = tracks
	.filterIsInstance<MediaStreamSubtitleTrack>()
	.firstOrNull { track -> track.index == streamIndex }

internal fun Throwable.doviTransformationPlaybackErrorCode(): String? {
	var current: Throwable? = this
	val visited = mutableSetOf<Throwable>()
	while (current != null && visited.add(current)) {
		when (current) {
			is DoviException -> return "DOVI_TRANSFORMATION_FAILED_${current.status.name}"
			is DoviSampleTransformationException -> return "DOVI_TRANSFORMATION_FAILED_${current.status.name}"
		}
		current = current.cause
	}
	return null
}

internal fun doviVideoDecoderPlaybackErrorCode(
	errorCode: Int,
	isVideoRendererError: Boolean,
	hasDoviDecision: Boolean,
): String? {
	if (!isVideoRendererError || !hasDoviDecision) return null
	return when (errorCode) {
		PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
		PlaybackException.ERROR_CODE_DECODING_FAILED,
		PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
		PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
		-> DOVI_VIDEO_DECODER_ERROR_CODE
		else -> null
	}
}

internal fun shouldFallbackToFfmpegAudio(
	errorCode: Int,
	isMediaCodecAudioRenderer: Boolean,
	isFfmpegFormatSupported: Boolean,
	fallbackAttempted: Boolean,
): Boolean {
	if (!isMediaCodecAudioRenderer || !isFfmpegFormatSupported || fallbackAttempted) return false
	return errorCode in setOf(
		PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
		PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
		PlaybackException.ERROR_CODE_DECODING_FAILED,
		PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
		PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
		PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED,
	)
}

internal class AudioDecoderFallbackController(
	private val setRendererDisabled: (rendererIndex: Int, disabled: Boolean) -> Unit,
	private val prepare: () -> Unit,
) {
	private var disabledRendererIndex: Int? = null

	fun tryFallback(
		errorCode: Int,
		rendererIndex: Int,
		isMediaCodecAudioRenderer: Boolean,
		isFfmpegFormatSupported: Boolean,
		onFallback: () -> Unit = {},
	): Boolean {
		if (!shouldFallbackToFfmpegAudio(
				errorCode = errorCode,
				isMediaCodecAudioRenderer = isMediaCodecAudioRenderer,
				isFfmpegFormatSupported = isFfmpegFormatSupported,
				fallbackAttempted = disabledRendererIndex != null,
			)
		) return false
		return performFallback(rendererIndex, onFallback)
	}

	fun tryFallbackAfterStall(
		rendererIndex: Int,
		isMediaCodecAudioRenderer: Boolean,
		isFfmpegFormatSupported: Boolean,
		decoderStalled: Boolean,
		onFallback: () -> Unit = {},
	): Boolean {
		if (!isMediaCodecAudioRenderer || !isFfmpegFormatSupported || !decoderStalled || disabledRendererIndex != null) return false
		return performFallback(rendererIndex, onFallback)
	}

	private fun performFallback(rendererIndex: Int, onFallback: () -> Unit): Boolean {
		disabledRendererIndex = rendererIndex
		onFallback()
		setRendererDisabled(rendererIndex, true)
		prepare()
		return true
	}

	fun reset() {
		disabledRendererIndex?.let { rendererIndex -> setRendererDisabled(rendererIndex, false) }
		disabledRendererIndex = null
	}

	fun clear() {
		disabledRendererIndex = null
	}
}

internal data class PlaybackMediaItemTag(
	val queueEntry: QueueEntry,
	val errorOrigin: PlaybackErrorOrigin?,
	val doviTransformStats: DoviTransformStatsHolder = DoviTransformStatsHolder(),
	val doviTransformState: DoviTransformSessionState = DoviTransformSessionState(),
)

internal class DoviTransformStatsHolder {
	private val observation = AtomicReference<PlaybackDoviTransformStats?>(null)
	private val processor = AtomicReference(PlaybackDoviTransformProcessor.LIBDOVI)

	fun record(value: PlaybackDoviTransformStats) {
		observation.compareAndSet(null, value)
	}

	fun recordProcessor(value: PlaybackDoviTransformProcessor) {
		processor.set(value)
	}

	fun get(): PlaybackDoviTransformStats? = observation.get()?.copy(processor = processor.get())
}

internal val MediaItem.playbackMediaItemTag: PlaybackMediaItemTag?
	get() = localConfiguration?.tag as? PlaybackMediaItemTag

internal val MediaItem.queueEntryTag: QueueEntry?
	get() = playbackMediaItemTag?.queueEntry

internal val MediaItem.errorOriginTag: PlaybackErrorOrigin?
	get() = playbackMediaItemTag?.errorOrigin

internal val MediaItem.doviTransformStatsTag: PlaybackDoviTransformStats?
	get() = playbackMediaItemTag?.doviTransformStats?.get()

private val currentDeviceIsAmlogic by lazy { isAmlogicDevice() }

@OptIn(UnstableApi::class)
class ExoPlayerBackend(
	private val context: Context,
	private val exoPlayerOptions: ExoPlayerOptions,
) : BasePlayerBackend(), TrackSelectionBackend {
	override val supportsInteractiveScrubbing = true

	companion object {
		const val TS_SEARCH_BYTES = 3 * TsExtractor.DEFAULT_TIMESTAMP_SEARCH_BYTES
		const val MEDIA_ITEM_COUNT_MAX = 10
		private const val INITIAL_TRACK_SELECTION_RETRY_LIMIT = 8
		private const val INITIAL_TRACK_SELECTION_RETRY_DELAY_MS = 250L
		private const val LIVE_START_CHECK_INTERVAL_MS = 250L
		private const val LIVE_START_TIMEOUT_MS = 15_000L
		private const val VIDEO_FIRST_FRAME_TIMEOUT_MS = 5_000L
		private const val VIDEO_DECODER_STALL_TIMEOUT_MS = 15_000L
		private const val AUDIO_DECODER_STALL_TIMEOUT_MS = 3_000L
		private const val HARDWARE_VIDEO_DECODER_RETRY_LIMIT = 3

		private fun QueueEntry.liveTvTsExtractorFlags(hardwareVideoDecoding: Boolean): Int {
			val stream = mediaStream ?: return if (currentDeviceIsAmlogic || !hardwareVideoDecoding) 0 else
				DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES

			return liveTvTsExtractorFlags(
				isAmlogic = currentDeviceIsAmlogic,
				hardwareVideoDecoding = hardwareVideoDecoding,
				container = stream.container.format,
				videoCodecs = stream.tracks.filterIsInstance<MediaStreamVideoTrack>().map { track -> track.codec },
			)
		}

		private fun formatTsExtractorFlags(flags: Int): String {
			if (flags == 0) return "none (0)"
			val names = buildList {
				if (flags and DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES != 0) add("ALLOW_NON_IDR_KEYFRAMES")
				if (flags and DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS != 0) add("DETECT_ACCESS_UNITS")
			}
			return "${names.joinToString("|")} ($flags)"
		}

		private fun Player.playbackStateName(): String = when (playbackState) {
			Player.STATE_IDLE -> "IDLE"
			Player.STATE_BUFFERING -> "BUFFERING"
			Player.STATE_READY -> "READY"
			Player.STATE_ENDED -> "ENDED"
			else -> playbackState.toString()
		}

		private fun PlaybackException.canRecoverLiveTvWithIncreasedOffset(): Boolean = when (errorCode) {
			PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW,
			PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
			PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
			PlaybackException.ERROR_CODE_DECODING_FAILED -> true

			else -> false
		}
	}

	private var currentStream: PlayableMediaStream? = null
	private var playerSurfaceView: PlayerSurfaceView? = null
	private var subtitleSurfaceView: PlayerSubtitleView? = null
	private var subtitleView: SubtitleView? = null
	private val audioPipeline = ExoPlayerAudioPipeline()
	private var audioOutputFormat: Format? = null
	private var audioOutputIsLocalConversion = false
	private var rejectedPassthroughMediaId: String? = null

	@Volatile
	private var rejectedPassthroughMimeTypes: Set<String> = emptySet()

	private fun isAudioPassthroughEnabled(mimeType: String): Boolean =
		mimeType !in rejectedPassthroughMimeTypes && exoPlayerOptions.isAudioPassthroughEnabled(mimeType)
	private var audioOutputGeneration = 0L

	private fun updateSurroundVolumeBoost() {
		audioPipeline.surroundGain = org.jellyfin.playback.core.surroundVolumeBoost(
			exoPlayerOptions.surroundVolumeBoost(),
			audioInputFormat?.channelCount?.takeIf { it > 0 } ?: audioOutputFormat?.channelCount,
			currentStream != null && audioOutputFormat?.sampleMimeType == MimeTypes.AUDIO_RAW &&
				exoPlayer.playbackState != Player.STATE_IDLE && exoPlayer.playbackState != Player.STATE_ENDED,
		)
	}

	private fun onAudioOutputFormat(format: Format?, localConversion: Boolean, generation: Long) {
		audioOutputHandler.post {
			if (released || generation != audioOutputGeneration) return@post
			audioOutputFormat = format
			audioOutputIsLocalConversion = localConversion
			updateSurroundVolumeBoost()
		}
	}
	private val audioAttributeState = AudioAttributeState()
	private val timedEventState = TimedEventState()
	private var lastKnownDuration: Duration? = null
	private val subtitleTimingOffsetState = SubtitleTimingOffsetState()
	private val subtitleTimingRendererInvalidator by lazy {
		SubtitleTimingRendererInvalidator(
			state = subtitleTimingOffsetState,
			playerProvider = { if (exoPlayerDelegate.isInitialized()) exoPlayer else null },
			refreshSupported = {
				exoPlayerDelegate.isInitialized() && canAdjustSubtitleTiming(exoPlayer.currentTracks)
			},
		)
	}
	private val startHandler = Handler(Looper.getMainLooper())
	private val audioOutputHandler = Handler(Looper.getMainLooper())
	private val initialTrackSelectionHandler = Handler(Looper.getMainLooper())
	private val videoFirstFrameHandler = Handler(Looper.getMainLooper())
	private val videoBufferingHandler = Handler(Looper.getMainLooper())
	private val videoRendererSwitchHandler = Handler(Looper.getMainLooper())
	private val audioDecoderStallHandler = Handler(Looper.getMainLooper())
	private var pendingLiveStartStream: PlayableMediaStream? = null
	private var pendingInitialTrackSelection: PendingInitialTrackSelection? = null
	private var pendingInitialTrackSelectionRetryCount = 0
	private var videoDecoderName: String? = null
	private var videoDecoderType: String? = null
	private var videoInputFormat: Format? = null
	private var videoDecoderCounters: DecoderCounters? = null
	private var hasRenderedFirstVideoFrame = false
	private var videoDecoderStage = VideoDecoder.HARDWARE
	private var hardwareVideoDecoderRetryCount = 0
	private var disabledHardwareVideoRendererIndex: Int? = null
	private val pendingForcedVideoDecoderFallbacks = ArrayDeque<VideoDecoder>()
	private var forcedVideoDecoderFallback: VideoDecoder? = null
	private var bufferOptions = PlaybackBufferOptions(
		minBufferDuration = exoPlayerOptions.minBufferDuration,
		maxBufferDuration = exoPlayerOptions.maxBufferDuration,
		bufferForPlaybackDuration = exoPlayerOptions.bufferForPlaybackDuration,
		bufferForPlaybackAfterRebufferDuration = exoPlayerOptions.bufferForPlaybackAfterRebufferDuration,
		liveTvBufferDuration = exoPlayerOptions.liveTvBufferDuration,
	)
	private val liveTvBufferDuration: Duration?
		get() = bufferOptions.liveTvBufferDuration
	var forcedVideoDecoder: VideoDecoder? = null
		private set
	private val activeForcedVideoDecoder: VideoDecoder?
		get() = forcedVideoDecoderFallback ?: forcedVideoDecoder
	private val hasActiveDoviDecision: Boolean
		get() = currentStream?.queueEntry?.doviDecision?.requiresHardwareVideoDecoder == true
	val activeVideoDecoder: VideoDecoder
		get() = forcedVideoDecoder
			.effectiveVideoDecoder(
				stage = videoDecoderStage,
				preferFfmpeg = preferFfmpegVideo(),
				decoderName = videoDecoderName,
				fallback = forcedVideoDecoderFallback,
			)
			.forDoviPlayback(hasActiveDoviDecision)
	override val videoDecoderOptions = VideoDecoder.entries.map { decoder ->
		VideoDecoderOption(
			id = decoder.name,
			label = when (decoder) {
				VideoDecoder.HARDWARE -> "HW"
				VideoDecoder.SOFTWARE -> "SW"
				VideoDecoder.FFMPEG -> "FFmpeg"
			},
		)
	}
	override val selectedVideoDecoderOption: VideoDecoderOption
		get() = requireNotNull(activeVideoDecoder.toOption())
	override val forcedVideoDecoderOption: VideoDecoderOption?
		get() = forcedVideoDecoder?.toOption()
	private var audioDecoderName: String? = null
	private var audioDecoderType: String? = null
	private var audioDecoderCounters: DecoderCounters? = null
	private var audioInputFormat: Format? = null
	private val audioDecoderStallObservation = AudioDecoderStallObservation()
	private var ffmpegAudioRenderer: FfmpegAudioRenderer? = null
	private val audioDecoderFallback = AudioDecoderFallbackController(
		setRendererDisabled = { rendererIndex, disabled ->
			trackSelector.setParameters(
				trackSelector.buildUponParameters().setRendererDisabled(rendererIndex, disabled)
			)
		},
		prepare = { exoPlayer.prepare() },
	)
	private var audioPassthroughSupported: Boolean? = null
	private var audioPassthroughSupportDirty = true
	private var audioCapabilities: AudioCapabilities? = null
	private var audioCapabilitiesReceiverRegistered = false
	private var audioCapabilitiesReceiverFailed = false
	private var reportedPlayState: PlayState? = null
	private var stopping = false
	private var reportedEndedStream: PlayableMediaStream? = null
	private var rendererPreferencesDirty = false
	private var loadControlDirty = false
	private var appliedTargetBufferBytes: Int? = null
	private var bufferAllocator: DefaultAllocator? = null
	private var estimatedBandwidthBytesPerSecond: Long? = null
	private var appliedRendererPreferences: FfmpegRendererPreferences? = null
	private var released = false
	private lateinit var mediaSourceFactory: MediaSource.Factory
	private val mediaSourceTsExtractorFlags = mutableMapOf<String, Int>()
	private val audioCapabilitiesReceiver by lazy {
		AudioCapabilitiesReceiver(
			context,
			AudioCapabilitiesReceiver.Listener { capabilities ->
				audioCapabilities = capabilities
				refreshAudioPassthroughSupport(
					capabilities = capabilities,
					allowReceiverRegistration = false,
				)
			},
			audioAttributeState.audioAttributes ?: AudioAttributes.DEFAULT,
			null,
		)
	}

	private fun currentMediaItemMatchesCurrentStream(): Boolean {
		val mediaId = currentStream?.hashCode()?.toString() ?: return false
		return exoPlayer.currentMediaItem?.mediaId == mediaId
	}

	private fun getSafePositionInfo(): PositionInfo {
		val activePositionMs = exoPlayer.currentPosition
		val bufferedPositionMs = exoPlayer.bufferedPosition
		val mediaItemMatchesCurrentStream = currentMediaItemMatchesCurrentStream()
		val duration = if (mediaItemMatchesCurrentStream) lastKnownDuration ?: Duration.ZERO else Duration.ZERO
		val safeBufferedPositionMs = when {
			!mediaItemMatchesCurrentStream -> activePositionMs
			bufferedPositionMs < activePositionMs -> activePositionMs
			duration > Duration.ZERO && bufferedPositionMs > duration.inWholeMilliseconds -> duration.inWholeMilliseconds
			else -> bufferedPositionMs
		}

		return PositionInfo(
			active = activePositionMs.milliseconds,
			buffer = safeBufferedPositionMs.milliseconds,
			duration = duration,
			isSeekable = mediaItemMatchesCurrentStream && exoPlayer.isCurrentMediaItemSeekable,
			liveOffset = exoPlayer.currentLiveOffset.takeIf {
				mediaItemMatchesCurrentStream && exoPlayer.isCurrentMediaItemLive && it != C.TIME_UNSET && it >= 0
			}?.milliseconds,
		)
	}

	private fun reportCurrentMediaStreamEnd(reason: String) {
		val stream = currentStream ?: return
		if (reportedEndedStream == stream) return

		reportedEndedStream = stream
		val positionInfo = getSafePositionInfo()
		Timber.i(
			"ExoPlayer media stream ended reason=%s mediaId=%s playbackState=%s positionMs=%s durationMs=%s",
			reason,
			stream.hashCode().toString(),
			exoPlayer.playbackStateName(),
			positionInfo.active.inWholeMilliseconds,
			positionInfo.duration.inWholeMilliseconds,
		)
		listener?.onMediaStreamEnd(stream, positionInfo.active)
	}

	private fun clearSubtitleCues() {
		subtitleView?.setCues(emptyList())
	}

	private fun setPendingInitialTrackSelection(selection: PendingInitialTrackSelection?) {
		initialTrackSelectionHandler.removeCallbacksAndMessages(null)
		pendingInitialTrackSelectionRetryCount = 0
		pendingInitialTrackSelection = selection
	}

	private fun clearPendingLiveStart() {
		startHandler.removeCallbacksAndMessages(null)
		pendingLiveStartStream = null
	}

	private fun clearPendingInitialTrackSelection() {
		setPendingInitialTrackSelection(null)
	}

	private fun schedulePendingInitialTrackSelectionRetry() {
		if (pendingInitialTrackSelection == null) return
		if (pendingInitialTrackSelectionRetryCount >= INITIAL_TRACK_SELECTION_RETRY_LIMIT) return

		initialTrackSelectionHandler.removeCallbacksAndMessages(null)
		initialTrackSelectionHandler.postDelayed(
			{ retryPendingInitialTrackSelection() },
			INITIAL_TRACK_SELECTION_RETRY_DELAY_MS,
		)
	}

	private fun retryPendingInitialTrackSelection() {
		val pending = pendingInitialTrackSelection ?: return

		applyPendingInitialTrackSelection()
		if (pendingInitialTrackSelection == null) return

		pendingInitialTrackSelectionRetryCount++
		if (pendingInitialTrackSelectionRetryCount >= INITIAL_TRACK_SELECTION_RETRY_LIMIT) {
			Timber.w(
				"Initial track selection still pending after %d retries mediaId=%s audioStreamIndex=%s subtitleStreamIndex=%s",
				pendingInitialTrackSelectionRetryCount,
				currentStream?.hashCode()?.toString() ?: "none",
				pending.audioStreamIndex?.toString() ?: "none",
				pending.subtitleStreamIndex?.toString() ?: "none",
			)
			return
		}

		schedulePendingInitialTrackSelectionRetry()
	}

	private fun QueueEntry.liveTvBufferDuration(): Duration? {
		return targetLiveTvBufferDuration(liveStreamTargetOffset, liveTvBufferDuration)
	}

	override fun onActivated() {
		reportVideoDynamicRange(null)
	}

	private fun reportVideoDynamicRange(format: Format?) {
		listener?.onVideoDynamicRangeChanged(ColorInfo.isTransferHdr(format?.colorInfo))
	}

	private fun selectedVideoFormat(tracks: Tracks): Format? {
		val group = tracks.groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected } ?: return null
		return (0 until group.length).firstOrNull(group::isTrackSelected)?.let(group::getTrackFormat)
	}

	private fun resetPlaybackStats() {
		reportVideoDynamicRange(null)
		audioOutputFormat = null
		audioPipeline.surroundGain = 0
		resetVideoDecoderFallback()
		resetAudioDecoderFallback()
		videoDecoderName = null
		videoDecoderType = null
		videoInputFormat = null
		estimatedBandwidthBytesPerSecond = null
		videoDecoderCounters = null
		audioDecoderName = null
		audioDecoderType = null
		audioDecoderCounters = null
		audioInputFormat = null
		audioPassthroughSupported = null
		if (exoPlayerOptions.enableLibass && exoPlayerDelegate.isInitialized()) assHandler.resetPerformanceStats()
		audioPassthroughSupportDirty = true
		audioCapabilitiesReceiverFailed = false
	}

	private fun resetVideoDecoderFallback() {
		videoFirstFrameHandler.removeCallbacksAndMessages(null)
		videoBufferingHandler.removeCallbacksAndMessages(null)
		videoRendererSwitchHandler.removeCallbacksAndMessages(null)
		hasRenderedFirstVideoFrame = false
		videoDecoderStage = VideoDecoder.HARDWARE
		hardwareVideoDecoderRetryCount = 0
		disabledHardwareVideoRendererIndex?.let { rendererIndex ->
			trackSelector.setParameters(
				trackSelector.buildUponParameters().setRendererDisabled(rendererIndex, false)
			)
		}
		disabledHardwareVideoRendererIndex = null
	}

	private fun resetAudioDecoderFallback() {
		cancelAudioDecoderStallCheck()
		audioDecoderFallback.reset()
	}

	private fun rendererPreferences() = FfmpegRendererPreferences(
		audio = shouldPreferFfmpeg(
			globalPreference = exoPlayerOptions.preferFfmpegAudio(),
			liveTvPreference = exoPlayerOptions.preferFfmpegAudioForLiveTv(),
			isLiveTv = currentStream?.queueEntry?.liveStreamTargetOffset != null,
		),
		video = !hasActiveDoviDecision && shouldPreferFfmpeg(
			globalPreference = exoPlayerOptions.preferFfmpegVideo(),
			liveTvPreference = exoPlayerOptions.preferFfmpegVideoForLiveTv(),
			isLiveTv = currentStream?.queueEntry?.liveStreamTargetOffset != null,
		),
	)

	private fun preferFfmpegVideo() = rendererPreferences().video

	private fun usesHardwareVideoDecoder() = activeVideoDecoder == VideoDecoder.HARDWARE

	private fun ensureRendererPreferences() {
		if (rendererPreferencesChanged(appliedRendererPreferences, rendererPreferences())) {
			rendererPreferencesDirty = true
		}
		applyRendererPreferences()
	}

	private fun scheduleVideoFirstFrameFallback(decoderName: String) {
		if (exoPlayer.playbackState != Player.STATE_READY || hasRenderedFirstVideoFrame) return
		if (
			forcedVideoDecoder == null &&
			(preferFfmpegVideo() || decoderName.startsWith("ffmpeg", ignoreCase = true))
		) return

		val mediaId = exoPlayer.currentMediaItem?.mediaId ?: return
		val counters = videoDecoderCounters ?: return
		val queuedInputBufferCount = counters.queuedInputBufferCount
		val renderedOutputBufferCount = counters.renderedOutputBufferCount
		videoFirstFrameHandler.removeCallbacksAndMessages(null)
		videoFirstFrameHandler.postDelayed({
			if (exoPlayer.playbackState != Player.STATE_READY) return@postDelayed
			if (videoDecoderName != decoderName || exoPlayer.currentMediaItem?.mediaId != mediaId) {
				return@postDelayed
			}
			if (!hasDecoderStalled(
				queuedInputBufferCount,
				renderedOutputBufferCount,
				counters.queuedInputBufferCount,
				counters.renderedOutputBufferCount,
			)) return@postDelayed

			fallbackVideoDecoder(decoderName, counters, "rendered no first frame after ${VIDEO_FIRST_FRAME_TIMEOUT_MS}ms")
		}, VIDEO_FIRST_FRAME_TIMEOUT_MS)
	}

	private fun scheduleVideoDecoderStallFallback() {
		videoBufferingHandler.removeCallbacksAndMessages(null)
		if (!hasRenderedFirstVideoFrame || !shouldWatchVideoDecoderStall(exoPlayer.playWhenReady, exoPlayer.playbackState)) return

		val decoderName = videoDecoderName ?: return
		if (
			forcedVideoDecoder == null &&
			(preferFfmpegVideo() || decoderName.startsWith("ffmpeg", ignoreCase = true))
		) return
		val mediaId = exoPlayer.currentMediaItem?.mediaId ?: return
		val counters = videoDecoderCounters ?: return
		val queuedInputBufferCount = counters.queuedInputBufferCount
		val renderedOutputBufferCount = counters.renderedOutputBufferCount

		videoBufferingHandler.postDelayed({
			if (!shouldWatchVideoDecoderStall(exoPlayer.playWhenReady, exoPlayer.playbackState)) return@postDelayed
			if (videoDecoderName != decoderName || exoPlayer.currentMediaItem?.mediaId != mediaId) return@postDelayed
			if (!hasDecoderStalled(
				queuedInputBufferCount,
				renderedOutputBufferCount,
				counters.queuedInputBufferCount,
				counters.renderedOutputBufferCount,
			)) {
				scheduleVideoDecoderStallFallback()
				return@postDelayed
			}

			fallbackVideoDecoder(decoderName, counters, "decoder accepted input without rendering output for ${VIDEO_DECODER_STALL_TIMEOUT_MS}ms")
		}, VIDEO_DECODER_STALL_TIMEOUT_MS)
	}

	private fun fallbackVideoDecoder(
		decoderName: String?,
		counters: DecoderCounters?,
		reason: String,
		restartPlayback: Boolean = false,
	): Boolean {
		if (decoderName != null && videoDecoderName != decoderName) return false
		if (forcedVideoDecoder == null && preferFfmpegVideo()) return false

		val mediaId = exoPlayer.currentMediaItem?.mediaId ?: return false
		val hardwareRendererIndex = (0 until exoPlayer.rendererCount)
			.firstOrNull { exoPlayer.getRendererType(it) == C.TRACK_TYPE_VIDEO }
			?: return false
		val forcedFallback = forcedVideoDecoder?.let {
			pendingForcedVideoDecoderFallbacks.removeFirstOrNull() ?: return false
		}
		val retryHardware = forcedFallback == null &&
			videoDecoderStage == VideoDecoder.HARDWARE &&
			hardwareVideoDecoderRetryCount < HARDWARE_VIDEO_DECODER_RETRY_LIMIT
		val nextStage = when {
			forcedFallback != null -> forcedFallback
			retryHardware -> VideoDecoder.HARDWARE
			videoDecoderStage == VideoDecoder.HARDWARE -> VideoDecoder.SOFTWARE
			else -> VideoDecoder.FFMPEG
		}
		if (shouldRecoverDoviBeforeDecoderFallback(hasActiveDoviDecision, nextStage)) {
			reportDoviVideoDecoderFailure(reason)
			return true
		}
		if (forcedFallback != null) forcedVideoDecoderFallback = forcedFallback
		if (retryHardware) hardwareVideoDecoderRetryCount++
		videoDecoderStage = nextStage
		Timber.w(
			"Video decoder %s; resetting decoder=%s target=%s mediaId=%s queuedInputs=%d hardwareRetry=%d/%d",
			reason,
			decoderName ?: videoDecoderName ?: "unknown",
			when (nextStage) {
				VideoDecoder.HARDWARE -> "hardware"
				VideoDecoder.SOFTWARE -> "Android software"
				else -> "FFmpeg"
			},
			mediaId,
			counters?.queuedInputBufferCount ?: -1,
			hardwareVideoDecoderRetryCount,
			HARDWARE_VIDEO_DECODER_RETRY_LIMIT,
		)
		if (shouldRecreateLiveTvMediaSource(currentTsExtractorFlags(), nextStage)) {
			if (recreateCurrentLiveTvMediaSource()) return true
			Timber.w("Unable to recreate Live TV source without the Amlogic hardware TS extractor")
		}
		trackSelector.setParameters(
			trackSelector.buildUponParameters().setRendererDisabled(hardwareRendererIndex, true)
		)
		if (nextStage != VideoDecoder.FFMPEG) {
			videoRendererSwitchHandler.post {
				trackSelector.setParameters(
					trackSelector.buildUponParameters().setRendererDisabled(hardwareRendererIndex, false)
				)
				if (restartPlayback) exoPlayer.prepare()
			}
		} else {
			disabledHardwareVideoRendererIndex = hardwareRendererIndex
			if (restartPlayback) exoPlayer.prepare()
		}
		return true
	}

	private fun isMediaCodecAudioRenderer(rendererIndex: Int) =
		rendererIndex in 0 until exoPlayer.rendererCount &&
			exoPlayer.getRendererType(rendererIndex) == C.TRACK_TYPE_AUDIO &&
			exoPlayer.getRenderer(rendererIndex) is MediaCodecAudioRenderer

	private fun mediaCodecAudioRendererIndex() = (0 until exoPlayer.rendererCount)
		.firstOrNull(::isMediaCodecAudioRenderer)

	private fun isFfmpegAudioFormatSupported(format: Format?) = format != null &&
		ffmpegAudioRenderer?.let { renderer ->
			RendererCapabilities.getFormatSupport(renderer.supportsFormat(format)) == C.FORMAT_HANDLED
		} == true

	private fun shouldWatchAudioDecoderStall() = shouldWatchAudioDecoderStall(
		playWhenReady = exoPlayer.playWhenReady,
		playbackState = exoPlayer.playbackState,
		decoderName = audioDecoderName,
		isLoading = exoPlayer.isLoading,
	)

	private fun cancelAudioDecoderStallCheck() {
		audioDecoderStallObservation.cancel()
		audioDecoderStallHandler.removeCallbacksAndMessages(null)
	}

	private fun scheduleAudioDecoderStallFallback() {
		cancelAudioDecoderStallCheck()
		val decoderName = audioDecoderName
		if (!shouldWatchAudioDecoderStall()) return

		val mediaId = exoPlayer.currentMediaItem?.mediaId ?: return
		val counters = audioDecoderCounters ?: return
		audioDecoderStallObservation.arm()
		counters.ensureUpdated()
		val queuedInputBufferCount = counters.queuedInputBufferCount
		val renderedOutputBufferCount = counters.renderedOutputBufferCount
		audioDecoderStallHandler.postDelayed({
			val sinkBufferAttempted = audioDecoderStallObservation.expireWithSinkBufferAttempted()
			if (!shouldWatchAudioDecoderStall()) return@postDelayed
			if (audioDecoderName != decoderName || exoPlayer.currentMediaItem?.mediaId != mediaId) return@postDelayed
			counters.ensureUpdated()
			if (!hasAudioDecoderStalled(
					queuedInputBufferCount,
					renderedOutputBufferCount,
					sinkBufferAttempted,
					counters.queuedInputBufferCount,
					counters.renderedOutputBufferCount,
				)
			) return@postDelayed

			val rendererIndex = mediaCodecAudioRendererIndex() ?: return@postDelayed
			val format = audioInputFormat
			audioDecoderFallback.tryFallbackAfterStall(
				rendererIndex = rendererIndex,
				isMediaCodecAudioRenderer = true,
				isFfmpegFormatSupported = isFfmpegAudioFormatSupported(format),
				decoderStalled = true,
				onFallback = {
					Timber.w(
						"MediaCodec audio decoder accepted input without rendering output for %dms; " +
							"retrying with FFmpeg mediaId=%s format=%s queuedInputs=%d renderedOutputs=%d",
						AUDIO_DECODER_STALL_TIMEOUT_MS,
						mediaId,
						format?.sampleMimeType ?: "unknown",
						counters.queuedInputBufferCount,
						counters.renderedOutputBufferCount,
					)
				},
			)
		}, AUDIO_DECODER_STALL_TIMEOUT_MS)
	}

	private fun retryRejectedPassthrough(error: PlaybackException): Boolean {
		if (!exoPlayerOptions.convertToSupportedSurround()) return false
		val failure = generateSequence<Throwable>(error) { it.cause }
			.filterIsInstance<AudioSink.InitializationException>()
			.firstOrNull() ?: return false
		val mimeType = failure.format.sampleMimeType ?: return false
		if (mimeType == MimeTypes.AUDIO_RAW || !MimeTypes.isAudio(mimeType)) return false

		val player = exoPlayer
		val mediaId = player.currentMediaItem?.mediaId ?: return false
		if (rejectedPassthroughMediaId != mediaId) rejectedPassthroughMimeTypes = emptySet()
		if (mimeType in rejectedPassthroughMimeTypes) return false
		rejectedPassthroughMediaId = mediaId
		rejectedPassthroughMimeTypes += mimeType

		val positionMs = player.currentPosition
		Timber.w("ExoPlayer audio output rejected %s; retrying mediaId=%s at %d ms", mimeType, mediaId, positionMs)
		player.seekTo(player.currentMediaItemIndex, positionMs)
		player.prepare()
		return true
	}

	private fun fallbackToFfmpegAudio(error: ExoPlaybackException): Boolean {
		val rendererIndex = error.rendererIndex
		val format = error.rendererFormat ?: audioInputFormat
		cancelAudioDecoderStallCheck()
		return audioDecoderFallback.tryFallback(
			errorCode = error.errorCode,
			rendererIndex = rendererIndex,
			isMediaCodecAudioRenderer = isMediaCodecAudioRenderer(rendererIndex),
			isFfmpegFormatSupported = isFfmpegAudioFormatSupported(format),
			onFallback = {
				Timber.w(
					"MediaCodec audio renderer failed with %s; retrying with FFmpeg mediaId=%s format=%s",
					error.errorCodeName,
					exoPlayer.currentMediaItem?.mediaId,
					format?.sampleMimeType ?: "unknown",
				)
			},
		)
	}

	private fun reportDoviVideoDecoderFailure(reason: String) {
		val errorOrigin = exoPlayer.currentMediaItem?.errorOriginTag ?: currentStream?.errorOrigin
		Timber.w("Dolby Vision hardware video decoder %s; requesting server fallback", reason)
		videoFirstFrameHandler.removeCallbacksAndMessages(null)
		videoBufferingHandler.removeCallbacksAndMessages(null)
		videoRendererSwitchHandler.removeCallbacksAndMessages(null)
		listener?.onPlaybackError(PlaybackError(DOVI_VIDEO_DECODER_ERROR_CODE, origin = errorOrigin))
		exoPlayer.stop()
		reportPlayState(PlayState.ERROR)
	}

	private fun recreateCurrentLiveTvMediaSource(): Boolean {
		val player = exoPlayer
		val index = player.currentMediaItemIndex.takeIf { it in 0 until player.mediaItemCount } ?: return false
		val entry = player.currentMediaItem?.queueEntryTag ?: return false
		val stream = currentStream?.takeIf { it.hashCode().toString() == player.currentMediaItem?.mediaId } ?: return false
		if (entry.liveStreamTargetOffset == null) return false

		Timber.i(
			"Recreating Live TV source for decoder fallback mediaId=%s tsExtractorFlags=%s",
			player.currentMediaItem?.mediaId,
			formatTsExtractorFlags(entry.liveTvTsExtractorFlags(usesHardwareVideoDecoder())),
		)
		val mediaSource = entry.createMediaSource(stream)
		if (canPreloadNextItem(exoPlayerOptions.enableLibass)) {
			player.addMediaSource(index + 1, mediaSource)
			player.removeMediaItem(index)
			player.seekToDefaultPosition(index)
		} else {
			player.setMediaSource(mediaSource)
		}
		player.prepare()
		return true
	}

	private val mediaCodecSelector = MediaCodecSelector { mimeType, requiresSecureDecoder, requiresTunnelingDecoder ->
		val decoders = MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, requiresSecureDecoder, requiresTunnelingDecoder)
		if (!mimeType.startsWith("video/")) decoders else when (activeVideoDecoder) {
			VideoDecoder.HARDWARE -> decoders.filterNot { it.softwareOnly }
			VideoDecoder.SOFTWARE -> decoders.filter { it.softwareOnly }
			else -> emptyList()
		}
	}

	private fun unregisterAudioCapabilitiesReceiver() {
		if (!audioCapabilitiesReceiverRegistered) return

		runCatching { audioCapabilitiesReceiver.unregister() }
			.onFailure { error -> Timber.w(error, "Failed to unregister audio capabilities receiver") }
		audioCapabilitiesReceiverRegistered = false
		audioCapabilities = null
		audioPassthroughSupportDirty = true
	}

	private fun QueueEntry.toMediaItem(stream: PlayableMediaStream): MediaItem = MediaItem.Builder().apply {
		setTag(PlaybackMediaItemTag(this@toMediaItem, stream.errorOrigin))
		setMediaId(stream.hashCode().toString())
		setUri(stream.url)
		liveTvBufferDuration()?.let { offset ->
			setLiveConfiguration(
				MediaItem.LiveConfiguration.Builder()
					.setTargetOffsetMs(offset.inWholeMilliseconds)
					.build()
			)
		}

		if (stream.externalSubtitles.isNotEmpty()) {
			setSubtitleConfigurations(stream.externalSubtitles.map { sub ->
				MediaItem.SubtitleConfiguration.Builder(sub.url.toUri())
					.setId("external:${sub.index}")
					.setMimeType(sub.mimeType)
					.setLanguage(sub.language)
					.setLabel(sub.title)
					.setSelectionFlags(sub.selectionFlags)
					.build()
			})
		}
	}.build()

	private fun PlaybackMediaItemTag.doviTransformContext(): DoviTransformContext? {
		val decision = queueEntry.doviDecision ?: return null
		val request = decision.request ?: return null
		val evidence = decision.transformEvidence ?: return null
		return DoviTransformContext(
			request = request,
			sourceBasePresentation = evidence.sourceBasePresentation,
			dvLevel = evidence.dvLevel,
			pairEnhancementTrack = evidence.sourceProfile == DoviSourceProfile.PROFILE_7 &&
				evidence.sourceLayer != DoviSourceLayer.MEL,
			transformStrategy = media3TransformStrategy(decision),
			transformState = doviTransformState,
			onTransformObserved = { observation ->
				doviTransformStats.record(observation.toPlaybackDoviTransformStats())
			},
			onProcessorChanged = doviTransformStats::recordProcessor,
		).also { context ->
			Timber.i(
				"Media3 Dolby Vision transform target=%s strategy=%s",
				context.request.target,
				context.transformStrategy,
			)
		}
	}

	private fun QueueEntry.createMediaSource(stream: PlayableMediaStream): MediaSource {
		val mediaItem = toMediaItem(stream)
		Timber.i(
			"Creating explicit media source mediaId=%s isLiveTv=%s",
			mediaItem.mediaId,
			liveStreamTargetOffset != null,
		)
		return mediaSourceFactory.createMediaSource(mediaItem)
	}

	private val assHandlerDelegate = lazy {
		SubtitleFontProvider.initialize(context)
		AssHandler(
			exoPlayerOptions.libassRenderType,
			AssHandlerConfig(
				glyphSize = exoPlayerOptions.libassGlyphSize,
				cacheSize = exoPlayerOptions.libassCacheSize,
				maxRenderPixels = exoPlayerOptions.libassMaxRenderPixels,
				maxSubtitleFps = exoPlayerOptions.libassMaxFps,
				performanceStatsCollector = AssPerformanceStatsCollector(),
			),
		)
	}

	private val assHandler by assHandlerDelegate

	private val shouldUseLibassOverlayView: Boolean
		get() = exoPlayerOptions.enableLibass && when (exoPlayerOptions.libassRenderType) {
			AssRenderType.OVERLAY_CANVAS,
			AssRenderType.OVERLAY_OPEN_GL -> true
			else -> false
		}

	private fun createTrackSelector() =
		DefaultTrackSelector(context).apply {
			setParameters(buildUponParameters().apply {
				setAudioOffloadPreferences(
					TrackSelectionParameters.AudioOffloadPreferences.DEFAULT.buildUpon().apply {
						setAudioOffloadMode(TrackSelectionParameters.AudioOffloadPreferences.AUDIO_OFFLOAD_MODE_ENABLED)
					}.build()
				)
				setAllowInvalidateSelectionsOnRendererCapabilitiesChange(true)
			})
		}

	private var trackSelectorDelegate = lazy(::createTrackSelector)
	private val trackSelector get() = trackSelectorDelegate.value

	private var exoPlayerDelegate = lazy(::createExoPlayer)
	private val exoPlayer get() = exoPlayerDelegate.value

	private fun targetBufferBytes(stream: PlayableMediaStream?): Int? = playbackCacheCeiling(
		cacheSeconds = (bufferOptions.maxBufferDuration ?: DefaultLoadControl.DEFAULT_MAX_BUFFER_MS.milliseconds)
			.toDouble(DurationUnit.SECONDS),
		bitrate = stream?.totalBitrate() ?: 0,
		maximum = bufferOptions.maxBufferBytes,
	)?.takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()

	private fun needsBufferTargetChange(stream: PlayableMediaStream?): Boolean =
		exoPlayerDelegate.isInitialized() && appliedTargetBufferBytes != targetBufferBytes(stream)

	private fun createExoPlayer(): ExoPlayer {
		val audioGeneration = ++audioOutputGeneration
		val onAudioOutputFormatChanged: (Format?, Boolean) -> Unit = { format, localConversion ->
			onAudioOutputFormat(format, localConversion, audioGeneration)
		}
		val rendererPreferences = rendererPreferences()
		val dataSourceFactory = DefaultDataSource.Factory(
			context,
			exoPlayerOptions.baseDataSourceFactory,
		)

		fun createExtractorsFactory(tsExtractorFlags: Int = 0) = DefaultExtractorsFactory().apply {
			setTsExtractorTimestampSearchBytes(TS_SEARCH_BYTES)
			if (tsExtractorFlags != 0) setTsExtractorFlags(tsExtractorFlags)
			setConstantBitrateSeekingEnabled(true)
			setConstantBitrateSeekingAlwaysEnabled(true)
		}

		fun DefaultMediaSourceFactory.configureSubtitles(subtitleParserFactory: SubtitleParser.Factory) = apply {
			// Timing offsets are applied by SubtitleTimingOffsetDecoderFactory in the renderer.
			// Extraction-time parsing emits pre-timed Media3 cue samples and bypasses that decoder.
			@Suppress("DEPRECATION")
			experimentalParseSubtitlesDuringExtraction(
				exoPlayerOptions.parseSubtitlesDuringExtraction && !exoPlayerOptions.enableLibass
			)
			setSubtitleParserFactory(subtitleParserFactory)
		}

		fun createMediaSourceFactory(
			extractorsFactory: DefaultExtractorsFactory,
			subtitleParserFactory: SubtitleParser.Factory,
			assSubtitleParserFactory: AssSubtitleParserFactory? = null,
		): MediaSource.Factory {
			val baseExtractors: ExtractorsFactory = assSubtitleParserFactory
				?.let { extractorsFactory.withAssMkvSupport(it, assHandler) }
				?: extractorsFactory
			return DoviMediaSourceFactory(
				progressiveFactory = { doviContext ->
					DefaultMediaSourceFactory(
						dataSourceFactory,
						DoviExtractorsFactory(baseExtractors, doviContext),
					).configureSubtitles(subtitleParserFactory)
				},
				hlsFactory = { doviContext, mediaItem ->
					val tag = mediaItem.playbackMediaItemTag
					val requiresDoviVideoCopy = doviContext != null ||
						tag?.queueEntry?.doviDecision?.requiresHardwareVideoDecoder == true
					val protectsVideoCopy = requiresDoviVideoCopy ||
						tag?.queueEntry?.mediaStream?.conversionMethod == MediaConversionMethod.Remux
					HlsMediaSource.Factory(dataSourceFactory)
						.setExtractorFactory(
							DoviHlsExtractorFactory(
								DefaultHlsExtractorFactory(),
								doviContext,
							)
						)
						.setSubtitleParserFactory(subtitleParserFactory)
						.apply {
							if (protectsVideoCopy) {
								setPlaylistParserFactory(HlsVideoCopyPlaylistParserFactory(required = requiresDoviVideoCopy))
							}
							@Suppress("DEPRECATION")
							experimentalParseSubtitlesDuringExtraction(
								exoPlayerOptions.parseSubtitlesDuringExtraction && !exoPlayerOptions.enableLibass
							)
						}
				},
				context = { mediaItem ->
					mediaItem.playbackMediaItemTag?.doviTransformContext()
				},
			)
		}

		fun MediaSource.Factory.withExternalSubtitlesInRenderer() =
			ExternalSubtitleMediaSourceFactory(this, dataSourceFactory)

		fun RenderersFactory.withFfmpegPreferences() = RenderersFactory {
				eventHandler,
				videoRendererEventListener,
				audioRendererEventListener,
				textRendererOutput,
				metadataRendererOutput,
			->
			val renderers = createRenderers(
				eventHandler,
				videoRendererEventListener,
				audioRendererEventListener,
				textRendererOutput,
				metadataRendererOutput,
			).toMutableList()

			fun preferFfmpeg(trackType: Int) {
				val firstRendererIndex = renderers.indexOfFirst { it.trackType == trackType }
				val ffmpegRendererIndex = renderers.indexOfFirst {
					when (trackType) {
						C.TRACK_TYPE_AUDIO -> it is FfmpegAudioRenderer
						C.TRACK_TYPE_VIDEO -> it is ExperimentalFfmpegVideoRenderer
						else -> false
					}
				}
				if (firstRendererIndex >= 0 && ffmpegRendererIndex > firstRendererIndex) {
					renderers.add(firstRendererIndex, renderers.removeAt(ffmpegRendererIndex))
				}
			}

			if (forcedVideoDecoder == null && rendererPreferences.video) preferFfmpeg(C.TRACK_TYPE_VIDEO)
			if (rendererPreferences.audio) preferFfmpeg(C.TRACK_TYPE_AUDIO)
			ffmpegAudioRenderer = renderers.filterIsInstance<FfmpegAudioRenderer>().firstOrNull()
			renderers.toTypedArray()
		}

		val normalExtractorsFactory = createExtractorsFactory()
		val liveTvExtractorsFactory = createExtractorsFactory(DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES)
		val amlogicH264LiveTvExtractorsFactory = createExtractorsFactory(DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS)
		val onAudioSinkBufferAttempt: () -> Unit = {
			audioDecoderStallObservation.onSinkBufferAttempt()
		}

		fun createLiveTvMediaSourceFactory(
			subtitleParserFactory: SubtitleParser.Factory,
			assSubtitleParserFactory: AssSubtitleParserFactory? = null,
		) = LiveTvMediaSourceFactory(
			defaultFactory = createMediaSourceFactory(
				normalExtractorsFactory,
				subtitleParserFactory,
				assSubtitleParserFactory,
			),
			liveTvFactory = createMediaSourceFactory(
				liveTvExtractorsFactory,
				subtitleParserFactory,
				assSubtitleParserFactory,
			),
			amlogicH264LiveTvFactory = createMediaSourceFactory(
				amlogicH264LiveTvExtractorsFactory,
				subtitleParserFactory,
				assSubtitleParserFactory,
			),
		)

		val renderersFactory: RenderersFactory
		if (exoPlayerOptions.enableLibass) {
			val assSubtitleParserFactory = AssSubtitleParserFactory(assHandler)
			val subtitleParserFactory = when (exoPlayerOptions.libassRenderType) {
				AssRenderType.CUES -> DefaultSubtitleParserFactory()
				else -> assSubtitleParserFactory
			}
			mediaSourceFactory = createLiveTvMediaSourceFactory(subtitleParserFactory, assSubtitleParserFactory)
				.withExternalSubtitlesInRenderer()
			renderersFactory = SubtitleTimingOffsetRenderersFactory(
				context = context,
				offsetState = subtitleTimingOffsetState,
				subtitleParserFactory = subtitleParserFactory,
				isAudioPassthroughEnabled = ::isAudioPassthroughEnabled,
				convertToSupportedSurround = exoPlayerOptions.convertToSupportedSurround,
				downmixToStereo = exoPlayerOptions.downmixToStereo,
				onAudioSinkBufferAttempt = onAudioSinkBufferAttempt,
				onAudioOutputFormat = onAudioOutputFormatChanged,
			).apply {
				setEnableDecoderFallback(true)
				setMediaCodecSelector(mediaCodecSelector)
				setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
			}.let { AssRenderersFactory(assHandler, it) }
		} else {
			val defaultSubtitleParserFactory = DefaultSubtitleParserFactory()
			mediaSourceFactory = createLiveTvMediaSourceFactory(defaultSubtitleParserFactory)
				.withExternalSubtitlesInRenderer()
			renderersFactory = SubtitleTimingOffsetRenderersFactory(
				context = context,
				offsetState = subtitleTimingOffsetState,
				subtitleParserFactory = defaultSubtitleParserFactory,
				isAudioPassthroughEnabled = ::isAudioPassthroughEnabled,
				convertToSupportedSurround = exoPlayerOptions.convertToSupportedSurround,
				downmixToStereo = exoPlayerOptions.downmixToStereo,
				onAudioSinkBufferAttempt = onAudioSinkBufferAttempt,
				onAudioOutputFormat = onAudioOutputFormatChanged,
			).apply {
				setEnableDecoderFallback(true)
				setMediaCodecSelector(mediaCodecSelector)
				setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
			}
		}

		val allocator = DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE).also { bufferAllocator = it }
		val targetBufferBytes = targetBufferBytes(currentStream)
		val loadControlBuilder = DefaultLoadControl.Builder()
			.setAllocator(allocator)
			.setBufferDurationsMs(
				bufferOptions.minBufferDuration?.inWholeMilliseconds?.toInt() ?: DefaultLoadControl.DEFAULT_MIN_BUFFER_MS,
				bufferOptions.maxBufferDuration?.inWholeMilliseconds?.toInt() ?: DefaultLoadControl.DEFAULT_MAX_BUFFER_MS,
				bufferOptions.bufferForPlaybackDuration?.inWholeMilliseconds?.toInt() ?: DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_MS,
				bufferOptions.bufferForPlaybackAfterRebufferDuration?.inWholeMilliseconds?.toInt() ?: DefaultLoadControl.DEFAULT_BUFFER_FOR_PLAYBACK_AFTER_REBUFFER_MS,
			)
			.setPrioritizeTimeOverSizeThresholds(false)
		targetBufferBytes?.let(loadControlBuilder::setTargetBufferBytes)
		val loadControl = loadControlBuilder.build()

		return ExoPlayer.Builder(context)
			.setLoadControl(loadControl)
			.setRenderersFactory(renderersFactory.withFfmpegPreferences())
			.setTrackSelector(trackSelector)
			.setMediaSourceFactory(mediaSourceFactory)
			.setPauseAtEndOfMediaItems(true)
			.build()
			.also { player ->
				appliedRendererPreferences = rendererPreferences
				appliedTargetBufferBytes = targetBufferBytes
				subtitleTimingRendererInvalidator
				player.setVideoSurfaceView(playerSurfaceView?.surface)
				player.addListener(PlayerListener())
				player.addAnalyticsListener(DecoderAnalyticsListener())

				if (exoPlayerOptions.enableDebugLogging) {
					player.addAnalyticsListener(EventLogger())
				}

				if (exoPlayerOptions.enableLibass) {
					assHandler.init(player)
				}
			}
	}

	fun invalidateRendererPreferences() {
		rendererPreferencesDirty = true
		applyRendererPreferences()
		exoPlayerDelegate.value
	}

	fun setForcedVideoDecoder(decoder: VideoDecoder?) {
		if (forcedVideoDecoder == decoder && forcedVideoDecoderFallback == null) return
		val previousDecoder = activeVideoDecoder.takeIf {
			decoder != null && videoDecoderName != null && hasRenderedFirstVideoFrame
		}
		forcedVideoDecoderFallback = null
		pendingForcedVideoDecoderFallbacks.clear()
		if (decoder != null) {
			pendingForcedVideoDecoderFallbacks.addAll(forcedVideoDecoderFallbacks(decoder, previousDecoder))
		}
		forcedVideoDecoder = decoder
		rendererPreferencesDirty = true
	}

	private fun VideoDecoder.toOption() = videoDecoderOptions.firstOrNull { option -> option.id == name }

	override fun setForcedVideoDecoderOption(option: VideoDecoderOption?) {
		setForcedVideoDecoder(option?.let { VideoDecoder.valueOf(it.id) })
	}

	private fun applyRendererPreferences() {
		if (!rendererPreferencesDirty && !loadControlDirty) return
		cancelAudioDecoderStallCheck()
		if (exoPlayerDelegate.isInitialized()) {
			subtitleTimingRendererInvalidator.cancel()
			if (exoPlayerOptions.enableLibass) assHandler.reset()
			exoPlayer.release()
		}
		trackSelectorDelegate = lazy(::createTrackSelector)
		exoPlayerDelegate = lazy(::createExoPlayer)
		ffmpegAudioRenderer = null
		audioDecoderFallback.clear()
		appliedRendererPreferences = null
		rendererPreferencesDirty = false
		loadControlDirty = false
	}

	private fun canAdjustSubtitleTiming(tracks: Tracks): Boolean {
		val stream = currentStream ?: return false
		val isLiveTv = stream.queueEntry.liveStreamTargetOffset != null
		val subtitlesParsedDuringExtraction =
			exoPlayerOptions.parseSubtitlesDuringExtraction && !exoPlayerOptions.enableLibass
		return tracks.groups.any { group ->
			group.type == C.TRACK_TYPE_TEXT && (0 until group.length).any { trackIndex ->
				group.isTrackSelected(trackIndex) && isSubtitleTimingAdjustmentSupported(
					format = group.getTrackFormat(trackIndex),
					isExternal = group.mediaTrackGroup.isExternalSubtitleTrack(trackIndex),
					isLiveTv = isLiveTv,
					subtitlesParsedDuringExtraction = subtitlesParsedDuringExtraction,
					usesLibassOverlay = shouldUseLibassOverlayView,
				)
			}
		}
	}

	inner class DecoderAnalyticsListener : AnalyticsListener {
		override fun onBandwidthEstimate(
			eventTime: AnalyticsListener.EventTime,
			totalLoadTimeMs: Int,
			totalBytesLoaded: Long,
			bitrateEstimate: Long,
		) {
			estimatedBandwidthBytesPerSecond = (bitrateEstimate / 8).takeIf { it > 0 }
		}

		override fun onAudioEnabled(
			eventTime: AnalyticsListener.EventTime,
			decoderCounters: DecoderCounters,
		) {
			audioDecoderCounters = decoderCounters
		}

		override fun onVideoEnabled(
			eventTime: AnalyticsListener.EventTime,
			decoderCounters: DecoderCounters,
		) {
			videoDecoderCounters = decoderCounters
		}

		override fun onVideoDecoderInitialized(
			eventTime: AnalyticsListener.EventTime,
			decoderName: String,
			initializedTimestampMs: Long,
			initializationDurationMs: Long,
		) {
			hasRenderedFirstVideoFrame = false
			videoDecoderName = decoderName
			videoDecoderType = when {
				decoderName.startsWith("ffmpeg", ignoreCase = true) -> "ffmpeg"
				activeVideoDecoder == VideoDecoder.SOFTWARE -> "sw"
				else -> "hw"
			}
			if (
				activeForcedVideoDecoder != null &&
				activeForcedVideoDecoder != VideoDecoder.FFMPEG &&
				decoderName.startsWith("ffmpeg", ignoreCase = true) &&
				fallbackVideoDecoder(
					decoderName = decoderName,
					counters = videoDecoderCounters,
					reason = "selected decoder was unavailable",
				)
			) return
			scheduleVideoFirstFrameFallback(decoderName)
		}

		override fun onRenderedFirstFrame(
			eventTime: AnalyticsListener.EventTime,
			output: Any,
			renderTimeMs: Long,
		) {
			hasRenderedFirstVideoFrame = true
			videoFirstFrameHandler.removeCallbacksAndMessages(null)
			scheduleVideoDecoderStallFallback()
		}

		override fun onVideoDecoderReleased(
			eventTime: AnalyticsListener.EventTime,
			decoderName: String,
		) {
			videoFirstFrameHandler.removeCallbacksAndMessages(null)
			videoBufferingHandler.removeCallbacksAndMessages(null)
			if (videoDecoderName == decoderName) {
				videoDecoderName = null
				videoDecoderType = null
			}
		}

		override fun onVideoInputFormatChanged(
			eventTime: AnalyticsListener.EventTime,
			format: Format,
			decoderReuseEvaluation: DecoderReuseEvaluation?,
		) {
			videoInputFormat = format
			reportVideoDynamicRange(format)
			videoDecoderName?.let(::scheduleVideoFirstFrameFallback)
		}

		override fun onVideoDisabled(
			eventTime: AnalyticsListener.EventTime,
			decoderCounters: DecoderCounters,
		) {
			videoFirstFrameHandler.removeCallbacksAndMessages(null)
			videoBufferingHandler.removeCallbacksAndMessages(null)
			if (videoDecoderCounters === decoderCounters) {
				videoDecoderName = null
				videoDecoderType = null
				// Keep the last format during a decoder retry; resetPlaybackStats clears it for a new item.
				videoDecoderCounters = null
			}
		}

		override fun onAudioDecoderInitialized(
			eventTime: AnalyticsListener.EventTime,
			decoderName: String,
			initializedTimestampMs: Long,
			initializationDurationMs: Long,
		) {
			audioDecoderName = decoderName
			audioDecoderType = decoderType(decoderName, audioInputFormat)
			scheduleAudioDecoderStallFallback()
		}

		override fun onAudioDecoderReleased(
			eventTime: AnalyticsListener.EventTime,
			decoderName: String,
		) {
			if (audioDecoderName == decoderName) {
				cancelAudioDecoderStallCheck()
				audioDecoderName = null
				audioDecoderType = null
			}
		}

		override fun onAudioInputFormatChanged(
			eventTime: AnalyticsListener.EventTime,
			format: Format,
			decoderReuseEvaluation: DecoderReuseEvaluation?,
		) {
			audioInputFormat = format
			updateSurroundVolumeBoost()
			audioDecoderName?.let { audioDecoderType = decoderType(it, format) }
			audioPassthroughSupported = null
			audioPassthroughSupportDirty = true
			audioCapabilitiesReceiverFailed = false
			refreshAudioPassthroughSupport(
				format = format,
				allowReceiverRegistration = false,
			)
		}

		override fun onAudioDisabled(
			eventTime: AnalyticsListener.EventTime,
			decoderCounters: DecoderCounters,
		) {
			if (audioDecoderCounters === decoderCounters) {
				cancelAudioDecoderStallCheck()
				audioDecoderName = null
				audioDecoderType = null
				audioDecoderCounters = null
				audioInputFormat = null
				audioOutputFormat = null
				audioPipeline.surroundGain = 0
				audioPassthroughSupported = null
				audioPassthroughSupportDirty = true
				audioCapabilitiesReceiverFailed = false
				unregisterAudioCapabilitiesReceiver()
			}
		}
	}

	private fun decoderType(decoderName: String, format: Format?): String {
		if (decoderName.startsWith("ffmpeg", ignoreCase = true)) return "ffmpeg"

		val mimeType = format?.sampleMimeType ?: return "hw"
		val decoderInfo = runCatching {
			MediaCodecSelector.DEFAULT.getDecoderInfos(mimeType, false, false)
		}.getOrNull()?.firstOrNull { info -> info.name == decoderName }
		return if (decoderInfo?.softwareOnly == true) "sw" else "hw"
	}

	inner class PlayerListener : Player.Listener {
		override fun onIsPlayingChanged(isPlaying: Boolean) {
			if (stopping || currentStream == null) return
			// onPlayerError owns the terminal state when Media3 also reports IDLE.
			if (exoPlayer.playbackState == Player.STATE_IDLE && exoPlayer.playerError != null) return

			val state = when {
				isPlaying -> PlayState.PLAYING
				pendingLiveStartStream != null && pendingLiveStartStream == currentStream -> PlayState.BUFFERING
				exoPlayer.playWhenReady && exoPlayer.playbackState == Player.STATE_BUFFERING -> PlayState.BUFFERING
				exoPlayer.playbackState == Player.STATE_IDLE || exoPlayer.playbackState == Player.STATE_ENDED -> PlayState.STOPPED
				else -> PlayState.PAUSED
			}
			if (state != reportedPlayState) {
				val positionInfo = getSafePositionInfo()
				Timber.i(
					"ExoPlayer play state changed mappedState=%s playbackState=%s playWhenReady=%s positionMs=%s bufferedMs=%s mediaId=%s",
					state,
					exoPlayer.playbackStateName(),
					exoPlayer.playWhenReady,
					positionInfo.active.inWholeMilliseconds,
					positionInfo.buffer.inWholeMilliseconds,
					exoPlayer.currentMediaItem?.mediaId,
				)
				reportedPlayState = state
			}
			reportPlayState(state)
		}

		override fun onPlayerError(error: PlaybackException) {
			if (retryRejectedPassthrough(error)) return
			val doviErrorCode = error.doviTransformationPlaybackErrorCode()
			val rendererError = (error as? ExoPlaybackException)
				?.takeIf { playbackError -> playbackError.type == ExoPlaybackException.TYPE_RENDERER }
			if (rendererError?.let(::fallbackToFfmpegAudio) == true) return
			val rendererIndex = rendererError?.rendererIndex
			val isVideoRendererError = rendererIndex != null &&
				rendererIndex in 0 until exoPlayer.rendererCount &&
				exoPlayer.getRendererType(rendererIndex) == C.TRACK_TYPE_VIDEO
			if (
				isVideoRendererError &&
				forcedVideoDecoder != null &&
				fallbackVideoDecoder(
					decoderName = null,
					counters = videoDecoderCounters,
					reason = "failed with ${error.errorCodeName}",
					restartPlayback = true,
				)
			) return

			val errorOrigin = exoPlayer.currentMediaItem?.errorOriginTag
			val errorEntry = errorOrigin?.queueEntry
			val doviVideoDecoderErrorCode = doviVideoDecoderPlaybackErrorCode(
				errorCode = error.errorCode,
				isVideoRendererError = isVideoRendererError,
				hasDoviDecision = errorEntry?.doviDecision?.requiresHardwareVideoDecoder == true,
			)
			val hardwareDecoderError = if (activeVideoDecoder == VideoDecoder.HARDWARE &&
				doviVideoDecoderPlaybackErrorCode(error.errorCode, isVideoRendererError, hasDoviDecision = true) != null
			) HARDWARE_VIDEO_DECODER_ERROR_CODE else null
			val isLiveTv = errorEntry?.liveStreamTargetOffset != null
			val playbackError = PlaybackError(
				codeName = doviErrorCode ?: doviVideoDecoderErrorCode ?: hardwareDecoderError ?: error.errorCodeName,
				recoverWithIncreasedLiveTvOffset = isLiveTv && error.canRecoverLiveTvWithIncreasedOffset(),
				origin = errorOrigin,
			)
			Timber.e(
				"ExoPlayer error code=%s classifiedCode=%s itemId=%s method=%s causes=%s",
				error.errorCodeName,
				playbackError.codeName,
				errorEntry?.metadata?.mediaId,
				currentStream?.conversionMethod,
				// Exception messages may contain the stream URL. Log the cause types only.
				generateSequence<Throwable>(error) { it.cause }.take(8).joinToString(" -> ") { it.javaClass.simpleName },
			)
			listener?.onPlaybackError(playbackError)
			reportPlayState(PlayState.ERROR)
		}

		override fun onVideoSizeChanged(size: VideoSize) {
			listener?.onVideoGeometryChange(size.toVideoGeometry())
		}

		override fun onCues(cueGroup: CueGroup) {
			subtitleView?.setCues(cueGroup.cues)
		}

		override fun onPlaybackStateChanged(playbackState: Int) {
			updateSurroundVolumeBoost()
			if (playbackState == Player.STATE_READY) videoDecoderName?.let(::scheduleVideoFirstFrameFallback)
			else videoFirstFrameHandler.removeCallbacksAndMessages(null)
			if (shouldWatchVideoDecoderStall(exoPlayer.playWhenReady, playbackState)) scheduleVideoDecoderStallFallback()
			else videoBufferingHandler.removeCallbacksAndMessages(null)
			if (playbackState == Player.STATE_BUFFERING) scheduleAudioDecoderStallFallback()
			else if (!shouldWatchAudioDecoderStall()) {
				cancelAudioDecoderStallCheck()
			}
			onIsPlayingChanged(exoPlayer.isPlaying)
			if (playbackState == Player.STATE_ENDED) {
				reportCurrentMediaStreamEnd("playback-state-ended")
			}
		}

		override fun onIsLoadingChanged(isLoading: Boolean) {
			if (isLoading) cancelAudioDecoderStallCheck()
			else scheduleAudioDecoderStallFallback()
		}

		override fun onTracksChanged(tracks: Tracks) {
			if (videoInputFormat == null) reportVideoDynamicRange(selectedVideoFormat(tracks))
			notifyTracksChanged()
			logExternalSubtitleTracks()
			applyPendingInitialTrackSelection()
			schedulePendingInitialTrackSelectionRetry()

			listener?.onSubtitleTimingOffsetSupportChange(
				supported = canAdjustSubtitleTiming(tracks),
				resetTimingOnUnsupported = currentStream != null,
			)
		}

		override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
			if (reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM) {
				reportCurrentMediaStreamEnd("play-when-ready-end-of-media-item")
			}
			if (shouldWatchVideoDecoderStall(playWhenReady, exoPlayer.playbackState)) scheduleVideoDecoderStallFallback()
			else videoBufferingHandler.removeCallbacksAndMessages(null)
			if (shouldWatchAudioDecoderStall()) {
				scheduleAudioDecoderStallFallback()
			} else {
				cancelAudioDecoderStallCheck()
			}
			onIsPlayingChanged(exoPlayer.isPlaying)
		}

		override fun onAudioSessionIdChanged(audioSessionId: Int) {
			audioPipeline.setAudioSessionId(audioSessionId)
		}

		override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
			if (mediaItem?.mediaId != rejectedPassthroughMediaId) {
				rejectedPassthroughMediaId = null
				rejectedPassthroughMimeTypes = emptySet()
			}
			cancelAudioDecoderStallCheck()
			listener?.onVideoGeometryChange(VideoGeometry.EMPTY)
			val queueEntry = mediaItem?.queueEntryTag
			audioPipeline.normalizationGain = queueEntry?.normalizationGain
			schedulePendingInitialTrackSelectionRetry()
		}

		override fun onTimelineChanged(timeline: Timeline, reason: Int) {
			val duration = exoPlayer.duration.takeUnless { it == C.TIME_UNSET }?.milliseconds
			if (duration == lastKnownDuration) return
			timedEventState.onDurationChange(exoPlayer, duration)
			lastKnownDuration = duration
		}

		override fun onPositionDiscontinuity(oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int) {
			cancelAudioDecoderStallCheck()
			timedEventState.onSeek(oldPosition.positionMs.milliseconds, newPosition.positionMs.milliseconds, lastKnownDuration ?: Duration.ZERO)
		}
	}

	override fun supportsStream(
		stream: MediaStream
	): PlaySupportReport = exoPlayer.getPlaySupportReport(stream.toFormats())

	override fun setSurfaceView(surfaceView: PlayerSurfaceView?) {
		playerSurfaceView = surfaceView
		if (surfaceView != null || exoPlayerDelegate.isInitialized()) {
			exoPlayer.setVideoSurfaceView(surfaceView?.surface)
		}
	}

	override fun setSubtitleView(surfaceView: PlayerSubtitleView?) {
		subtitleSurfaceView?.onSubtitleStyleChanged = null
		subtitleSurfaceView = surfaceView

		if (surfaceView != null) {
			if (subtitleView == null) {
				subtitleView = SubtitleView(surfaceView.context).apply {
					if (shouldUseLibassOverlayView) {
						addView(AssSubtitleView(surfaceView.context, assHandler))
					}
				}
			}

			subtitleView?.applySubtitleStyle(surfaceView.subtitleStyle)
			surfaceView.onSubtitleStyleChanged = { subtitleStyle ->
				subtitleView?.applySubtitleStyle(subtitleStyle)
			}
			surfaceView.addView(subtitleView)
		} else {
			(subtitleView?.parent as? ViewGroup)?.removeView(subtitleView)
			subtitleView = null
		}
	}

	private fun SubtitleView.applySubtitleStyle(subtitleStyle: PlayerSubtitleStyle) {
		val edgeType = if (Color.alpha(subtitleStyle.edgeColor) == 0) {
			CaptionStyleCompat.EDGE_TYPE_NONE
		} else {
			CaptionStyleCompat.EDGE_TYPE_OUTLINE
		}

		setFixedTextSize(TypedValue.COMPLEX_UNIT_DIP, subtitleStyle.textSizeDp)
		setBottomPaddingFraction(subtitleStyle.bottomPaddingFraction)
		setStyle(
			CaptionStyleCompat(
				subtitleStyle.textColor,
				subtitleStyle.backgroundColor,
				Color.TRANSPARENT,
				edgeType,
				subtitleStyle.edgeColor,
				SubtitleFontProvider.typeface(context, subtitleStyle.textWeight),
			)
		)
	}

	override fun prepareItem(item: QueueEntry) {
		if (!canPreloadNextItem(exoPlayerOptions.enableLibass)) return
		applyRendererPreferences()
		val stream = requireNotNull(item.mediaStream)
		val player = exoPlayer

		// Remove any excessive items from the start
		while (player.mediaItemCount > MEDIA_ITEM_COUNT_MAX - 1) player.removeMediaItem(0)

		if (item.liveStreamTargetOffset != null) {
			// Add Live TV as a MediaSource so bitrate reloads cannot reuse an old source.
			player.addMediaSource(item.createMediaSource(stream))
		} else {
			// Add new item to the end of the media item list
			player.addMediaItem(item.toMediaItem(stream))
		}

		// Instruct exoplayer to prepare
		player.prepare()
	}

	override fun playItem(item: QueueEntry) = playItem(item, delayLiveStart = true)

	private fun playItem(
		item: QueueEntry,
		delayLiveStart: Boolean,
	) {
		val stream = requireNotNull(item.mediaStream)
		val previousStream = currentStream
		if (previousStream == stream) return
		stream.errorOrigin?.activate()

		if (previousStream != null) listener?.onMediaStreamReplaced(previousStream, exoPlayer.currentPosition.milliseconds)
		resetForcedVideoDecoderFallback()
		clearSubtitleCues()
		listener?.onSubtitleTimingOffsetSupportChange(false, resetTimingOnUnsupported = false)
		currentStream = stream
		reportedEndedStream = null
		if (needsBufferTargetChange(stream)) loadControlDirty = true
		ensureRendererPreferences()
		resetPlaybackStats()
		setPendingInitialTrackSelection(stream.initialTrackSelection())
		val startPositionMs = item.startPosition?.inWholeMilliseconds

		if (exoPlayerOptions.enableLibass || exoPlayer.mediaItemCount == 0) {
			val initialPositionMs = startPositionMs ?: C.TIME_UNSET
			if (item.liveStreamTargetOffset != null) {
				exoPlayer.setMediaSource(item.createMediaSource(stream), initialPositionMs)
			} else {
				exoPlayer.setMediaItem(item.toMediaItem(stream), initialPositionMs)
			}
			exoPlayer.prepare()
		} else {
			var preparedItemIndex = (0 until exoPlayer.mediaItemCount).firstOrNull { index ->
				exoPlayer.getMediaItemAt(index).mediaId == stream.hashCode().toString()
			}

			// Prepare the item now if it doesn't exist yet
			if (preparedItemIndex == null) {
				prepareItem(item)
				preparedItemIndex = exoPlayer.mediaItemCount - 1
			}

			val currentItemIndex = exoPlayer.currentMediaItemIndex
			if (preparedItemIndex == currentItemIndex) {
				// The renderer may have reported this item's format before playItem reset the state.
				reportVideoDynamicRange(exoPlayer.videoFormat ?: selectedVideoFormat(exoPlayer.currentTracks))
			}

			// Seek to prepared media item
			when {
				startPositionMs != null -> exoPlayer.seekTo(preparedItemIndex, startPositionMs)
				preparedItemIndex == currentItemIndex - 1 -> exoPlayer.seekToPreviousMediaItem()
				preparedItemIndex == currentItemIndex + 1 -> exoPlayer.seekToNextMediaItem()
				preparedItemIndex == currentItemIndex -> Unit
				else -> exoPlayer.seekToDefaultPosition(preparedItemIndex)
			}
		}
		schedulePendingInitialTrackSelectionRetry()

		// Update audio attributes
		val contentType = when (item.mediaType) {
			MediaType.Video -> C.AUDIO_CONTENT_TYPE_MOVIE
			MediaType.Audio -> C.AUDIO_CONTENT_TYPE_MUSIC
			MediaType.Unknown -> C.AUDIO_CONTENT_TYPE_UNKNOWN
		}

		audioAttributeState.updateAudioAttributes(
			builder = {
				setContentType(contentType)
				setUsage(C.USAGE_MEDIA)
			},
			onChange = { audioAttributes ->
				exoPlayer.setAudioAttributes(audioAttributes, true)
				audioPassthroughSupported = null
				audioPassthroughSupportDirty = true
				refreshAudioPassthroughSupport(
					attributes = audioAttributes,
					allowReceiverRegistration = false,
				)
			}
		)

		fun startPlayback() {
			val isLiveTv = item.liveStreamTargetOffset != null
			val tsExtractorFlags = if (isLiveTv) item.liveTvTsExtractorFlags(usesHardwareVideoDecoder()) else 0
			Timber.i(
				"Playback source check mediaId=%s isLiveTv=%s liveTargetOffsetMs=%s method=%s container=%s intendedTsExtractorFlags=%s",
				stream.hashCode().toString(),
				isLiveTv,
				item.liveStreamTargetOffset?.inWholeMilliseconds?.toString() ?: "none",
				stream.conversionMethod,
				stream.container,
				formatTsExtractorFlags(tsExtractorFlags),
			)
			exoPlayer.play()
		}

		clearPendingLiveStart()
		val liveStartBuffer = item.liveTvBufferDuration().takeIf { delayLiveStart }
		if (liveStartBuffer != null && liveStartBuffer > Duration.ZERO) {
			pendingLiveStartStream = stream
			exoPlayer.pause()
			reportPlayState(PlayState.BUFFERING)
			val deadlineMs = SystemClock.elapsedRealtime() + LIVE_START_TIMEOUT_MS
			startHandler.post(object : Runnable {
				override fun run() {
					if (pendingLiveStartStream != stream || currentStream != stream) return

					val timedOut = SystemClock.elapsedRealtime() >= deadlineMs
					if (shouldStartLivePlayback(
						isReady = exoPlayer.playbackState == Player.STATE_READY,
						bufferedDurationMs = exoPlayer.totalBufferedDuration,
						targetBufferDurationMs = liveStartBuffer.inWholeMilliseconds,
						timedOut = timedOut,
					)) {
						Timber.i(
							"Starting Live TV bufferedMs=%s targetMs=%s timedOut=%s",
							exoPlayer.totalBufferedDuration,
							liveStartBuffer.inWholeMilliseconds,
							timedOut,
						)
						pendingLiveStartStream = null
						startPlayback()
					} else {
						startHandler.postDelayed(this, LIVE_START_CHECK_INTERVAL_MS)
					}
				}
			})
		} else {
			startPlayback()
		}
	}

	override fun replaceItem(item: QueueEntry) {
		val stream = requireNotNull(item.mediaStream)
		if (exoPlayerOptions.enableLibass || needsBufferTargetChange(stream)) {
			currentStream = null
			playItem(item, delayLiveStart = false)
			return
		}
		applyRendererPreferences()
		clearPendingLiveStart()
		stream.errorOrigin?.activate()
		val player = exoPlayer
		val currentIndex = player.currentMediaItemIndex.takeIf { index ->
			index in 0 until player.mediaItemCount
		}

		currentStream = null
		if (item.liveStreamTargetOffset != null) {
			val mediaSource = item.createMediaSource(stream)
			if (currentIndex == null) {
				player.setMediaSource(mediaSource)
			} else {
				player.removeMediaItem(currentIndex)
				player.addMediaSource(currentIndex.coerceAtMost(player.mediaItemCount), mediaSource)
			}
		} else {
			val mediaItem = item.toMediaItem(stream)
			if (currentIndex == null) {
				player.setMediaItem(mediaItem)
			} else {
				player.replaceMediaItem(currentIndex, mediaItem)
			}
		}
		player.prepare()
		playItem(item, delayLiveStart = false)
	}

	override fun setBufferOptions(options: PlaybackBufferOptions) {
		val normalBufferChanged = bufferOptions.copy(liveTvBufferDuration = null) !=
			options.copy(liveTvBufferDuration = null)
		bufferOptions = options
		if (normalBufferChanged) loadControlDirty = true
	}

	override fun play() {
		if (pendingLiveStartStream != null && pendingLiveStartStream == currentStream) {
			reportPlayState(PlayState.BUFFERING)
			return
		}
		clearPendingLiveStart()
		// If the item has ended, revert first so the item will start over again
		if (exoPlayer.playbackState == Player.STATE_ENDED) {
			reportedEndedStream = null
			exoPlayer.seekTo(0)
		}
		exoPlayer.play()
	}

	override fun pause() {
		clearPendingLiveStart()
		cancelAudioDecoderStallCheck()
		exoPlayer.pause()
	}

	override fun stop() {
		val stoppedStream = currentStream
		val stoppedPosition = stoppedStream?.let { getSafePositionInfo().active }
		rejectedPassthroughMediaId = null
		rejectedPassthroughMimeTypes = emptySet()
		audioOutputFormat = null
		audioPipeline.surroundGain = 0
		audioPipeline.normalizationGain = null
		clearPendingLiveStart()
		listener?.onVideoGeometryChange(VideoGeometry.EMPTY)
		if (exoPlayerDelegate.isInitialized()) {
			stopping = true
			try {
				exoPlayer.isScrubbingModeEnabled = false
				exoPlayer.stop()
			} finally {
				stopping = false
			}
			if (exoPlayerOptions.enableLibass) assHandler.reset()
		}
		clearSubtitleCues()
		currentStream = null
		if (needsBufferTargetChange(null)) loadControlDirty = true
		mediaSourceTsExtractorFlags.clear()
		listener?.onSubtitleTimingOffsetSupportChange(false)
		reportedEndedStream = null
		clearPendingInitialTrackSelection()
		unregisterAudioCapabilitiesReceiver()
		setForcedVideoDecoder(null)
		resetPlaybackStats()
		if (stoppedStream != null) {
			reportedPlayState = PlayState.STOPPED
			listener?.onPlayStateChange(PlayState.STOPPED, stoppedStream, stoppedPosition)
		}
	}

	override fun reset() {
		if (!released && exoPlayerDelegate.isInitialized()) stop()
	}

	override fun cleanup() {
		if (released) return
		startHandler.removeCallbacksAndMessages(null)
		audioOutputHandler.removeCallbacksAndMessages(null)
		initialTrackSelectionHandler.removeCallbacksAndMessages(null)
		videoFirstFrameHandler.removeCallbacksAndMessages(null)
		videoBufferingHandler.removeCallbacksAndMessages(null)
		videoRendererSwitchHandler.removeCallbacksAndMessages(null)
		cancelAudioDecoderStallCheck()
		setListener(null)
		setSurfaceView(null)
		setSubtitleView(null)
		unregisterAudioCapabilitiesReceiver()
	}

	override fun release() {
		if (released) return
		reset()
		cleanup()
		audioPipeline.release()
		try {
			if (exoPlayerDelegate.isInitialized()) {
				subtitleTimingRendererInvalidator.cancel()
				exoPlayer.release()
			}
		} finally {
			if (assHandlerDelegate.isInitialized()) assHandler.release()
		}
		trackSelectorDelegate = lazy(::createTrackSelector)
		exoPlayerDelegate = lazy(::createExoPlayer)
		appliedRendererPreferences = null
		released = true
	}

	private fun resetForcedVideoDecoderFallback() {
		val hadFallback = forcedVideoDecoderFallback != null
		val previousDecoder = activeVideoDecoder.takeIf { hadFallback && hasRenderedFirstVideoFrame }
		forcedVideoDecoderFallback = null
		pendingForcedVideoDecoderFallbacks.clear()
		forcedVideoDecoder?.let { decoder ->
			pendingForcedVideoDecoderFallbacks.addAll(forcedVideoDecoderFallbacks(decoder, previousDecoder))
		}
		if (hadFallback) rendererPreferencesDirty = true
	}

	override fun seekTo(position: Duration): Boolean {
		if (!exoPlayer.isCommandAvailable(Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM) || !exoPlayer.isCurrentMediaItemSeekable) {
			Timber.w("Trying to seek but ExoPlayer doesn't support it for the current item")
			return false
		}

		cancelAudioDecoderStallCheck()
		exoPlayer.seekTo(position.inWholeMilliseconds)
		return true
	}

	override fun seekToLiveEdge(): Boolean {
		if (!exoPlayer.isCommandAvailable(Player.COMMAND_SEEK_TO_DEFAULT_POSITION)) return false
		exoPlayer.seekToDefaultPosition()
		return true
	}

	override fun setScrubbing(scrubbing: Boolean) {
		exoPlayer.isScrubbingModeEnabled = scrubbing
	}

	override fun setSpeed(speed: Float) {
		if (!exoPlayer.isCommandAvailable(Player.COMMAND_SET_SPEED_AND_PITCH)) {
			Timber.w("Trying to change speed but ExoPlayer doesn't support it for the current item")
		}

		exoPlayer.setPlaybackSpeed(speed)
	}

	override fun getPositionInfo(): PositionInfo = getSafePositionInfo()

	override fun getFrameStats(): PlaybackFrameStats {
		val counters = exoPlayer.videoDecoderCounters
		counters?.ensureUpdated()
		refreshAudioPassthroughSupport(allowReceiverRegistration = true)
		val tsExtractorFlags = currentTsExtractorFlags()
		val allocatedBytes = bufferAllocator?.totalBytesAllocated?.toLong()
		val bufferDetails = formatExoBufferDetails(
			allocatedBytes = allocatedBytes,
			isBuffering = exoPlayer.playbackState == Player.STATE_BUFFERING,
			isLoading = exoPlayer.isLoading,
			estimatedBandwidthBytesPerSecond = estimatedBandwidthBytesPerSecond,
		)
		val doviTransform = exoPlayer.currentMediaItem?.doviTransformStatsTag

		return PlaybackFrameStats(
			droppedFrames = counters?.droppedBufferCount ?: 0,
			corruptedFrames = counters?.skippedInputBufferCount ?: 0,
			playerName = "ExoPlayer",
			videoDecodedFrames = counters?.let {
				it.renderedOutputBufferCount + it.skippedOutputBufferCount + it.droppedBufferCount
			} ?: 0,
			videoDecoderName = videoDecoderName,
			videoDecoderType = videoDecoderType,
			videoCodec = videoInputFormat?.sampleMimeType,
			videoHdrMode = videoInputFormat.hdrMode(),
			audioDecoderName = audioDecoderName,
			audioDecoderType = audioDecoderType,
			audioCodec = audioInputFormat?.sampleMimeType,
			localAudioConversionCodec = audioOutputFormat?.sampleMimeType.takeIf { audioOutputIsLocalConversion },
			audioPassthroughSupported = if (audioOutputIsLocalConversion && audioOutputFormat != null) true else audioPassthroughSupported,
			bufferedBytes = bufferDetails,
			subtitleExtractor = subtitleExtractorDebug(),
			subtitleRender = subtitleRenderDebug(),
			subtitleParser = subtitleParserDebug(),
			extractorFlags = tsExtractorFlags?.let(::formatTsExtractorFlags),
			backendDetails = videoInputFormat.colorDetails(),
			doviTransform = doviTransform,
			libass = if (canMeasureLibassPerformance(exoPlayerOptions.enableLibass, exoPlayerOptions.libassRenderType)) {
				assHandler.performanceStats.toPlaybackLibassStats()
			} else null,
		)
	}

	private fun AssPerformanceStats.toPlaybackLibassStats() = PlaybackLibassStats(
		renderCount = renderCount,
		changedRenderCount = changedRenderCount,
		emptyRenderCount = emptyRenderCount,
		imageCount = imageCount,
		slowRenderCount = slowRenderCount,
		maxImageCount = maxImageCount,
		maxBitmapPixels = maxBitmapPixels,
		totalBitmapPixels = totalBitmapPixels,
		atlasUploadPageCount = atlasUploadPageCount,
		maxAtlasUploadPageCount = maxAtlasUploadPageCount,
		maxAtlasUploadPagePixels = maxAtlasUploadPagePixels,
		totalAtlasUploadPagePixels = totalAtlasUploadPagePixels,
		executorTimeoutCount = executorTimeoutCount,
		supersededRequestCount = supersededRequestCount,
		fps = fps,
		changedRatio = changedRatio,
		averageRenderMs = averageRenderMs,
		minRenderMs = minRenderMs,
		maxRenderMs = maxRenderMs,
		lastRenderMs = lastRenderMs,
		openGlMode = openGlMode,
		metadataReuseCount = metadataReuseCount,
		incrementalAtlasUpdateCount = incrementalAtlasUpdateCount,
		completeAtlasReplacementCount = completeAtlasReplacementCount,
		nativeCopiedMaskBytes = nativeCopiedMaskBytes,
		glUploadedMaskBytes = glUploadedMaskBytes,
		glUploadSubmissionMs = glUploadSubmissionMs,
		activeSurfacePixels = activeSurfacePixels,
		allocatedSurfacePixels = allocatedSurfacePixels,
	)

	private fun currentTsExtractorFlags(): Int? {
		val entry = exoPlayer.currentMediaItem?.queueEntryTag ?: return null
		if (entry.liveStreamTargetOffset == null) return null
		return mediaSourceTsExtractorFlags[exoPlayer.currentMediaItem?.mediaId]
	}

	private fun subtitleExtractorDebug(): String = when {
		exoPlayerOptions.enableLibass -> "AssMatroskaExtractor (MKV)"
		else -> "Media3 default"
	}

	private fun subtitleRenderDebug(): String = when {
		!exoPlayerOptions.enableLibass -> "Media3 cues"
		exoPlayerOptions.libassRenderType == AssRenderType.OVERLAY_OPEN_GL -> "libass OpenGL overlay"
		exoPlayerOptions.libassRenderType == AssRenderType.OVERLAY_CANVAS -> "libass Canvas overlay"
		exoPlayerOptions.libassRenderType == AssRenderType.CUES -> "Media3 cues"
		else -> exoPlayerOptions.libassRenderType.name
	}

	private fun subtitleParserDebug(): String = when {
		exoPlayerOptions.enableLibass && exoPlayerOptions.libassRenderType != AssRenderType.CUES -> "AssSubtitleParserFactory"
		else -> "DefaultSubtitleParserFactory"
	}

	private fun refreshAudioPassthroughSupport(
		format: Format? = audioInputFormat,
		attributes: AudioAttributes = audioAttributeState.audioAttributes ?: AudioAttributes.DEFAULT,
		capabilities: AudioCapabilities? = null,
		allowReceiverRegistration: Boolean,
	) {
		if (!audioPassthroughSupportDirty && capabilities == null) return

		if (format == null) {
			audioPassthroughSupported = null
			audioPassthroughSupportDirty = false
			return
		}

		if (!allowReceiverRegistration && !audioCapabilitiesReceiverRegistered && capabilities == null) return

		val resolvedCapabilities = capabilities ?: getAudioCapabilities(
			attributes = attributes,
			allowReceiverRegistration = allowReceiverRegistration,
		)
		audioPassthroughSupported = format.passthroughSupport(resolvedCapabilities, attributes)
		audioPassthroughSupportDirty = false
	}

	private fun getAudioCapabilities(
		attributes: AudioAttributes,
		allowReceiverRegistration: Boolean,
	): AudioCapabilities? {
		if (audioCapabilitiesReceiverFailed) return audioCapabilities
		if (!allowReceiverRegistration && !audioCapabilitiesReceiverRegistered) return audioCapabilities

		return runCatching {
			audioCapabilitiesReceiver.setAudioAttributes(attributes)
			if (allowReceiverRegistration && !audioCapabilitiesReceiverRegistered) {
				audioCapabilities = audioCapabilitiesReceiver.register()
				audioCapabilitiesReceiverRegistered = true
			}
			audioCapabilities
		}.onFailure { error ->
			Timber.w(error, "Failed to observe audio capabilities")
			runCatching { audioCapabilitiesReceiver.unregister() }
			audioCapabilitiesReceiverRegistered = false
			audioCapabilitiesReceiverFailed = true
			audioCapabilities = null
		}.getOrNull()
	}

	private fun Format.passthroughSupport(
		capabilities: AudioCapabilities?,
		attributes: AudioAttributes,
	): Boolean? {
		if (sampleMimeType.isNullOrBlank()) return null
		return capabilities?.isPassthroughPlaybackSupported(this, attributes)
	}

	override fun setTimedEvents(timedEvents: List<TimedEvent>) {
		timedEventState.setTimedEvents(exoPlayer, timedEvents)
	}

	private fun reportPlayState(state: PlayState) {
		val entry = exoPlayer.currentMediaItem?.queueEntryTag
		val stream = currentStream?.takeIf { it.queueEntry === entry && currentMediaItemMatchesCurrentStream() }
		val position = stream?.let { exoPlayer.currentPosition.milliseconds }
		listener?.onPlayStateChange(state, stream, position)
	}

	override fun setSubtitleTiming(offset: Duration, speed: Float) {
		subtitleTimingOffsetState.setTiming(offset.inWholeMicroseconds, speed)
	}

	// TrackSelectionBackend implementation

	override fun getAvailableTracks(type: TrackType): List<PlayerTrack> {
		return getSourceTracks(type).mapIndexed { index, track ->
			val usesLocalSelection = currentStream?.allowsLocalTrackSelection(type, track) == true
			val supportedTrack = if (usesLocalSelection) {
				findSupportedTrack(type, index, track)
			} else null
			// Client-owned tracks must reflect Media3's current selection; the source index
			// does not change when the user switches an external subtitle locally.
			val isSelected = if (usesLocalSelection) {
				supportedTrack?.groupInfo?.isTrackSelected(supportedTrack.trackIndex) == true
			} else {
				isSelectedSourceTrack(type, track.index)
			}

			PlayerTrack(
				index = index,
				type = type,
				label = track.displayTitle,
				language = track.displayLanguage,
				codec = track.codec,
				isSelected = isSelected,
				streamIndex = track.index,
				groupIndex = supportedTrack?.groupIndex ?: 0,
				trackIndex = supportedTrack?.trackIndex ?: 0,
			)
		}
	}

	override fun selectTrack(type: TrackType, index: Int): Boolean {
		clearPendingInitialTrackSelection()

		// Handle subtitle disable
		if (type == TrackType.SUBTITLE && index == -1) {
			if (currentStream?.allowsLocalSubtitleDisable() != true) return false

			val params = exoPlayer.trackSelectionParameters.buildUpon()
				.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
				.build()
			exoPlayer.trackSelectionParameters = params
			return true
		}

		val sourceTrack = getSourceTracks(type).getOrNull(index)
		if (sourceTrack == null || currentStream?.allowsLocalTrackSelection(type, sourceTrack) != true) return false
		val match = findSupportedTrack(type, index, sourceTrack)
		if (match == null) {
			Timber.w("Could not find track with index $index")
			return false
		}

		return applyTrackOverride(type.exoTrackType, match.group, match.trackIndex)
	}

	private fun findSupportedTrack(exoTrackType: Int, index: Int): SupportedTrack? {
		var currentIndex = 0
		for ((groupIndex, groupInfo) in exoPlayer.currentTracks.groups.withIndex()) {
			if (groupInfo.type != exoTrackType) continue

			val group = groupInfo.mediaTrackGroup
			for (i in 0 until group.length) {
				if (!groupInfo.isTrackSupported(i)) continue
				if (currentIndex == index) return SupportedTrack(groupInfo, group, groupIndex, i)
				currentIndex++
			}
		}
		return null
	}

	private fun findSupportedTrack(type: TrackType, sourceTrackIndex: Int, sourceTrack: MediaStreamTrack?): SupportedTrack? =
		when (type) {
			TrackType.AUDIO -> findSupportedTrack(type.exoTrackType, sourceTrackIndex)
			TrackType.SUBTITLE -> (sourceTrack as? MediaStreamSubtitleTrack)?.let(::findSupportedSubtitleTrack)
		}

	private fun logExternalSubtitleTracks() {
		if (!currentMediaItemMatchesCurrentStream()) return
		getSourceTracks(TrackType.SUBTITLE).filterIsInstance<MediaStreamSubtitleTrack>()
			.filter { it.isExternal && it.index != null }
			.forEach { track ->
				val match = findSupportedSubtitleTrack(track)
				if (match == null) {
					Timber.w(
						"External subtitle track selection failed streamIndex=%s title=%s language=%s",
						track.index,
						track.displayTitle ?: "none",
						track.displayLanguage ?: "unknown",
					)
				} else {
					val format = match.group.getFormat(match.trackIndex)
					Timber.i(
						"External subtitle track matched streamIndex=%s groupIndex=%d trackIndex=%d groupId=%s formatId=%s mime=%s label=%s",
						track.index,
						match.groupIndex,
						match.trackIndex,
						match.group.id,
						format.id ?: "none",
						format.sampleMimeType ?: "unknown",
						format.label ?: "none",
					)
				}
			}
	}

	private fun findSupportedSubtitleTrack(track: MediaStreamSubtitleTrack): SupportedTrack? {
		val streamIndex = track.index ?: return null
		return if (track.isExternal) {
			findSupportedTextTrack { group, trackIndex ->
				group.isExternalSubtitleTrack(trackIndex, streamIndex)
			}
		} else {
			val internalSubtitleIndex = getSourceTracks(TrackType.SUBTITLE)
				.filterIsInstance<MediaStreamSubtitleTrack>()
				.filterNot(MediaStreamSubtitleTrack::isExternal)
				.indexOfFirst { subtitle -> subtitle.index == streamIndex }

			if (internalSubtitleIndex < 0) return null

			var currentIndex = 0
			findSupportedTextTrack { group, trackIndex ->
				if (group.isExternalSubtitleTrack(trackIndex)) return@findSupportedTextTrack false
				currentIndex++ == internalSubtitleIndex
			}
		}
	}

	private fun findSupportedTextTrack(predicate: (TrackGroup, Int) -> Boolean): SupportedTrack? {
		for ((groupIndex, groupInfo) in exoPlayer.currentTracks.groups.withIndex()) {
			if (groupInfo.type != C.TRACK_TYPE_TEXT) continue

			val group = groupInfo.mediaTrackGroup
			for (i in 0 until group.length) {
				if (!groupInfo.isTrackSupported(i)) continue
				if (predicate(group, i)) return SupportedTrack(groupInfo, group, groupIndex, i)
			}
		}
		return null
	}

	private fun TrackGroup.isExternalSubtitleTrack(trackIndex: Int, streamIndex: Int? = null): Boolean {
		val formatId = getFormat(trackIndex).id
		return id.isExternalSubtitleId(streamIndex) || formatId.isExternalSubtitleId(streamIndex)
	}

	private fun String?.isExternalSubtitleId(streamIndex: Int? = null): Boolean {
		if (this == null) return false
		if (streamIndex == null) {
			return contains("external:", ignoreCase = true) || contains("JF_EXTERNAL:", ignoreCase = true)
		}

		val externalMarkers = listOf("external:$streamIndex", "JF_EXTERNAL:$streamIndex")
		return externalMarkers.any { marker ->
			equals(marker, ignoreCase = true) || endsWith(":$marker", ignoreCase = true)
		}
	}

	private fun getSourceTracks(type: TrackType): List<MediaStreamTrack> = when (type) {
		TrackType.AUDIO -> currentStream?.tracks?.filterIsInstance<MediaStreamAudioTrack>()
		TrackType.SUBTITLE -> currentStream?.tracks?.filterIsInstance<MediaStreamSubtitleTrack>()
	}.orEmpty()

	private fun isSelectedSourceTrack(type: TrackType, streamIndex: Int?): Boolean {
		val stream = currentStream ?: return false
		return when (type) {
			TrackType.AUDIO -> stream.selectedAudioStreamIndex == streamIndex
			TrackType.SUBTITLE -> stream.selectedSubtitleStreamIndex == streamIndex
		}
	}

	private fun PlayableMediaStream.initialTrackSelection(): PendingInitialTrackSelection? {
		// Remuxed or transcoded audio is selected by the server. External subtitles remain
		// selectable in Media3 and are handled independently above.
		val audioStreamIndex = selectedAudioStreamIndex.takeIf {
			conversionMethod == MediaConversionMethod.None
		}
		val subtitleStreamIndex = initialLocalSubtitleStreamIndex()
		if (audioStreamIndex == null && subtitleStreamIndex == null) return null

		return PendingInitialTrackSelection(
			stream = this,
			audioStreamIndex = audioStreamIndex,
			subtitleStreamIndex = subtitleStreamIndex,
		)
	}

	private fun applyPendingInitialTrackSelection() {
		val pending = pendingInitialTrackSelection ?: return
		val stream = currentStream ?: return
		if (pending.stream !== stream) {
			clearPendingInitialTrackSelection()
			return
		}
		if (!currentMediaItemMatchesCurrentStream()) return

		pending.audioStreamIndex?.let { streamIndex ->
			if (applyInitialTrackSelection(TrackType.AUDIO, streamIndex)) {
				pending.audioStreamIndex = null
			}
		}

		pending.subtitleStreamIndex?.let { streamIndex ->
			if (streamIndex < 0) {
				disableTextTracks()
				pending.subtitleStreamIndex = null
			} else if (applyInitialTrackSelection(TrackType.SUBTITLE, streamIndex)) {
				pending.subtitleStreamIndex = null
			}
		}

		if (pending.audioStreamIndex == null && pending.subtitleStreamIndex == null) {
			clearPendingInitialTrackSelection()
		}
	}

	private fun applyInitialTrackSelection(type: TrackType, streamIndex: Int): Boolean {
		val sourceTrackIndex = getSourceTracks(type).indexOfFirst { track -> track.index == streamIndex }
		if (sourceTrackIndex < 0) {
			Timber.w("Could not find ${type.name.lowercase()} stream index $streamIndex in current stream")
			return true
		}

		val sourceTrack = getSourceTracks(type).getOrNull(sourceTrackIndex)
		val match = findSupportedTrack(type, sourceTrackIndex, sourceTrack)
			?: return false

		return if (applyTrackOverride(type.exoTrackType, match.group, match.trackIndex)) {
			Timber.i(
				"Applied initial %s stream index %s groupIndex=%d trackIndex=%d groupId=%s",
				type.name.lowercase(),
				streamIndex,
				match.groupIndex,
				match.trackIndex,
				match.group.id,
			)
			true
		} else {
			true
		}
	}

	private fun disableTextTracks() {
		val params = exoPlayer.trackSelectionParameters.buildUpon()
			.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
			.build()
		exoPlayer.trackSelectionParameters = params
		Timber.i("Applied initial subtitle disabled selection")
	}

	private fun applyTrackOverride(exoTrackType: Int, group: TrackGroup, trackIndex: Int): Boolean = try {
		val params = exoPlayer.trackSelectionParameters.buildUpon()
			.setTrackTypeDisabled(exoTrackType, false)
			.setOverrideForType(TrackSelectionOverride(group, trackIndex))
			.build()
		exoPlayer.trackSelectionParameters = params
		true
	} catch (e: IllegalArgumentException) {
		Timber.w(e, "Error setting track selection")
		false
	}

	private val TrackType.exoTrackType: Int
		get() = when (this) {
			TrackType.AUDIO -> C.TRACK_TYPE_AUDIO
			TrackType.SUBTITLE -> C.TRACK_TYPE_TEXT
		}

	private val MediaStreamTrack.displayTitle: String?
		get() = when (this) {
			is MediaStreamAudioTrack -> title
			is MediaStreamSubtitleTrack -> title
			else -> null
		}

	private val MediaStreamTrack.displayLanguage: String?
		get() = when (this) {
			is MediaStreamAudioTrack -> language
			is MediaStreamSubtitleTrack -> language
			else -> null
		}

	private data class SupportedTrack(
		val groupInfo: Tracks.Group,
		val group: TrackGroup,
		val groupIndex: Int,
		val trackIndex: Int,
	)

	private data class PendingInitialTrackSelection(
		val stream: PlayableMediaStream,
		var audioStreamIndex: Int?,
		var subtitleStreamIndex: Int?,
	)

	private val ExternalSubtitle.selectionFlags: Int
		get() {
			var flags = 0
			if (isDefault) flags = flags or C.SELECTION_FLAG_DEFAULT
			if (isForced) flags = flags or C.SELECTION_FLAG_FORCED
			return flags
		}

	private inner class LiveTvMediaSourceFactory(
		private val defaultFactory: MediaSource.Factory,
		private val liveTvFactory: MediaSource.Factory,
		private val amlogicH264LiveTvFactory: MediaSource.Factory,
	) : MediaSource.Factory {
		override fun setDrmSessionManagerProvider(drmSessionManagerProvider: DrmSessionManagerProvider): MediaSource.Factory {
			defaultFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
			liveTvFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
			amlogicH264LiveTvFactory.setDrmSessionManagerProvider(drmSessionManagerProvider)
			return this
		}

		override fun setLoadErrorHandlingPolicy(loadErrorHandlingPolicy: LoadErrorHandlingPolicy): MediaSource.Factory {
			defaultFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
			liveTvFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
			amlogicH264LiveTvFactory.setLoadErrorHandlingPolicy(loadErrorHandlingPolicy)
			return this
		}

		override fun getSupportedTypes(): IntArray = defaultFactory.supportedTypes

		override fun createMediaSource(mediaItem: MediaItem): MediaSource {
			val queueEntry = mediaItem.queueEntryTag
			val isLiveTv = queueEntry?.liveStreamTargetOffset != null
			val tsExtractorFlags = if (isLiveTv) queueEntry.liveTvTsExtractorFlags(usesHardwareVideoDecoder()) else 0
			val factory = when (tsExtractorFlags) {
				DefaultTsPayloadReaderFactory.FLAG_ALLOW_NON_IDR_KEYFRAMES -> liveTvFactory
				DefaultTsPayloadReaderFactory.FLAG_DETECT_ACCESS_UNITS -> amlogicH264LiveTvFactory
				else -> defaultFactory
			}

			Timber.i(
				"Creating %s media source for mediaId=%s liveTargetOffsetMs=%s tsExtractorFlags=%s",
				if (isLiveTv) "Live TV" else "default",
				mediaItem.mediaId,
				queueEntry?.liveStreamTargetOffset?.inWholeMilliseconds?.toString() ?: "none",
				formatTsExtractorFlags(tsExtractorFlags),
			)

			return factory.createMediaSource(mediaItem).also {
				mediaSourceTsExtractorFlags[mediaItem.mediaId] = tsExtractorFlags
			}
		}
	}
}

@OptIn(UnstableApi::class)
internal fun Format?.hdrMode(): String? {
	val format = this ?: return null
	if (format.sampleMimeType == "video/dolby-vision") return format.dolbyVisionMode()

	return when (format.colorInfo?.colorTransfer) {
		C.COLOR_TRANSFER_ST2084 -> "HDR10/PQ"
		C.COLOR_TRANSFER_HLG -> "HLG"
		C.COLOR_TRANSFER_SDR -> "SDR"
		C.COLOR_TRANSFER_SRGB -> "sRGB"
		C.COLOR_TRANSFER_LINEAR -> "Linear"
		C.COLOR_TRANSFER_GAMMA_2_2 -> "Gamma 2.2"
		else -> null
	}
}

@OptIn(UnstableApi::class)
internal fun Format?.colorDetails(): Map<String, String> {
	val color = this?.colorInfo ?: return emptyMap()
	return buildMap {
		when (color.colorSpace) {
			C.COLOR_SPACE_BT601 -> "BT.601"
			C.COLOR_SPACE_BT709 -> "BT.709"
			C.COLOR_SPACE_BT2020 -> "BT.2020"
			else -> null
		}?.let { put("Color space", it) }
		when (color.colorTransfer) {
			C.COLOR_TRANSFER_ST2084 -> "PQ (ST 2084)"
			C.COLOR_TRANSFER_HLG -> "HLG"
			C.COLOR_TRANSFER_SDR -> "SDR"
			C.COLOR_TRANSFER_SRGB -> "sRGB"
			C.COLOR_TRANSFER_LINEAR -> "Linear"
			C.COLOR_TRANSFER_GAMMA_2_2 -> "Gamma 2.2"
			else -> null
		}?.let { put("Color transfer", it) }
		when (color.colorRange) {
			C.COLOR_RANGE_FULL -> "Full"
			C.COLOR_RANGE_LIMITED -> "Limited"
			else -> null
		}?.let { put("Color range", it) }
	}
}

internal fun formatExoBufferDetails(
	allocatedBytes: Long?,
	isBuffering: Boolean,
	isLoading: Boolean,
	estimatedBandwidthBytesPerSecond: Long?,
) = buildList {
	allocatedBytes?.formatBufferBytes()?.let(::add)
	when {
		isBuffering -> add("buffering")
		isLoading -> add("loading")
		allocatedBytes != null -> add("idle")
	}
	if (isBuffering || isLoading) {
		estimatedBandwidthBytesPerSecond?.formatBufferBytes()?.let { add("~$it/s") }
	}
}.joinToString(", ").takeIf(String::isNotEmpty)

private fun Format.dolbyVisionMode(): String = codecs
	?.split(',')
	?.firstNotNullOfOrNull { codec ->
		val parts = codec.trim().split('.')
		val prefix = parts.firstOrNull()
		val profile = parts.getOrNull(1)?.toIntOrNull()
		when {
			profile == null -> null
			prefix == "dav1" -> "DV AV1 P$profile"
			prefix?.startsWith("dv") == true -> "DV P$profile"
			else -> null
		}
	}
	?: "Dolby Vision"
