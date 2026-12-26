package org.jellyfin.playback.mpv

import android.content.Context
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import `is`.xyz.mpv.ObservedProperties
import io.github.thor2002ro.libdovi.DoviBridge
import io.github.thor2002ro.libdovi.DoviException
import io.github.thor2002ro.libdovi.DoviMpvSession
import io.github.thor2002ro.libdovi.DoviStatus
import io.github.thor2002ro.libdovi.DoviTransformObservation
import io.github.thor2002ro.libdovi.DoviTransformRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import org.jellyfin.playback.core.PlaybackBufferOptions
import org.jellyfin.playback.core.playbackCacheCeiling
import org.jellyfin.playback.core.backend.BasePlayerBackend
import org.jellyfin.playback.core.backend.HARDWARE_VIDEO_DECODER_ERROR_CODE
import org.jellyfin.playback.core.backend.PlaybackError
import org.jellyfin.playback.core.backend.PlaybackErrorOrigin
import org.jellyfin.playback.core.backend.activate
import org.jellyfin.playback.core.backend.PlayerBackendEventListener
import org.jellyfin.playback.core.backend.PlayerTrack
import org.jellyfin.playback.core.backend.TrackSelectionBackend
import org.jellyfin.playback.core.backend.TrackType
import org.jellyfin.playback.core.backend.VideoDecoderOption
import org.jellyfin.playback.core.font.SubtitleFontProvider
import org.jellyfin.playback.core.mediastream.ExternalSubtitle
import org.jellyfin.playback.core.mediastream.MediaConversionMethod
import org.jellyfin.playback.core.mediastream.MediaStream
import org.jellyfin.playback.core.mediastream.MediaStreamAudioTrack
import org.jellyfin.playback.core.mediastream.MediaStreamSubtitleTrack
import org.jellyfin.playback.core.mediastream.MediaStreamTrack
import org.jellyfin.playback.core.mediastream.MediaStreamVideoTrack
import org.jellyfin.playback.core.mediastream.PlayableMediaStream
import org.jellyfin.playback.core.mediastream.allowsLocalSubtitleDisable
import org.jellyfin.playback.core.mediastream.allowsLocalTrackSelection
import org.jellyfin.playback.core.mediastream.mediaStream
import org.jellyfin.playback.core.mediastream.startPosition
import org.jellyfin.playback.core.mediastream.totalBitrate
import org.jellyfin.playback.core.model.PlayState
import org.jellyfin.playback.core.model.PlaybackFrameStats
import org.jellyfin.playback.core.model.formatBufferBytes
import org.jellyfin.playback.core.model.PositionInfo
import org.jellyfin.playback.core.model.VideoGeometry
import org.jellyfin.playback.core.model.VideoOutputTransform
import org.jellyfin.playback.core.queue.QueueEntry
import org.jellyfin.playback.core.queue.isLiveTv
import org.jellyfin.playback.core.support.PlaySupportReport
import org.jellyfin.playback.core.timedevent.TimedEvent
import org.jellyfin.playback.core.timedevent.TimedEventTracker
import org.jellyfin.playback.core.ui.PlayerSubtitleStyle
import org.jellyfin.playback.core.ui.PlayerSubtitleView
import org.jellyfin.playback.core.ui.PlayerSurfaceView
import org.jellyfin.playback.dovi.DOVI_VIDEO_DECODER_ERROR_CODE
import org.jellyfin.playback.dovi.doviDecision
import org.jellyfin.playback.dovi.requiresHardwareVideoDecoder
import org.jellyfin.playback.dovi.toPlaybackDoviTransformStats
import timber.log.Timber
import java.io.File
import java.util.Locale
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import kotlin.math.roundToInt
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

internal fun shouldSelectExternalSubtitle(
	subtitle: ExternalSubtitle,
	selectedSubtitleStreamIndex: Int?,
) = when (selectedSubtitleStreamIndex) {
	null -> subtitle.isDefault
	else -> subtitle.index == selectedSubtitleStreamIndex
}

internal fun PlayableMediaStream.mpvSourceTracks(type: TrackType): List<MediaStreamTrack> = when (type) {
	TrackType.AUDIO -> tracks.filterIsInstance<MediaStreamAudioTrack>()
	TrackType.SUBTITLE -> {
		val subtitles = tracks.filterIsInstance<MediaStreamSubtitleTrack>()
		subtitles.filterNot { it.isExternal } + externalSubtitles.sortedBy { it.index }.mapNotNull { external ->
			subtitles.firstOrNull { subtitle -> subtitle.isExternal && subtitle.index == external.index }
		}
	}
}

internal fun libMPVCommandSucceeded(result: MPVNode?): Boolean = result != null

internal fun Map<String, MPVNode>.mpvTrackTitle(): String? =
	this["title"]?.asString()?.takeUnless(String::isBlank)
		?: this["metadata"]?.asMap()?.get("name")?.asString()?.takeUnless(String::isBlank)

internal fun doviMpvPlaybackErrorCode(status: DoviStatus): String? =
	status.takeUnless { it == DoviStatus.OK }?.let { "DOVI_TRANSFORMATION_FAILED_${it.name}" }

internal fun shouldRejectDoviMpvSoftwareFallback(
	hasActiveDoviDecision: Boolean,
	videoLoaded: Boolean,
	hardwareDecoder: String?,
): Boolean = hasActiveDoviDecision &&
	videoLoaded &&
	hardwareDecoder.equals("no", ignoreCase = true)

internal fun isDoviMpvVideoDecoderErrorLog(prefix: String, level: Int): Boolean =
	level <= MPV.mpvLogLevel.MPV_LOG_LEVEL_ERROR &&
		(prefix.equals("vd", ignoreCase = true) || prefix.startsWith("vd/", ignoreCase = true))

internal fun retainDoviMpvDecoderFailureObservation(observed: Boolean, hardwareDecoder: String?): Boolean =
	observed && (hardwareDecoder.isNullOrBlank() || hardwareDecoder.equals("no", ignoreCase = true))

internal fun shouldReportDoviMpvDecoderFailureOnEnd(
	hasActiveDoviDecision: Boolean,
	reason: String,
	decoderFailureObserved: Boolean,
	hardwareDecoder: String?,
): Boolean = hasActiveDoviDecision &&
	reason == "error" && (
		hardwareDecoder.equals("no", ignoreCase = true) ||
			retainDoviMpvDecoderFailureObservation(decoderFailureObserved, hardwareDecoder)
		)

internal class DoviMpvRequestSession(
	private val isAvailable: () -> Boolean,
	private val publishRequest: (DoviTransformRequest?) -> DoviMpvSession,
	private val resetError: (DoviMpvSession) -> Unit,
	private val consumeError: (DoviMpvSession) -> DoviStatus,
	private val getTransformObservation: (DoviMpvSession) -> DoviTransformObservation?,
) {
	private var activeSession: DoviMpvSession? = null
	private var activeObservation: DoviTransformObservation? = null

	fun prepare(request: DoviTransformRequest?) {
		activeSession = null
		activeObservation = null
		try {
			if (!isAvailable()) {
				check(request == null) { "Dolby Vision transformation bridge is unavailable" }
				return
			}
			val session = publishRequest(request)
			resetError(session)
			if (request != null) activeSession = session
		} catch (error: Exception) {
			clear()
			throw error
		}
	}

	fun transformObservation(): DoviTransformObservation? {
		activeObservation?.let { return it }
		return activeSession?.let(getTransformObservation)?.also { activeObservation = it }
	}

	fun consumeErrorCodeAndClear(): String? = try {
		activeSession?.let(consumeError)?.let(::doviMpvPlaybackErrorCode)
	} catch (error: DoviException) {
		doviMpvPlaybackErrorCode(error.status)
	} catch (_: Exception) {
		doviMpvPlaybackErrorCode(DoviStatus.INTERNAL_ERROR)
	} finally {
		clear()
	}

	fun clear() {
		activeSession = null
		activeObservation = null
		runCatching {
			if (isAvailable()) publishRequest(null)
		}
	}
}

internal enum class DoviMpvEndAction { IGNORE, REDIRECT, FINISH }

internal fun doviMpvEndAction(
	eventEntryId: Long?,
	activeEntryId: Long?,
	loadRequested: Boolean,
	reason: String,
	hasCurrentStream: Boolean,
	hasTerminalState: Boolean,
): DoviMpvEndAction = when {
	eventEntryId != null && activeEntryId != null && eventEntryId != activeEntryId -> DoviMpvEndAction.IGNORE
	loadRequested -> DoviMpvEndAction.IGNORE
	reason == "stop" && hasCurrentStream && !hasTerminalState -> DoviMpvEndAction.IGNORE
	reason == "redirect" -> DoviMpvEndAction.REDIRECT
	else -> DoviMpvEndAction.FINISH
}

internal data class LibMPVTrack(
	val id: Int,
	val type: TrackType,
	val title: String?,
	val language: String?,
	val codec: String?,
	val isSelected: Boolean,
	val isExternal: Boolean,
	val externalFilename: String?,
	val sourceChannels: Int?,
)

class LibMPVBackend(
	context: Context,
	private val videoDecoderProvider: (() -> LibMPVVideoDecoder)? = null,
	private val playbackOptionsProvider: (() -> LibMPVPlaybackOptions)? = null,
	private val gpuApiVersionProvider: (String) -> String? = { null },
	private val languageMatcher: ((String?, String?) -> Boolean)? = null,
	subtitleClient: () -> OkHttpClient = { OkHttpClient() },
) : BasePlayerBackend(), TrackSelectionBackend, SurfaceHolder.Callback {
	private companion object {
		const val TICK_INTERVAL_MS = 250L
		const val SUBTITLE_OVERLAY_INTERVAL_MS = 33L
		// Serial creation also protects the dependency's shared JNI/config setup.
		val playerWorker = Executors.newSingleThreadExecutor { task ->
			Thread(task, "mpv-player-setup").apply { isDaemon = true }
		}
	}

	override val reportsBufferedPosition = true
	override val supportsInteractiveScrubbing = true
	override val supportsSubtitleTimingSpeed = true

	var videoDecoder = videoDecoderProvider?.invoke() ?: LibMPVVideoDecoder.AUTOMATIC
		private set
	private var forcedVideoDecoder: LibMPVVideoDecoder? = null
	private val doviRequestSession = DoviMpvRequestSession(
		isAvailable = DoviBridge::isAvailable,
		publishRequest = DoviBridge::setMpvRequest,
		resetError = DoviBridge::resetMpvError,
		consumeError = DoviBridge::consumeMpvError,
		getTransformObservation = DoviBridge::getMpvTransformObservation,
	)
	private val effectiveVideoDecoder: LibMPVVideoDecoder
		get() = effectiveLibMPVVideoDecoder(
			configured = videoDecoder,
			forced = forcedVideoDecoder,
			softwareForLiveTv = playbackOptions.softwareDecodingForLiveTv,
			isLiveTv = currentStream?.queueEntry?.isLiveTv == true,
			videoPreset = playbackOptions.videoPreset,
		).forDoviPlayback(hasActiveDoviHardwareRoute())
	private var playbackOptions = playbackOptionsProvider?.invoke() ?: LibMPVPlaybackOptions.DEFAULT
	private val vulkanSupported = isLibMPVVulkanSupported(context)
	private val requestedGpuApi: String
		get() = if (playbackOptions.videoPreset == LibMPVVideoPreset.OPTIMIZED_8K) "opengl" else playbackOptions.gpuApi
	private val effectiveVideoDecoderValue: String
		get() = effectiveVideoDecoder.mpvValue
	private val effectiveVideoOutput: String
		get() {
			val videoTrack = currentStream?.tracks?.filterIsInstance<MediaStreamVideoTrack>()?.firstOrNull()
			return effectiveLibMPVVideoOutput(
				configured = playbackOptions.videoOutput,
				decoder = effectiveVideoDecoder,
				videoRange = videoTrack?.videoRange,
				videoWidth = videoTrack?.width ?: 0,
				videoHeight = videoTrack?.height ?: 0,
				videoFrameRate = videoTrack?.realFrameRate,
				videoMetadataDescribesOutput = currentStream?.conversionMethod != MediaConversionMethod.Transcode,
			)
		}
	private val usesNativeSubtitleOverlay: Boolean
		get() = shouldUseNativeSubtitleOverlay(
			videoOutput = effectiveVideoOutput,
			hasSelectedSubtitle = tracks.any { track -> track.type == TrackType.SUBTITLE && track.isSelected },
		)

	override val videoDecoderOptions = LibMPVVideoDecoder.entries.map { decoder ->
		VideoDecoderOption(id = decoder.name, label = decoder.label)
	}
	override val selectedVideoDecoderOption: VideoDecoderOption
		get() = requireNotNull(effectiveVideoDecoder.toOption())
	override val forcedVideoDecoderOption: VideoDecoderOption?
		get() = forcedVideoDecoder?.toOption()

	private val appContext = context.applicationContext
	private val isNvidiaDevice = isLibMPVNvidiaDevice()
	private val presetDirectory = appContext.filesDir.resolve("mpv-presets")
	private val handler = Handler(Looper.getMainLooper())
	private val commandRequests = LibMPVCommandRequests()
	private val subtitleOverlayScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
	private val playerLock = Any()
	private lateinit var player: MPV
	@Volatile
	private var playerReady = false
	@Volatile
	private var playerSetup = CompletableFuture.completedFuture(Unit)
	private var pendingInstanceOptions: Map<String, String>? = null
	private val emptyProperties = ObservedProperties()
	private val playerLoader = LibMPVPlayerLoader<MPV>(playerWorker, { handler.post(it) }) { target ->
		synchronized(playerLock) {
			runCatching { target.close() }
				.onFailure { error -> Timber.w(error, "Unable to destroy MPV instance cleanly") }
		}
	}
	private var playerObserver: MPV.EventObserver? = null
	@Volatile
	private var released = false
	private val playerLogObserver = object : MPV.LogObserver {
		override fun logMessage(prefix: String, level: Int, text: String) {
			val message = text.trim()
			if (message.isEmpty()) return
			val source = prefix.takeIf(String::isNotBlank)?.let { "[$it] " }.orEmpty()
			when {
				level <= MPV.mpvLogLevel.MPV_LOG_LEVEL_ERROR -> Timber.e("MPV %s%s", source, message)
				level <= MPV.mpvLogLevel.MPV_LOG_LEVEL_WARN -> Timber.w("MPV %s%s", source, message)
				level <= MPV.mpvLogLevel.MPV_LOG_LEVEL_INFO -> Timber.i("MPV %s%s", source, message)
				else -> Timber.d("MPV %s%s", source, message)
			}
			if (prefix == "ao/audiotrack") {
				val generation = playerGeneration
				when {
					message.startsWith("requested format:") -> onPlayerEvent(generation) {
						openingPassthroughCodec = when (val format = message.substringAfterLast(' ')) {
							"spdif-dtshd" -> "dts-hd"
							"spdif-ac3", "spdif-eac3", "spdif-dts", "spdif-truehd" -> format.removePrefix("spdif-")
							else -> null
						}
					}
					level <= MPV.mpvLogLevel.MPV_LOG_LEVEL_ERROR && "AudioTrack Init failed" in message ->
						onPlayerEvent(generation, ::retryRejectedPassthrough)
				}
			}
			if (isDoviMpvVideoDecoderErrorLog(prefix, level)) {
				val generation = playerGeneration
				onPlayerEvent(generation) {
					if (hasActiveDoviHardwareRoute()) doviVideoDecoderFailureObserved = true
					hardwareVideoDecoderFailureObserved = true
				}
			}
		}
	}
	@Volatile
	private var playerGeneration = 0L
	private var appliedInstanceOptions = emptyMap<String, String>()
	private var appliedGpuApi = requestedGpuApi
	private val timedEvents = TimedEventTracker()

	private var bufferOptions = PlaybackBufferOptions()
	private var currentStream: PlayableMediaStream? = null
	private var openingPassthroughCodec: String? = null
	private var passthroughRetryItem: QueueEntry? = null
	private var rejectedPassthroughCodec: String? = null
	private var surfaceView: PlayerSurfaceView? = null
	private var surfaceHolder: SurfaceHolder? = null
	private var surfaceAttached = false
	private var subtitleView: PlayerSubtitleView? = null
	private var nativeSubtitleView: LibMPVSubtitleOverlayView? = null
	private var nativeSubtitleJob: Job? = null
	private var subtitleStyle: PlayerSubtitleStyle? = null
	private val subtitleLayoutListener = View.OnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
		if (bottom - top != oldBottom - oldTop) applySubtitleStyle(subtitleStyle)
	}
	private var subtitleTimingOffset = Duration.ZERO
	private var subtitleTimingSpeed = 1f
	@Volatile
	private var nativeSubtitleModeActive = false
	private var playbackSpeed = 1f
	private var lastTickPosition = Duration.ZERO
	private var lastPositionInfo = PositionInfo.EMPTY
	private var initialStartPosition = Duration.ZERO
	private var endReported = false
	private var externalSubtitlesAdded = false
	private var pendingExternalIndex: Int? = null
	private val downloads = SubtitleDownloads(subtitleOverlayScope, subtitleClient)
	private val subtitleFiles = mutableMapOf<Int, File>()
	private var pendingSidRequest: Long? = null
	private val pendingAdds = mutableMapOf<Long, Int>()
	private var loadRequested = false
	private var activePlaylistEntryId: Long? = null
	private var fileLoaded = false
	private var playbackRestarted = false
	private var doviVideoDecoderFailureObserved = false
	private var hardwareVideoDecoderFailureObserved = false
	private var doviHardwareFailureReported = false
	private var isPaused = true
	// Native startup notifications describe the new instance, not the requested playback state.
	private var requestedPaused = true
	private var pausedForCache = false
	private var seeking = false
	private val scrubbing = LibMPVScrubState()
	private var rebufferWaitSeconds: Double? = null
	private var terminalState: PlayState? = PlayState.STOPPED
	private var playbackErrorOrigin: PlaybackErrorOrigin? = null
	private var lastReportedState: PlayState? = null
	private var shieldFallback: LibMPVShieldFallback? = null
	private val nvidiaFallbackResync = LibMPVNvidiaFallbackResyncState()
	private val appliedNvidiaFallbackOptions = mutableSetOf<String>()
	private var tracks = emptyList<LibMPVTrack>()
	private var audioSources = emptyMap<Int, MediaStreamAudioTrack>()
	private var embeddedSubtitleSources = emptyMap<Int, MediaStreamSubtitleTrack>()
	private var notifiedTracks = emptyList<LibMPVTrack>()
	private val pendingInitialTrackTypes = mutableSetOf<TrackType>()
	private val appliedPresetOptions = mutableSetOf<String>()
	private val appliedCustomOptions = mutableSetOf<String>()
	private val observedProperties get() = if (playerReady) player.cachedProperties else emptyProperties
	private val videoOutput = MPVVideoOutput { aspectRatio ->
		setProperty("video-aspect-override", aspectRatio)
	}

	private val tick = object : Runnable {
		override fun run() {
			if (resolvePlayState() != PlayState.PLAYING) return
			val position = getPositionInfo()
			timedEvents.advance(lastTickPosition, position.active, position.duration, natural = true)
			lastTickPosition = position.active
			handler.postDelayed(this, TICK_INTERVAL_MS)
		}
	}

	init {
		ensureInstanceOptions()
	}

	private fun currentCustomOptions(): Map<String, String> = playbackOptions.customOptions
		.filterKeys { option -> !isLibMPVOptionManagedByJellyfin(option) }

	private fun currentInstanceOptions(): LinkedHashMap<String, String> = linkedMapOf(
		"config" to "no",
		"gpu-shader-cache-dir" to appContext.cacheDir.absolutePath,
		"icc-cache-dir" to appContext.cacheDir.absolutePath,
		"sub-font-provider" to "fontconfig",
		"embeddedfonts" to "yes",
		// Jellyfin reuses one backend for the full queue, so keep libMPV alive after EOF.
		"idle" to "yes",
		"osc" to "no",
		"osd-level" to "0",
		"sub-auto" to "no",
		"audio-file-auto" to "no",
		"gapless-audio" to "no",
		"cover-art-auto" to "no",
		"autoload-files" to "no",
		"ytdl" to "no",
		"keep-open" to "no",
		"force-window" to "no",
		"input-default-bindings" to "no",
		"input-builtin-bindings" to "no",
		"input-vo-keyboard" to "no",
		"terminal" to "no",
	).apply {
		putAll(playbackOptions.runtimeOptions(presetDirectory, vulkanSupported, effectiveVideoOutput, effectiveVideoDecoderValue))
	}

	private fun createPlayer(options: Map<String, String>): MPV {
		SubtitleFontProvider.initialize(appContext)
		presetDirectory.mkdirs()
		BUNDLED_PRESET_SHADERS.forEach { name ->
			appContext.assets.open("mpv-anime/shaders/$name").use { input ->
				presetDirectory.resolve(name).outputStream().use(input::copyTo)
			}
		}
		return MPV(appContext, options = options)
	}

	private fun setStartupOption(target: MPV, name: String, value: String) {
		runCatching { target.setOptionString(name, value) }
			.onSuccess { result ->
				if (result < 0) Timber.w("MPV rejected startup option %s=%s with code %d", name, value, result)
			}
			.onFailure { error -> Timber.w(error, "Unable to set MPV startup option %s=%s", name, value) }
	}

	private fun finishPlayerSetup(target: MPV) {
		val generation = ++playerGeneration
		val observer = PlayerObserver(generation)
		playerObserver = observer
		target.addObserver(observer)
		target.addLogObserver(playerLogObserver)
		observeProperties(target)

		// Match BaseMPVView: keep the VO dormant until a valid Android surface exists.
		setStartupOption(target, "force-window", "no")
		appliedPresetOptions.clear()
		appliedPresetOptions += currentPresetOptions().keys
		appliedCustomOptions.clear()
		appliedCustomOptions += currentCustomOptions().keys
		applySubtitleStyle(subtitleStyle)
		applySubtitleTiming()
		applyPlaybackSpeed()
		videoOutput.reapply()

		surfaceHolder?.takeIf { holder -> holder.surface.isValid }?.let(::attachSurface)
	}

	private fun ensureInstanceOptions(forceRecreate: Boolean = false) {
		if (released) return
		val desiredOptions = currentInstanceOptions()
		if (pendingInstanceOptions == desiredOptions) return
		if (forceRecreate || !playerReady || desiredOptions != appliedInstanceOptions) {
			recreatePlayer(desiredOptions)
		} else {
			appliedGpuApi = requestedGpuApi
		}
	}

	private fun recreatePlayer(desiredOptions: Map<String, String>) {
		// Retain the old handle until a replacement has initialized successfully.
		val previousSetup = playerSetup
		playerSetup = CompletableFuture()
		previousSetup.complete(Unit)
		handler.removeCallbacks(tick)
		stopNativeSubtitleOverlay()
		playerGeneration++
		if (::player.isInitialized) {
			playerObserver?.let(player::removeObserver)
			player.command("stop")
		}
		playerReady = false
		pendingInstanceOptions = LinkedHashMap(desiredOptions)
		playerLoader.load({ createPlayer(desiredOptions) }, { replacement ->
			handler.removeCallbacks(tick)
			stopNativeSubtitleOverlay()
			playerGeneration++
			if (::player.isInitialized) {
				val previous = player
				detachSurface(previous)
				playerObserver?.let(previous::removeObserver)
				previous.removeLogObserver(playerLogObserver)
				playerLoader.retire(previous)
			}
			player = replacement
			playerReady = true
			pendingInstanceOptions = null
			surroundBoostFilter = null
			surroundBoostRequest = null
			playerObserver = null
			appliedInstanceOptions = LinkedHashMap(desiredOptions)
			appliedGpuApi = requestedGpuApi
			surfaceAttached = false
			finishPlayerSetup(replacement)
			if (loadRequested) currentStream?.let(::queueMediaLoad)
			playerSetup.complete(Unit)
		}, { error ->
			pendingInstanceOptions = null
			playerSetup.completeExceptionally(error)
			Timber.e(error, "Unable to initialize MPV")
			handlePlaybackError("Unable to initialize MPV: ${error.message}")
		})
	}

	private inner class PlayerObserver(
		private val generation: Long,
	) : MPV.EventObserver {
		override fun eventProperty(property: String) {
			if (property == VIDEO_TRANSFER_PROPERTY) onPlayerEvent(generation) { reportVideoDynamicRange() }
		}

		override fun eventProperty(property: String, value: Long) = Unit

		override fun eventProperty(property: String, value: Boolean) =
			handleEventProperty(generation, property, value)

		override fun eventProperty(property: String, value: String) {
			if (property == VIDEO_TRANSFER_PROPERTY) onPlayerEvent(generation) { reportVideoDynamicRange() }
			if (property == "hwdec-current") handleEventProperty(generation, property, value)
		}

		override fun eventProperty(property: String, value: Double) = Unit

		override fun eventProperty(property: String, value: MPVNode) {
			when (property) {
				"audio-out-params", "audio-params", "track-list", "video-dec-params" ->
					handleEventProperty(generation, property, value)
			}
		}

		override fun event(eventId: Int, data: MPVNode) = handleEvent(generation, eventId, data)
	}

	private fun observeProperties(target: MPV) {
		target.observeProperty("audio-out-params", MPV.mpvFormat.MPV_FORMAT_NODE)
		target.observeProperty("audio-params", MPV.mpvFormat.MPV_FORMAT_NODE)
		target.observeProperty("pause", MPV.mpvFormat.MPV_FORMAT_FLAG)
		target.observeProperty("paused-for-cache", MPV.mpvFormat.MPV_FORMAT_FLAG)
		target.observeProperty("seeking", MPV.mpvFormat.MPV_FORMAT_FLAG)
		target.observeProperty("eof-reached", MPV.mpvFormat.MPV_FORMAT_FLAG)
		target.observeProperty("track-list", MPV.mpvFormat.MPV_FORMAT_NODE)
		target.observeProperty(VIDEO_TRANSFER_PROPERTY, MPV.mpvFormat.MPV_FORMAT_STRING)
		target.observeProperty("video-dec-params", MPV.mpvFormat.MPV_FORMAT_NODE)
		target.observeProperty("hwdec-current", MPV.mpvFormat.MPV_FORMAT_STRING)
		target.observePlaybackProperties()
	}

	private var surroundBoostFilter: String? = null
	private var surroundBoostRequest: String? = null

	private fun updateSurroundVolumeBoost() {
		if (playbackOptions.surroundVolumeBoost <= 0 || !fileLoaded || terminalState != null) {
			setSurroundBoostFilter(null)
			return
		}
		val format = runCatching { player.getPropertyString("audio-out-params/format") }.getOrNull()
		val channels = tracks.firstOrNull { it.type == TrackType.AUDIO && it.isSelected }?.sourceChannels?.takeIf { it > 0 }
			?: runCatching { player.getPropertyNode("audio-params")?.get("channel-count")?.asInt()?.toInt() }.getOrNull()
		val desired = mpvSurroundBoostFilter(playbackOptions.surroundVolumeBoost, channels, format)
		setSurroundBoostFilter(desired)
	}

	private fun setSurroundBoostFilter(filter: String?) {
		if (filter == surroundBoostRequest) return
		surroundBoostRequest = filter
		if (filter == surroundBoostFilter) return
		val changed = if (filter == null) {
			runCommand("af", "remove", "@jellyfin-surround-boost")
		} else {
			runCommand("af", "add", filter)
		}
		if (changed) surroundBoostFilter = filter
	}

	override fun supportsStream(stream: MediaStream): PlaySupportReport = object : PlaySupportReport {
		override val canPlay = true
	}

	override fun setListener(eventListener: PlayerBackendEventListener?) {
		super.setListener(eventListener)
		publishPlayState(force = true)
	}

	override fun setSurfaceView(surfaceView: PlayerSurfaceView?) {
		if (this.surfaceView === surfaceView) return

		surfaceHolder?.removeCallback(this)
		detachSurface()
		this.surfaceView = surfaceView
		surfaceHolder = surfaceView?.surface?.holder?.also { holder ->
			holder.addCallback(this)
			if (holder.surface.isValid) attachSurface(holder)
		}
	}

	override fun surfaceCreated(holder: SurfaceHolder) {
		if (holder === surfaceHolder) attachSurface(holder)
	}

	override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
		if (holder !== surfaceHolder) return
		if (!surfaceAttached) attachSurface(holder)
		updateSurfaceSize(width, height)
	}

	override fun surfaceDestroyed(holder: SurfaceHolder) {
		if (holder === surfaceHolder) detachSurface()
	}

	private fun attachSurface(holder: SurfaceHolder) {
		if (!playerReady || !holder.surface.isValid) return
		val target = player
		if (surfaceAttached) detachSurface(target)
		val surface = holder.surface
		val videoOutput = effectiveVideoOutput
		val frame = holder.surfaceFrame
		val width = frame.width()
		val height = frame.height()
		val generation = playerGeneration
		surfaceAttached = true
		playerLoader.execute {
			runCatching {
				if (surface.isValid) {
					target.attachSurface(surface)
					target.setPropertyString("force-window", "yes")
					target.setPropertyString("vo", videoOutput)
					updateSurfaceSize(width, height, target)
				}
			}.onFailure { error ->
				Timber.e(error, "Unable to attach MPV video surface")
				onPlayerEvent(generation) {
					surfaceAttached = false
					handlePlaybackError("Unable to attach MPV video surface")
				}
			}
		}
	}

	private fun detachSurface(target: MPV? = if (::player.isInitialized) player else null) {
		if (!surfaceAttached || target == null) return
		playerLoader.execute {
			runCatching {
				target.setPropertyString("vo", "null")
				target.setPropertyString("force-window", "no")
				target.detachSurface()
			}.onFailure { error ->
				Timber.w(error, "Unable to detach MPV video surface cleanly")
			}
		}
		surfaceAttached = false
	}

	private fun updateSurfaceSize(width: Int, height: Int, target: MPV? = if (playerReady) player else null) {
		if (width <= 0 || height <= 0 || target == null) return
		runCatching { target.setPropertyString("android-surface-size", "${width}x${height}") }
			.onFailure { error -> Timber.w(error, "Unable to update MPV surface size") }
	}

	override fun setSubtitleView(surfaceView: PlayerSubtitleView?) {
		subtitleView?.onSubtitleStyleChanged = null
		subtitleView?.removeOnLayoutChangeListener(subtitleLayoutListener)
		(nativeSubtitleView?.parent as? ViewGroup)?.removeView(nativeSubtitleView)
		subtitleView = surfaceView
		subtitleStyle = surfaceView?.subtitleStyle
		nativeSubtitleView = surfaceView?.let { host ->
			LibMPVSubtitleOverlayView(host.context).also { overlay ->
				host.addView(
					overlay,
					ViewGroup.LayoutParams(
						ViewGroup.LayoutParams.MATCH_PARENT,
						ViewGroup.LayoutParams.MATCH_PARENT,
					),
				)
			}
		}
		surfaceView?.onSubtitleStyleChanged = { style -> applySubtitleStyle(style) }
		surfaceView?.addOnLayoutChangeListener(subtitleLayoutListener)
		applySubtitleStyle(subtitleStyle)
		updateNativeSubtitleOverlayMode()
	}

	override fun setVideoOutputTransform(transform: VideoOutputTransform) {
		videoOutput.apply(transform)
	}

	private fun applySubtitleStyle(style: PlayerSubtitleStyle?) {
		if (style == null) return
		subtitleStyle = style
		val context = subtitleView?.context ?: appContext
		val density = context.resources.displayMetrics.density
		val fontMetrics = Paint().apply {
			typeface = SubtitleFontProvider.typeface(context, style.textWeight)
			textSize = 1f
		}.fontMetrics
		setProperty("sub-ass-override", playbackOptions.subtitleAssOverride)
		// Android sizes the em; libass sizes the ascender/descender span. Use
		// physical pixels so window resolution does not change the selected dp size.
		setProperty("sub-scale-by-window", "no")
		setProperty("sub-scale-with-window", "yes")
		setProperty("sub-font-size", mpvSubtitleFontSize(style.textSizeDp, density, fontMetrics.descent - fontMetrics.ascent).toString())
		setProperty("sub-bold", if (style.textWeight >= 600) "yes" else "no")
		setProperty("sub-color", style.textColor.mpvColor())
		setProperty("sub-back-color", style.backgroundColor.mpvColor())
		setProperty("sub-outline-color", style.edgeColor.mpvColor())
		setProperty("sub-outline-size", mpvSubtitleOutlineSize(density).toString())
		setProperty("sub-shadow-offset", "0")
		setProperty(
			"sub-border-style",
			if (style.backgroundColor.alpha() > 0) "background-box" else "outline-and-shadow",
		)
		val canvasHeight = subtitleView?.height?.takeIf { it > 0 } ?: context.resources.displayMetrics.heightPixels
		setProperty("sub-margin-y", mpvSubtitleMarginY(style.bottomPaddingFraction, canvasHeight).toString())
	}

	private fun updateNativeSubtitleOverlayMode() {
		val active = usesNativeSubtitleOverlay && fileLoaded && nativeSubtitleView != null
		val changed = libMPVSubtitleOverlayModeChanged(nativeSubtitleModeActive, active)
		nativeSubtitleModeActive = active
		if (active) {
			if (changed) runCommand("set", "sub-visibility", "yes")
			if (nativeSubtitleJob?.isActive != true) startNativeSubtitleOverlay()
		} else if (changed) {
			stopNativeSubtitleOverlay()
		}
	}

	private fun startNativeSubtitleOverlay() {
		if (!playerReady) return
		nativeSubtitleJob?.cancel()
		val target = player
		val generation = playerGeneration
		nativeSubtitleJob = subtitleOverlayScope.launch {
			var previousChangeId = 0L
			while (isActive && generation == playerGeneration && nativeSubtitleModeActive) {
				val overlay = nativeSubtitleView ?: break
				if (overlay.width <= 0 || overlay.height <= 0) {
					delay(SUBTITLE_OVERLAY_INTERVAL_MS)
					continue
				}
				val node = runCatching {
					readLibMPVSubtitleOverlay(playerLock, { isActive && generation == playerGeneration && nativeSubtitleModeActive }) {
						target.commandNode(
							"subtitle-overlay-raw",
							previousChangeId.toString(),
							overlay.width.toString(),
							overlay.height.toString(),
						)
					}
				}.onFailure { error ->
					Timber.e(error, "Unable to read MPV subtitle overlay")
				}.getOrNull()
				if (!isActive || generation != playerGeneration || !nativeSubtitleModeActive) break
				val update = parseLibMPVSubtitleOverlay(node, previousChangeId)
				if (update == null) {
					Timber.e("MPV subtitle overlay command returned invalid data")
					withContext(Dispatchers.Main.immediate) { nativeSubtitleView?.clear() }
					break
				}
				when (update) {
					LibMPVSubtitleOverlayUpdate.Unchanged -> Unit
					is LibMPVSubtitleOverlayUpdate.Clear -> previousChangeId = update.changeId
					is LibMPVSubtitleOverlayUpdate.Frame -> previousChangeId = update.changeId
				}
				if (update !== LibMPVSubtitleOverlayUpdate.Unchanged) {
					withContext(Dispatchers.Main.immediate) { nativeSubtitleView?.applyUpdate(update) }
				}
				delay(SUBTITLE_OVERLAY_INTERVAL_MS)
			}
		}
	}

	private fun stopNativeSubtitleOverlay() {
		nativeSubtitleJob?.cancel()
		nativeSubtitleJob = null
		nativeSubtitleView?.clear()
	}

	override fun prepareItem(item: QueueEntry) = Unit

	override fun playItem(item: QueueEntry) {
		val stream = requireNotNull(item.mediaStream)
		if (stream == currentStream && terminalState == null) return play()
		setMedia(stream)
	}

	override fun replaceItem(item: QueueEntry) {
		setMedia(requireNotNull(item.mediaStream))
	}

	private fun retryRejectedPassthrough() {
		val codec = openingPassthroughCodec ?: return
		openingPassthroughCodec = null
		val stream = currentStream ?: return
		if (playbackRestarted || terminalState != null || passthroughRetryItem === stream.queueEntry) return

		passthroughRetryItem = stream.queueEntry
		rejectedPassthroughCodec = codec
		Timber.w("Retrying MPV startup after %s passthrough rejection", codec)
		setMedia(stream, retryStart = initialStartPosition)
	}

	private fun setMedia(stream: PlayableMediaStream, retryStart: Duration? = null) {
		currentStream?.takeIf { it !== stream }?.let { previous ->
			listener?.onMediaStreamReplaced(previous, getPositionInfo().active)
		}
		doviRequestSession.clear()
		cancelNvidiaFallbackResync(restorePlayback = false)
		stopNativeSubtitleOverlay()
		clearVideoGeometry()
		val forceRecreate = retryStart != null || currentStream?.queueEntry !== stream.queueEntry
		openingPassthroughCodec = null
		if (passthroughRetryItem !== stream.queueEntry) {
			passthroughRetryItem = null
			rejectedPassthroughCodec = null
		}
		currentStream = stream
		playbackErrorOrigin = stream.errorOrigin
		playbackErrorOrigin?.activate()
		// The backend can be reused without onActivated(), including after visiting
		// settings. Refresh before creating or configuring the next native player.
		videoDecoder = videoDecoderProvider?.invoke() ?: videoDecoder
		playbackOptions = playbackOptionsProvider?.invoke() ?: playbackOptions
		scrubbing.reset()
		endReported = false
		externalSubtitlesAdded = false
		resetSubtitleLoads()
		loadRequested = true
		activePlaylistEntryId = null
		fileLoaded = false
		reportVideoDynamicRange()
		playbackRestarted = false
		doviVideoDecoderFailureObserved = false
		hardwareVideoDecoderFailureObserved = false
		doviHardwareFailureReported = false
		isPaused = false
		requestedPaused = false
		pausedForCache = false
		seeking = false
		terminalState = null
		tracks = emptyList()
		audioSources = emptyMap()
		embeddedSubtitleSources = emptyMap()
		notifiedTracks = emptyList()
		pendingInitialTrackTypes.clear()
		if (stream.conversionMethod == MediaConversionMethod.None) {
			if (stream.selectedAudioStreamIndex != null) pendingInitialTrackTypes += TrackType.AUDIO
			if (stream.selectedSubtitleStreamIndex != null) pendingInitialTrackTypes += TrackType.SUBTITLE
		}
		val startPosition = retryStart ?: stream.queueEntry.startPosition ?: Duration.ZERO
		// The queue clears its one-shot position before our deferred load runs.
		initialStartPosition = startPosition
		observedProperties.clear("time-pos", "duration", "demuxer-cache-time", "demuxer-cache-duration", "seekable")
		lastPositionInfo = PositionInfo(startPosition, startPosition, Duration.ZERO)
		lastTickPosition = startPosition
		listener?.onSubtitleTimingOffsetSupportChange(true)
		publishPlayState(force = true)
		ensureInstanceOptions(forceRecreate)
		if (playerReady && pendingInstanceOptions == null) queueMediaLoad(stream)
	}

	private fun queueMediaLoad(stream: PlayableMediaStream) {
		val generation = playerGeneration
		// Surface barriers must finish before MediaCodec starts decoding this item.
		playerLoader.execute {
			onPlayerEvent(generation) {
				if (loadRequested && currentStream === stream && playerReady) loadMedia(stream)
			}
		}
	}

	private fun loadMedia(stream: PlayableMediaStream) {
		applyPlaybackOptions()
		applyVideoDecoder()
		applyShieldFallbackBeforeLoad(stream)
		applyBufferOptions(stream)
		applySubtitleStyle(subtitleStyle)
		applySubtitleTiming()
		applyPlaybackSpeed()
		updateNativeSubtitleOverlayMode()
		try {
			doviRequestSession.prepare(stream.queueEntry.doviDecision?.request)
		} catch (error: Exception) {
			val status = (error as? DoviException)?.status ?: DoviStatus.INTERNAL_ERROR
			handlePlaybackError(
				"Unable to activate MPV Dolby Vision transformation",
				requireNotNull(doviMpvPlaybackErrorCode(status)),
			)
			return
		}

		val startOption = initialStartPosition.mpvStartOption()
		val loaded = if (startOption == null) {
			runCommand("loadfile", stream.url, "replace")
		} else {
			runCommand("loadfile", stream.url, "replace", "-1", startOption)
		}
		if (!loaded) {
			doviRequestSession.clear()
			handlePlaybackError("Unable to issue MPV loadfile command")
			return
		}
		setBooleanProperty("pause", requestedPaused)
	}

	override fun setBufferOptions(options: PlaybackBufferOptions) {
		bufferOptions = options
		currentStream?.let(::applyBufferOptions)
	}

	private fun applyBufferOptions(stream: PlayableMediaStream) {
		val bitrate = stream.totalBitrate()
		val requested = bufferOptions.toLibMPVBufferConfiguration(stream.queueEntry.isLiveTv)
		val maximumBytes = playbackCacheCeiling(requested.cacheSeconds, bitrate, bufferOptions.maxBufferBytes)
		val configuration = requested.cappedToBytes(bitrate, maximumBytes)
		rebufferWaitSeconds = configuration.rebufferWaitSeconds

		setOption("cache", if (configuration.cacheSeconds == null) "auto" else "yes")
		setOption("cache-pause", "yes")
		setOption("demuxer-hysteresis-bytes", "32MiB")
		setOption("cache-pause-initial", if (configuration.initialWaitSeconds == null) "no" else "yes")
		setCachePauseWait(configuration.initialWaitSeconds ?: configuration.rebufferWaitSeconds)

		if (configuration.cacheSeconds == null) {
			restoreOptionDefault("cache-secs")
			restoreOptionDefault("demuxer-readahead-secs")
			restoreOptionDefault("demuxer-max-bytes")
			restoreOptionDefault("demuxer-max-back-bytes")
		} else {
			val cacheSeconds = configuration.cacheSeconds.toLibMPVString()
			setOption("cache-secs", cacheSeconds)
			val forwardBytes = mpvCacheBytes(configuration.cacheSeconds, bitrate, maximumBytes)
			if (forwardBytes != null && maximumBytes != null) {
				setOption("demuxer-max-bytes", forwardBytes.toString())
				setOption("demuxer-max-back-bytes", (maximumBytes - forwardBytes).coerceAtLeast(0).toString())
			} else {
				restoreOptionDefault("demuxer-max-bytes")
				restoreOptionDefault("demuxer-max-back-bytes")
			}
		}
	}

	private fun setCachePauseWait(seconds: Double?) {
		if (seconds == null) restoreOptionDefault("cache-pause-wait")
		else setOption("cache-pause-wait", seconds.toLibMPVString())
	}

	override fun onActivated() {
		setConfiguration(
			decoder = videoDecoderProvider?.invoke() ?: videoDecoder,
			options = playbackOptionsProvider?.invoke() ?: playbackOptions,
		)
	}

	override fun play() {
		terminalState = null
		if (!nvidiaFallbackResync.updateResumeAfter(true)) setPaused(false)
	}

	override fun pause() {
		nvidiaFallbackResync.updateResumeAfter(false)
		setPaused(true)
	}

	override fun stop() {
		listener?.onVideoDynamicRangeChanged(false)
		setSurroundBoostFilter(null)
		doviRequestSession.clear()
		handler.removeCallbacks(tick)
		clearVideoGeometry()
		scrubbing.reset()
		cancelNvidiaFallbackResync(restorePlayback = false)
		loadRequested = false
		endReported = true
		val stoppedStream = currentStream
		val stoppedPosition = getPositionInfo()
		lastPositionInfo = stoppedPosition
		runCommand("stop")
		resetSubtitleLoads()
		stopNativeSubtitleOverlay()
		currentStream = null
		updateNativeSubtitleOverlayMode()
		activePlaylistEntryId = null
		fileLoaded = false
		playbackRestarted = false
		isPaused = true
		requestedPaused = true
		pausedForCache = false
		seeking = false
		terminalState = PlayState.STOPPED
		tracks = emptyList()
		audioSources = emptyMap()
		embeddedSubtitleSources = emptyMap()
		notifiedTracks = emptyList()
		pendingInitialTrackTypes.clear()
		lastTickPosition = Duration.ZERO
		forcedVideoDecoder = null
		restoreNvidiaFallbackOptions()
		listener?.onSubtitleTimingOffsetSupportChange(false)
		publishPlayState(force = true, stream = stoppedStream, position = stoppedPosition.active)
	}

	override fun reset() {
		if (!released) stop()
	}

	override fun cleanup() {
		if (released) return
		handler.removeCallbacks(tick)
		setListener(null)
		setSurfaceView(null)
		setSubtitleView(null)
	}

	override fun release() {
		if (released) return
		// Ignore native events already queued on the main thread before destroying the handle.
		playerGeneration++
		if (::player.isInitialized) player.command("stop")
		doviRequestSession.clear()
		cancelNvidiaFallbackResync(restorePlayback = false)
		cleanup()
		if (::player.isInitialized) {
			playerObserver?.let(player::removeObserver)
			player.removeLogObserver(playerLogObserver)
			playerLoader.retire(player)
		}
		playerObserver = null
		playerReady = false
		playerLoader.close()
		playerSetup.completeExceptionally(IllegalStateException("MPV backend was released"))
		currentStream = null
		resetSubtitleLoads()
		subtitleOverlayScope.cancel()
		terminalState = PlayState.STOPPED
		released = true
	}

	override fun seekTo(position: Duration): Boolean {
		cancelNvidiaFallbackResync(restorePlayback = true)
		return performSeek(scrubbing.seek(position))
	}

	override fun seekToLiveEdge(): Boolean {
		val stream = currentStream ?: return false
		// Refresh the live playlist using the same server session; paused duration can be stale.
		setMedia(stream)
		return terminalState != PlayState.ERROR
	}

	private fun performSeek(request: LibMPVSeekRequest): Boolean {
		val previous = if (request.precision == LibMPVSeekPrecision.EXACT) getPositionInfo() else null
		val targetSeconds = request.position.inWholeMilliseconds.coerceAtLeast(0) / 1_000.0
		if (!runCommand("seek", targetSeconds.toLibMPVString(), request.precision.argument)) return false
		playbackRestarted = false
		seeking = true
		publishPlayState()
		if (previous != null) {
			timedEvents.advance(request.origin ?: previous.active, request.position, previous.duration, natural = false)
			lastTickPosition = request.position
		}
		return true
	}

	override fun setScrubbing(scrubbing: Boolean) {
		if (scrubbing) {
			this.scrubbing.begin(lastPositionInfo.active)
		} else {
			val settlingSeek = this.scrubbing.finish()
			if (settlingSeek != null && currentStream != null && terminalState == null) performSeek(settlingSeek)
		}
	}

	override fun setSpeed(speed: Float) {
		playbackSpeed = speed.coerceAtLeast(0.01f)
		applyPlaybackSpeed()
	}

	private fun applyPlaybackSpeed() {
		setDoubleProperty("speed", playbackSpeed.toDouble())
	}

	fun setConfiguration(decoder: LibMPVVideoDecoder, options: LibMPVPlaybackOptions) {
		if (videoDecoder == decoder && playbackOptions == options) return
		cancelNvidiaFallbackResync(restorePlayback = true)
		val shieldWorkaroundsChanged = playbackOptions.nvidiaShieldWorkarounds != options.nvidiaShieldWorkarounds
		val activeShieldFallback = shieldFallback
		videoDecoder = decoder
		playbackOptions = options
		val hasCurrentItem = currentStream != null && terminalState == null
		val fallbackChange = libMPVNvidiaFallbackConfigurationChange(activeShieldFallback, shieldFallbackAllowed)
		if (
			hasCurrentItem &&
			fallbackChange == LibMPVNvidiaFallbackConfigurationChange.REMOVE &&
			libMPVNvidiaFallbackRemovalNeedsResync(effectiveVideoDecoderValue)
		) {
			scheduleNvidiaFallbackResync()
		}
		val preservedFallback = activeShieldFallback.takeIf {
			hasCurrentItem && fallbackChange == LibMPVNvidiaFallbackConfigurationChange.PRESERVE
		}
		applyConfigurationChange(preservedFallback)
		if (
			hasCurrentItem &&
			fallbackChange == LibMPVNvidiaFallbackConfigurationChange.NONE &&
			shieldWorkaroundsChanged && options.nvidiaShieldWorkarounds
		) {
			applyShieldFallbackIfNeeded()
		}
		updateNativeSubtitleOverlayMode()
	}

	fun setVideoDecoder(decoder: LibMPVVideoDecoder) {
		setConfiguration(decoder, playbackOptions)
	}

	private fun applyVideoDecoder() {
		if (appliedNvidiaFallbackOptions.isNotEmpty()) applyPlaybackOptions()
		shieldFallback = null
		setOption("hwdec", effectiveVideoDecoderValue)
	}

	private val shieldFallbackAllowed: Boolean
		get() = playbackOptions.nvidiaShieldWorkarounds &&
			forcedVideoDecoder == null &&
			effectiveVideoDecoder != LibMPVVideoDecoder.SOFTWARE

	private fun applyShieldFallbackBeforeLoad(stream: PlayableMediaStream) {
		val fallback = stream.selectLibMPVShieldFallback(isNvidiaDevice, shieldFallbackAllowed) ?: return
		activateShieldFallback(fallback, resyncAfterDecoderChange = false)
	}

	private fun applyShieldFallbackIfNeeded() {
		// FILE_LOADED still has its startup restart pending; let the decoder change own the next restart.
		if (shieldFallback != null || !playbackRestarted) return
		val fallback = player.selectLibMPVShieldFallback(isNvidiaDevice, shieldFallbackAllowed) ?: return
		activateShieldFallback(fallback, resyncAfterDecoderChange = true)
	}

	private fun activateShieldFallback(fallback: LibMPVShieldFallback, resyncAfterDecoderChange: Boolean) {
		if (resyncAfterDecoderChange) scheduleNvidiaFallbackResync()
		val options = libMPVNvidiaFallbackOptions(fallback)
		options.forEach { (name, value) ->
			if (setOption(name, value)) appliedNvidiaFallbackOptions += name
		}
		val software = options.getValue("hwdec")
		if ("hwdec" !in appliedNvidiaFallbackOptions || !getOptionValue("hwdec").equals(software, ignoreCase = true)) {
			restoreNvidiaFallbackOptions()
			cancelNvidiaFallbackResync(restorePlayback = true)
			return
		}
		shieldFallback = fallback
		Timber.w("Selected NVIDIA Shield fallback: %s", fallback.metricValue)
	}

	private fun scheduleNvidiaFallbackResync() {
		val resumeAfter = !isPaused
		val position = getPositionInfo().active.takeUnless { currentStream?.queueEntry?.isLiveTv == true }
		nvidiaFallbackResync.schedule(position, resumeAfter)
		if (resumeAfter) setPaused(true)
	}

	private fun cancelNvidiaFallbackResync(restorePlayback: Boolean) {
		val pending = nvidiaFallbackResync.consume() ?: return
		if (restorePlayback && pending.resumeAfter) setPaused(false)
	}

	private fun setPaused(paused: Boolean) {
		if (!playerReady || setBooleanProperty("pause", paused)) {
			requestedPaused = paused
			isPaused = paused
		}
	}

	private fun restoreNvidiaFallbackOptions() {
		if (appliedNvidiaFallbackOptions.isEmpty()) {
			shieldFallback = null
			return
		}
		applyVideoDecoder()
	}

	fun setPlaybackOptions(options: LibMPVPlaybackOptions) {
		setConfiguration(videoDecoder, options)
	}

	private fun applyConfigurationChange(preservedFallback: LibMPVShieldFallback? = null) {
		val canRecreateImmediately = !playerReady || currentStream == null ||
			terminalState == PlayState.STOPPED ||
			terminalState == PlayState.ERROR
		if (canRecreateImmediately) {
			ensureInstanceOptions()
			return
		}

		// Apply runtime-capable values immediately. Recreate before the next item so
		// startup-only and reload-required options use the selected values as well.
		applyPlaybackOptions(preservedFallback)
		if (preservedFallback == null) applyVideoDecoder()
		applySubtitleStyle(subtitleStyle)
	}

	private fun applyPlaybackOptions(preservedFallback: LibMPVShieldFallback? = null) {
		val fallbackOptions = preservedFallback?.let(::libMPVNvidiaFallbackOptions).orEmpty()
		if ("audio-buffer" in appliedNvidiaFallbackOptions && "audio-buffer" !in fallbackOptions) {
			restoreOptionDefault("audio-buffer")
		}
		appliedNvidiaFallbackOptions.clear()
		val presetOptions = currentPresetOptions()
		val customOptions = currentCustomOptions()
		val removedPresetOptions = appliedPresetOptions - presetOptions.keys
		val removedOptions = appliedCustomOptions - customOptions.keys

		removedPresetOptions.forEach(::restoreOptionDefault)
		removedOptions.forEach(::restoreCustomOption)
		val runtimeOptions = linkedMapOf<String, String>().apply {
			val rejectedCodec = rejectedPassthroughCodec
				?.takeIf { passthroughRetryItem != null && currentStream?.queueEntry === passthroughRetryItem }
			val options = if (rejectedCodec == null) playbackOptions else {
				val codecs = playbackOptions.audioSpdif.split(',').filterNot {
					it == rejectedCodec || (rejectedCodec.startsWith("dts") && it.startsWith("dts"))
				}
				val convert = playbackOptions.convertAudioToAc3 || playbackOptions.convertAudioToEac3
				playbackOptions.copy(
					audioSpdif = codecs.joinToString(","),
					convertAudioToEac3 = convert && "eac3" in codecs,
					convertAudioToAc3 = convert && "eac3" !in codecs && "ac3" in codecs,
				)
			}
			putAll(options.runtimeOptions(presetDirectory, vulkanSupported, effectiveVideoOutput))
			putAll(fallbackOptions)
		}
		runtimeOptions.forEach { (name, value) ->
			if (setOption(name, value)) {
				if (name in fallbackOptions) appliedNvidiaFallbackOptions += name
				if (name == "af") {
					surroundBoostFilter = null
					surroundBoostRequest = null
				}
			}
		}

		appliedPresetOptions.clear()
		appliedPresetOptions += presetOptions.keys
		appliedCustomOptions.clear()
		appliedCustomOptions += customOptions.keys
		updateSurroundVolumeBoost()
	}

	private fun currentPresetOptions() = playbackOptions.presetOptions(presetDirectory)

	private fun restoreCustomOption(name: String) = restoreOptionDefault(name)

	private fun restoreOptionDefault(name: String) {
		val defaultValue = getOptionInfoNode(name, "default-value").displayValue()
		if (defaultValue == null) {
			Timber.w("Unable to restore MPV option %s because libMPV did not report a default value", name)
		} else {
			setOption(name, defaultValue)
		}
	}

	/**
	 * Build an option catalog directly from the bundled libMPV. This makes the expert
	 * settings screen follow the exact native build instead of a hard-coded option list.
	 */
	fun getOptionCatalog(): List<LibMPVOptionInfo> {
		while (!playerReady) {
			check(!released) { "MPV backend was released" }
			check(Looper.myLooper() != Looper.getMainLooper()) { "MPV option loading must run off the main thread" }
			playerSetup.join()
		}
		return synchronized(playerLock) {
			check(playerReady && !released) { "MPV player is unavailable" }
			runCatching {
				// Root key-action properties normally expose every option as a map. Accept
				// array-shaped native nodes as well, and conservatively augment the names
				// with property-list. Every candidate is still verified through option-info,
				// so ordinary properties cannot leak into the option catalog.
				val candidateNames = buildSet {
					sequenceOf("options", "option-info").forEach { property ->
						addAll(runCatching { player.getPropertyNode(property).optionNames() }
							.getOrDefault(emptySet()))
					}
					addAll(
						runCatching {
							player.getPropertyNode("property-list")
								?.asArray()
								.orEmpty()
								.mapNotNull(MPVNode::asString)
						}.getOrDefault(emptyList())
					)
				}

				val catalog = candidateNames
					.mapNotNull(::readOptionInfo)
					.distinctBy(LibMPVOptionInfo::name)
					.sortedBy(LibMPVOptionInfo::name)

				check(catalog.isNotEmpty()) { "libMPV did not report an option catalog" }
				catalog
			}.onFailure { error ->
				Timber.e(error, "Unable to read libMPV option catalog")
			}.getOrThrow()
		}
	}

	private fun readOptionInfo(candidateName: String): LibMPVOptionInfo? {
		val info = runCatching {
			player.getPropertyNode("option-info/$candidateName")?.asMap()
		}.getOrNull() ?: return null
		val optionName = info["name"]?.asString()?.takeIf(String::isNotBlank) ?: return null

		return LibMPVOptionInfo(
			name = optionName,
			type = info["type"]?.asString(),
			currentValue = getOptionValue(optionName),
			defaultValue = info["default-value"].displayValue(),
			minimum = info["min"].displayValue(),
			maximum = info["max"].displayValue(),
			choices = info["choices"]
				?.asArray()
				.orEmpty()
				.mapNotNull { node -> node.displayValue() },
			expectsFile = info["expects-file"]?.asBoolean() == true,
			readOnly = isLibMPVOptionManagedByJellyfin(optionName),
		)
	}

	private fun getOptionValue(name: String): String? = runCatching {
		player.getPropertyNode("options/$name").displayValue()
	}.getOrNull() ?: runCatching {
		player.getPropertyString("options/$name")
	}.getOrNull()

	private fun getOptionInfoNode(name: String, property: String): MPVNode? = runCatching {
		player.getPropertyNode("option-info/$name/$property")
	}.getOrNull()

	override fun setForcedVideoDecoderOption(option: VideoDecoderOption?) {
		val decoder = option?.let { candidate ->
			LibMPVVideoDecoder.entries.firstOrNull { entry -> entry.name == candidate.id }
				?: throw IllegalArgumentException("Unknown MPV decoder option: ${candidate.id}")
		}
		if (forcedVideoDecoder == decoder) return
		val previousVideoOutput = effectiveVideoOutput
		forcedVideoDecoder = decoder
		val canRecreateImmediately = !playerReady || currentStream == null ||
			terminalState == PlayState.STOPPED ||
			terminalState == PlayState.ERROR
		if (canRecreateImmediately) {
			ensureInstanceOptions()
		} else {
			val videoOutput = effectiveVideoOutput
			if (videoOutput != previousVideoOutput) setOption("vo", videoOutput)
			applyVideoDecoder()
		}
		updateNativeSubtitleOverlayMode()
	}

	override fun reloadVideoDecoder(): Boolean =
		currentStream != null && terminalState == null && runCommand("video-reload")

	private fun LibMPVVideoDecoder.toOption() = videoDecoderOptions.firstOrNull { option -> option.id == name }

	override fun setSubtitleTiming(offset: Duration, speed: Float) {
		subtitleTimingOffset = offset
		subtitleTimingSpeed = speed.coerceIn(0.1f, 10f)
		applySubtitleTiming()
	}

	private fun applySubtitleTiming() {
		setDoubleProperty("sub-delay", subtitleTimingOffset.inWholeMilliseconds / 1_000.0)
		setDoubleProperty("sub-speed", subtitleTimingSpeed.toDouble())
	}

	override fun setTimedEvents(timedEvents: List<TimedEvent>) {
		this.timedEvents.setEvents(timedEvents)
	}

	override fun getPositionInfo(): PositionInfo {
		return mpvPositionInfo(
			activeSeconds = observedProperties.double("time-pos"),
			durationSeconds = observedProperties.double("duration"),
			cacheEndSeconds = observedProperties.double("demuxer-cache-time"),
			cacheDurationSeconds = observedProperties.double("demuxer-cache-duration"),
			fallback = lastPositionInfo,
		).copy(isSeekable = observedProperties.string("seekable") == "yes").also { lastPositionInfo = it }
	}

	override fun getFrameStats(): PlaybackFrameStats {
		fun string(name: String) = observedProperties.string(name)?.takeUnless(String::isBlank)
		fun integer(name: String) = observedProperties.integer(name)
		fun double(name: String) = observedProperties.double(name)
		fun number(name: String, suffix: String = "", multiplier: Double = 1.0) =
			double(name)?.let { value -> String.format(Locale.US, "%.3f%s", value * multiplier, suffix) }
		fun correction(name: String) =
			double(name)?.let { value -> String.format(Locale.US, "%+.5f%%", (value - 1.0) * 100.0) }
		fun count(name: String) = integer(name)?.toString()

		val decoderDropped = integer("decoder-frame-drop-count") ?: 0
		val outputDropped = integer("frame-drop-count") ?: 0
		val hardwareDecoder = string("hwdec-current")?.takeUnless { it == "no" }
		val videoGamma = string(VIDEO_TRANSFER_PROPERTY)
		val dolbyVisionProfile = integer("current-tracks/video/dolby-vision-profile")
		val videoOutput = string("current-vo")
		val videoOutputDisplay = mpvSelectionDisplay(effectiveVideoOutput, videoOutput)
		val gpuApi = mpvGpuApi(string("current-gpu-context"))
		val gpuApiVersion = gpuApi?.let(gpuApiVersionProvider)
		val gpuApiDisplay = mpvGpuApiDisplay(
			requested = appliedGpuApi,
			actual = gpuApi,
			requestedVersion = when (appliedGpuApi) {
				"auto" -> null
				gpuApi -> gpuApiVersion
				else -> gpuApiVersionProvider(appliedGpuApi)
			},
			actualVersion = gpuApiVersion,
		)
		// Filters can encode decoded PCM, so inspect the format sent to the output.
		val audioFormat = string("audio-out-params/format") ?: string("audio-params/format")
		val hasHdr10Plus = double("video-params/scene-max-r") != null ||
			double("video-params/scene-max-g") != null ||
			double("video-params/scene-max-b") != null
		val bufferedBytes = observedProperties.node("demuxer-cache-state")?.get("fw-bytes")?.asInt()
		val bufferDetails = formatLibMPVBufferDetails(
			bufferedBytes = bufferedBytes,
			isPausedForCache = string("paused-for-cache").equals("yes", ignoreCase = true),
			isCacheIdle = string("demuxer-cache-idle").equals("yes", ignoreCase = true),
			cacheSpeed = double("cache-speed"),
		)
		val backendDetails = buildMap {
			shieldFallback?.let { put("Shield fallback", it.metricValue) }
			number("display-fps", " Hz")?.let { put("Display refresh", it) }
			number("estimated-display-fps", " Hz")?.let { put("Measured refresh", it) }
			string("display-sync-active")?.let { put("Display sync active", it) }
			correction("video-speed-correction")?.let { put("Video speed correction", it) }
			correction("audio-speed-correction")?.let { put("Audio speed correction", it) }
			number("avsync", " ms", 1_000.0)?.let { put("A/V sync", it) }
			number("total-avsync-change", " ms", 1_000.0)?.let { put("Accumulated A/V correction", it) }
			count("mistimed-frame-count")?.let { put("Mistimed frames", it) }
			count("vo-delayed-frame-count")?.let { put("Delayed frames", it) }
			put("Decoder drops", decoderDropped.toString())
			put("Output drops", outputDropped.toString())
			string("video-frame-info/picture-type")?.let { put("Picture type", it) }
			string("video-frame-info/tff")?.let { put("Top field first", it) }
			string("video-frame-info/repeat")?.let { put("Repeated frame", it) }
			string("deinterlace-active")?.let { put("Deinterlacing active", it) }
			number("vsync-ratio")?.let { put("VSync ratio", it) }
			number("vsync-jitter")?.let { put("VSync jitter", it) }
			videoOutputDisplay?.let { put("Video output", "$it${gpuApiDisplay?.let { api -> " ($api)" }.orEmpty()}") }
			string("current-ao")?.let { put("Audio output", it) }
			string("video-params/pixelformat")?.let { put("Output pixel format", it) }
			string("video-params/colormatrix")?.let { put("Color matrix", it) }
			string("video-params/primaries")?.let { put("Color primaries", it) }
			mpvHdrMode(string("video-dec-params/gamma"), null, false)?.let { put("Decoder transfer", it) }
			mpvHdrMode(videoGamma, null, false)?.let { put("Video transfer", it) }
			mpvHdrMode(string("video-target-params/gamma"), null, false)?.let { put("Renderer target transfer", it) }
			number("video-params/max-luma", " nits")?.let { put("Mastering peak", it) }
			number("video-params/max-cll", " nits")?.let { put("MaxCLL", it) }
			number("video-params/max-fall", " nits")?.let { put("MaxFALL", it) }
			audioFormat?.let { put("Audio format", it) }
		}
		val stats = PlaybackFrameStats(
			droppedFrames = (decoderDropped.toLong() + outputDropped.toLong()).coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
			corruptedFrames = 0,
			playerName = "libMPV",
			videoDecoderFps = double("estimated-vf-fps")?.toFloat(),
			videoDecoderName = string("current-tracks/video/decoder-desc")
				?: string("current-tracks/video/decoder"),
			videoDecoderType = hardwareDecoder?.let { "Hardware ($it)" } ?: "Software",
			videoCodec = string("current-tracks/video/codec"),
			videoHdrMode = mpvHdrPipeline(videoGamma, dolbyVisionProfile, hasHdr10Plus, videoOutput),
			videoSourceFps = double("container-fps")?.toFloat(),
			videoBitrate = double("video-bitrate")?.toInt(),
			videoRange = string("video-params/colorlevels"),
			audioDecoderName = string("current-tracks/audio/decoder-desc")
				?: string("current-tracks/audio/decoder"),
			audioDecoderType = "Software",
			audioCodec = string("current-tracks/audio/codec"),
			localAudioConversionCodec = localAudioConversionCodec(string("audio-params/format"), audioFormat),
			audioBitrate = double("audio-bitrate")?.toInt(),
			audioChannels = string("audio-params/channels"),
			audioSampleRate = integer("audio-params/samplerate"),
			audioPassthroughSupported = audioFormat?.startsWith("spdif"),
			bufferedBytes = bufferDetails,
			subtitleExtractor = "libMPV",
			subtitleRender = "libass",
			subtitleParser = string("current-tracks/sub/codec"),
			backendDetails = backendDetails,
			doviTransform = doviRequestSession.transformObservation()?.toPlaybackDoviTransformStats(),
		)
		return stats
	}

	private fun handleEventProperty(generation: Long, property: String, value: Boolean) = onPlayerEvent(generation) {
		if (property == "eof-reached") {
			Timber.d("MPV eof-reached=%s entry=%s", value, activePlaylistEntryId)
			return@onPlayerEvent
		}
		when (property) {
			"pause" -> {
				isPaused = value
			}
			"paused-for-cache" -> pausedForCache = value
			"seeking" -> seeking = value
			else -> return@onPlayerEvent
		}
		publishPlayState()
	}

	private fun handleEventProperty(generation: Long, property: String, value: String) = onPlayerEvent(generation) {
		if (property == "hwdec-current") {
			doviVideoDecoderFailureObserved = retainDoviMpvDecoderFailureObservation(
				doviVideoDecoderFailureObserved,
				value,
			)
			rejectDoviSoftwareFallback(value)
		}
	}

	private fun reportVideoDynamicRange() {
		val transfer = if (fileLoaded) {
			runCatching { player.getPropertyString(VIDEO_TRANSFER_PROPERTY) }.getOrNull()
		} else null
		listener?.onVideoDynamicRangeChanged(transfer == "pq" || transfer == "hlg" || transfer == "scrgb")
	}

	private fun handleEventProperty(generation: Long, property: String, value: MPVNode) = onPlayerEvent(generation) {
		when (property) {
			"audio-out-params", "audio-params" -> updateSurroundVolumeBoost()
			"track-list" -> {
				updateTracks(value)
				applyInitialTrackSelection()
			}
			"video-dec-params" -> listener?.onVideoGeometryChange(mpvVideoGeometry(value))
		}
	}

	private fun handleEvent(generation: Long, eventId: Int, data: MPVNode) = onPlayerEvent(generation) {
		when (eventId) {
			MPV.mpvEvent.MPV_EVENT_SET_PROPERTY_REPLY -> {
				val property = data["property"]?.asString() ?: return@onPlayerEvent
				val code = data["error-code"]?.asInt() ?: return@onPlayerEvent
				if (code >= 0) return@onPlayerEvent
				Timber.w("MPV property %s failed (%d): %s", property, code, data["error"]?.asString())
				// Replies can arrive after a newer write. Use observed state, never replay the rejected value.
				if (!playerReady || currentStream == null || terminalState != null) return@onPlayerEvent
				when (property) {
					"pause" -> {
						val observed = observedProperties.string("pause") ?: return@onPlayerEvent
						isPaused = observed == "yes"
						publishPlayState()
					}
					"aid", "sid" -> notifyTracksChanged()
				}
			}
			MPV.mpvEvent.MPV_EVENT_COMMAND_REPLY -> {
				val command = data["command"]?.asString()
				if (command == "set" && pendingSidRequest != null && pendingSidRequest == data["request-id"]?.asInt()) {
					pendingSidRequest = null
					if (data["error"]?.asString() != "success") pendingExternalIndex?.let { failSubtitle(it, discardFile = false) }
					return@onPlayerEvent
				}
				if (command == "sub-add") {
					val id = data["request-id"]?.asInt() ?: return@onPlayerEvent
					val index = pendingAdds.remove(id) ?: return@onPlayerEvent
					if (data["error"]?.asString() != "success") failSubtitle(index)
					return@onPlayerEvent
				}
				// A delayed failure must not undo a newer request of the same kind.
				if (!commandRequests.isCurrent(command, data["request-id"]?.asInt())) return@onPlayerEvent
				val error = data["error"]?.asString()
				if (error != null && error != "success") {
					Timber.e("MPV command %s failed: %s", command, error)
					when (command) {
						"loadfile" -> handlePlaybackError(error)
						"seek" -> {
							seeking = false
							publishPlayState(force = true)
						}
						"af" -> {
							surroundBoostFilter = null
							surroundBoostRequest = null
						}
					}
				}
			}
			MPV.mpvEvent.MPV_EVENT_START_FILE -> {
				listener?.onVideoDynamicRangeChanged(false)
				setSurroundBoostFilter(null)
				clearVideoGeometry()
				cancelNvidiaFallbackResync(restorePlayback = false)
				loadRequested = false
				activePlaylistEntryId = data["playlist_entry_id"]?.asInt()
				fileLoaded = false
				playbackRestarted = false
				doviVideoDecoderFailureObserved = false
				hardwareVideoDecoderFailureObserved = false
				doviHardwareFailureReported = false
				terminalState = null
				pausedForCache = false
				seeking = false
				publishPlayState(force = true)
			}
			MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> {
				fileLoaded = true
				reportVideoDynamicRange()
				terminalState = null
				applyShieldFallbackIfNeeded()
				addExternalSubtitles()
				if (rejectDoviSoftwareFallback(currentHardwareDecoder())) return@onPlayerEvent
				applyInitialTrackSelection()
				applySubtitleStyle(subtitleStyle)
				applySubtitleTiming()
				applyPlaybackSpeed()
				updateNativeSubtitleOverlayMode()
				refreshVideoGeometry()
				updateSurroundVolumeBoost()
				publishPlayState(force = true)
			}
			MPV.mpvEvent.MPV_EVENT_VIDEO_RECONFIG -> {
				applyShieldFallbackIfNeeded()
				reportVideoDynamicRange()
				refreshVideoGeometry()
				updateNativeSubtitleOverlayMode()
			}
			MPV.mpvEvent.MPV_EVENT_AUDIO_RECONFIG -> updateSurroundVolumeBoost()
			MPV.mpvEvent.MPV_EVENT_SEEK -> {
				playbackRestarted = false
				seeking = true
				publishPlayState()
			}
			MPV.mpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
				hardwareVideoDecoderFailureObserved = false
				val fallbackResync = nvidiaFallbackResync.consume()
				playbackRestarted = fallbackResync == null
				seeking = fallbackResync != null
				rebufferWaitSeconds?.let { setOption("cache-pause-wait", it.toLibMPVString()) }
				if (fallbackResync == null) {
					lastTickPosition = getPositionInfo().active
					applyShieldFallbackIfNeeded()
				} else {
					val position = fallbackResync.position
					if (position == null) {
						playbackRestarted = true
						seeking = false
						lastTickPosition = getPositionInfo().active
					} else {
						val positionSeconds = position.inWholeMilliseconds.coerceAtLeast(0) / 1_000.0
						val positionValue = positionSeconds.toLibMPVString()
						val realigned = runCommand("seek", positionValue, LibMPVSeekPrecision.EXACT.argument)
						if (!realigned) {
							playbackRestarted = true
							seeking = false
						} else {
							Timber.w("Realigning playback after NVIDIA fallback at %s seconds", positionValue)
						}
						lastTickPosition = position
					}
					if (fallbackResync.resumeAfter) setPaused(false)
				}
				publishPlayState(force = true)
			}
			MPV.mpvEvent.MPV_EVENT_END_FILE -> handleEndFile(data)
			MPV.mpvEvent.MPV_EVENT_SHUTDOWN -> {
				if (currentStream == null) {
					terminalState = PlayState.STOPPED
					publishPlayState(force = true)
				} else {
					handlePlaybackError("MPV instance shut down")
				}
			}
			MPV.mpvEvent.MPV_EVENT_QUEUE_OVERFLOW -> Timber.w("MPV event queue overflow")
		}
	}

	private fun handleEndFile(data: MPVNode) {
		val eventEntryId = data["playlist_entry_id"]?.asInt()
		val reason = data["reason"]?.asString() ?: "unknown"
		// loadfile replace first unloads the old entry. Ignore that old end-file event;
		// a failed replacement emits start-file before its own end-file(error).
		val action = doviMpvEndAction(
			eventEntryId = eventEntryId,
			activeEntryId = activePlaylistEntryId,
			loadRequested = loadRequested,
			reason = reason,
			hasCurrentStream = currentStream != null,
			hasTerminalState = terminalState != null,
		)
		Timber.d("MPV end-file reason=%s entry=%s activeEntry=%s action=%s", reason, eventEntryId, activePlaylistEntryId, action)
		when (action) {
			DoviMpvEndAction.IGNORE -> return
			DoviMpvEndAction.REDIRECT -> {
				fileLoaded = false
				playbackRestarted = false
				pausedForCache = false
				seeking = false
				terminalState = null
				publishPlayState(force = true)
				return
			}
			DoviMpvEndAction.FINISH -> Unit
		}
		val doviErrorCode = doviRequestSession.consumeErrorCodeAndClear()
		if (doviErrorCode != null) {
			handlePlaybackError("MPV Dolby Vision conversion failed", doviErrorCode)
			return
		}
		if (reportDoviHardwareFailureOnEnd(reason)) return

		cancelNvidiaFallbackResync(restorePlayback = false)
		fileLoaded = false
		scrubbing.reset()
		setSurroundBoostFilter(null)
		if (reason != "redirect") shieldFallback = null
		playbackRestarted = false
		pausedForCache = false
		seeking = false
		handler.removeCallbacks(tick)
		nativeSubtitleModeActive = false
		stopNativeSubtitleOverlay()
		when (reason) {
			"eof" -> {
				if (endReported) return
				endReported = true
				terminalState = PlayState.STOPPED
				val stream = currentStream
				val position = getPositionInfo().active
				publishPlayState(force = true, stream = stream, position = position)
				stream?.let { listener?.onMediaStreamEnd(it, position) }
			}
			"stop", "quit" -> {
				terminalState = PlayState.STOPPED
				publishPlayState(force = true)
			}
			"error" -> {
				val fileError = data["file_error"]?.asString() ?: "unknown MPV file error"
				val code = mpvPlaybackErrorCode(fileError)
				val hardwareOnly = effectiveVideoDecoder == LibMPVVideoDecoder.MEDIACODEC ||
					effectiveVideoDecoder == LibMPVVideoDecoder.MEDIACODEC_COPY
				val decoderFailure = code == "MPV_ERROR" && hardwareOnly && hardwareVideoDecoderFailureObserved
				handlePlaybackError(fileError, if (decoderFailure) HARDWARE_VIDEO_DECODER_ERROR_CODE else code)
			}
			else -> handlePlaybackError("MPV ended playback for reason: $reason")
		}
	}

	private fun handlePlaybackError(message: String, codeName: String = "MPV_ERROR") {
		setSurroundBoostFilter(null)
		doviRequestSession.clear()
		Timber.e("MPV playback error: %s", message)
		handler.removeCallbacks(tick)
		scrubbing.reset()
		cancelNvidiaFallbackResync(restorePlayback = false)
		nativeSubtitleModeActive = false
		stopNativeSubtitleOverlay()
		playbackRestarted = false
		shieldFallback = null
		terminalState = PlayState.ERROR
		listener?.onPlaybackError(PlaybackError(codeName, origin = playbackErrorOrigin))
		publishPlayState(force = true)
	}

	private fun currentHardwareDecoder(): String? = runCatching {
		player.getPropertyString("hwdec-current")
	}.getOrNull()

	private fun hasActiveDoviHardwareRoute(): Boolean =
		currentStream?.queueEntry?.doviDecision?.requiresHardwareVideoDecoder == true

	private fun rejectDoviSoftwareFallback(hardwareDecoder: String?): Boolean {
		if (doviHardwareFailureReported || !shouldRejectDoviMpvSoftwareFallback(
			hasActiveDoviDecision = hasActiveDoviHardwareRoute(),
			videoLoaded = fileLoaded,
			hardwareDecoder = hardwareDecoder,
		)) return false

		reportDoviHardwareFailure("MPV fell back to software video decoding", stopLocalPlayback = true)
		return true
	}

	private fun reportDoviHardwareFailureOnEnd(reason: String): Boolean {
		val hasActiveDoviDecision = hasActiveDoviHardwareRoute()
		val hardwareDecoder = currentHardwareDecoder()
		val message = when {
			shouldRejectDoviMpvSoftwareFallback(
				hasActiveDoviDecision,
				fileLoaded,
				hardwareDecoder,
			) -> "MPV fell back to software video decoding"
			shouldReportDoviMpvDecoderFailureOnEnd(
				hasActiveDoviDecision,
				reason,
				doviVideoDecoderFailureObserved,
				hardwareDecoder,
			) -> "MPV hardware video decoder failed"
			else -> return false
		}

		reportDoviHardwareFailure(message, stopLocalPlayback = false)
		return true
	}

	private fun reportDoviHardwareFailure(message: String, stopLocalPlayback: Boolean) {
		if (doviHardwareFailureReported) return
		doviHardwareFailureReported = true
		if (stopLocalPlayback) {
			loadRequested = true
			runCommand("stop")
		}
		handlePlaybackError(message, DOVI_VIDEO_DECODER_ERROR_CODE)
	}

	private fun clearVideoGeometry() {
		videoOutput.apply(VideoOutputTransform.NONE)
		listener?.onVideoGeometryChange(VideoGeometry.EMPTY)
	}

	private fun refreshVideoGeometry() {
		val parameters = runCatching { player.getPropertyNode("video-dec-params") }.getOrNull() ?: return
		listener?.onVideoGeometryChange(mpvVideoGeometry(parameters))
	}

	private fun resolvePlayState(): PlayState {
		terminalState?.let { return it }
		if (currentStream == null) return PlayState.STOPPED
		if (!fileLoaded || !playbackRestarted || pausedForCache || seeking || nvidiaFallbackResync.isPending) {
			return PlayState.BUFFERING
		}
		return if (isPaused) PlayState.PAUSED else PlayState.PLAYING
	}

	private fun publishPlayState(
		force: Boolean = false,
		stream: PlayableMediaStream? = currentStream,
		position: Duration? = null,
	) {
		val state = resolvePlayState()
		if (!force && state == lastReportedState) return
		lastReportedState = state
		handler.removeCallbacks(tick)
		if (state == PlayState.PLAYING) {
			lastTickPosition = getPositionInfo().active
			handler.post(tick)
		}
		listener?.onPlayStateChange(state, stream, position ?: getPositionInfo().active)
	}

	private fun addExternalSubtitles() {
		if (externalSubtitlesAdded) return
		externalSubtitlesAdded = true
		val stream = currentStream ?: return
		val subtitle = stream.externalSubtitles.lastOrNull {
			shouldSelectExternalSubtitle(it, stream.selectedSubtitleStreamIndex)
		} ?: return
		requestExternalSubtitle(subtitle)
	}

	private fun resetSubtitleLoads() {
		downloads.cancel()
		pendingExternalIndex = null
		pendingSidRequest = null
		pendingAdds.clear()
		subtitleFiles.values.forEach(::deleteSubtitleFile)
		subtitleFiles.clear()
	}

	private fun deleteSubtitleFile(file: File) {
		playerWorker.execute { file.delete() }
	}

	private fun failSubtitle(index: Int, discardFile: Boolean = true) {
		if (discardFile) subtitleFiles.remove(index)?.let(::deleteSubtitleFile)
		if (pendingExternalIndex != index) return
		Timber.w("Failed to load subtitle stream %d", index)
		pendingExternalIndex = null
		pendingInitialTrackTypes -= TrackType.SUBTITLE
		notifyTracksChanged()
	}

	private fun requestExternalSubtitle(subtitle: ExternalSubtitle): Boolean {
		externalSubtitlesAdded = true
		if (pendingExternalIndex == subtitle.index) return true
		cancelDownload()
		pendingSidRequest = null
		pendingExternalIndex = subtitle.index
		pendingInitialTrackTypes += TrackType.SUBTITLE
		notifyTracksChanged()
		if (subtitle.index in pendingAdds.values) return true
		if (!subtitle.url.startsWith("https://", true) && !subtitle.url.startsWith("http://", true)) {
			return queueSubtitle(subtitle, subtitle.url)
		}
		startSubtitleDownload(subtitle)
		return true
	}

	private fun startSubtitleDownload(subtitle: ExternalSubtitle) {
		downloads.start(subtitle, { appContext.cacheDir }) { file ->
			if (file == null) {
				failSubtitle(subtitle.index)
				false
			} else {
				subtitleFiles[subtitle.index] = file
				queueSubtitle(subtitle, file.absolutePath)
			}
		}
	}

	private fun queueSubtitle(subtitle: ExternalSubtitle, path: String): Boolean {
		val flags = buildString {
			append("auto")
			if (subtitle.isForced) append("+forced")
			if (subtitle.isDefault) append("+default")
		}
		val request = enqueueCommand("sub-add", path, flags, subtitle.title.orEmpty(), subtitle.language.orEmpty())
		if (request == null) {
			failSubtitle(subtitle.index)
			return false
		}
		pendingAdds[request] = subtitle.index
		return true
	}

	private fun updateTracks(node: MPVNode, notify: Boolean = true) {
		val updatedTracks = parseTracks(node)
		val audio = updatedTracks.firstOrNull { it.type == TrackType.AUDIO && it.isSelected }
		val previousAudio = tracks.firstOrNull { it.type == TrackType.AUDIO && it.isSelected }
		if (audio?.id != previousAudio?.id) setSurroundBoostFilter(null)
		tracks = updatedTracks
		audioSources = currentStream?.let { stream ->
			mapMpvAudioTracks(
				stream.tracks.filterIsInstance<MediaStreamAudioTrack>(),
				updatedTracks.filter { it.type == TrackType.AUDIO },
				languageMatcher,
				stream.selectedAudioStreamIndex.takeIf { stream.conversionMethod != MediaConversionMethod.None },
			)
		}.orEmpty()
		embeddedSubtitleSources = currentStream?.let { stream ->
			mapMpvEmbeddedSubtitles(stream.tracks.filterIsInstance<MediaStreamSubtitleTrack>(), updatedTracks, languageMatcher)
		}.orEmpty()
		val pending = pendingExternalIndex
		if (pending != null && currentStream?.let { findTrack(it, TrackType.SUBTITLE, pending) }?.isSelected == true) {
			pendingInitialTrackTypes -= TrackType.SUBTITLE
			pendingExternalIndex = null
			pendingSidRequest = null
		}
		pendingAdds.entries.removeAll { (_, index) ->
			currentStream?.let { findTrack(it, TrackType.SUBTITLE, index) } != null
		}
		if (audio?.id == previousAudio?.id && audio != previousAudio) updateSurroundVolumeBoost()
		updateNativeSubtitleOverlayMode()
		if (notify && updatedTracks != notifiedTracks) {
			notifiedTracks = updatedTracks
			notifyTracksChanged()
		}
	}

	private fun parseTracks(node: MPVNode): List<LibMPVTrack> = node.asArray().orEmpty().mapNotNull { item ->
		val map = item.asMap() ?: return@mapNotNull null
		val type = when (map["type"]?.asString()) {
			"audio" -> TrackType.AUDIO
			"sub" -> TrackType.SUBTITLE
			else -> return@mapNotNull null
		}
		val id = map["id"]?.asInt()?.toInt() ?: return@mapNotNull null
		LibMPVTrack(
			id = id,
			type = type,
			title = map.mpvTrackTitle(),
			language = map["lang"]?.asString(),
			codec = map["codec"]?.asString(),
			isSelected = map["selected"]?.asBoolean() == true,
			isExternal = map["external"]?.asBoolean() == true,
			externalFilename = map["external-filename"]?.asString()?.let { path ->
				val index = subtitleFiles.entries.firstOrNull { it.value.absolutePath == path }?.key
				if (index == null) path else currentStream?.externalSubtitles?.firstOrNull { it.index == index }?.url
			},
			sourceChannels = map["demux-channel-count"]?.asInt()?.toInt(),
		)
	}

	private fun applyInitialTrackSelection() {
		val stream = currentStream ?: return
		pendingInitialTrackTypes.toList().forEach { type ->
			val streamIndex = when (type) {
				TrackType.AUDIO -> stream.selectedAudioStreamIndex
				TrackType.SUBTITLE -> pendingExternalIndex ?: stream.selectedSubtitleStreamIndex
					?: stream.externalSubtitles.lastOrNull { it.isDefault }?.index
			} ?: return@forEach
			if (applyInitialTrackSelection(stream, type, streamIndex)) pendingInitialTrackTypes -= type
		}
	}

	private fun applyInitialTrackSelection(
		stream: PlayableMediaStream,
		type: TrackType,
		streamIndex: Int,
	): Boolean {
		if (type == TrackType.SUBTITLE && streamIndex < 0) {
			runCommand("set", "sid", "no")
			return true
		}

		// Track discovery can be partial. Retry on the next track-list event.
		val track = findTrack(stream, type, streamIndex) ?: return false
		if (track.isSelected) return true
		if (type == TrackType.SUBTITLE) {
			pendingSidRequest = enqueueCommand("set", "sid", track.id.toString())
			if (pendingSidRequest == null) {
				failSubtitle(streamIndex, discardFile = false)
				return true
			}
		} else setProperty(type.selectionProperty, track.id.toString())
		Timber.i("Applied initial %s stream index %d as MPV track %d", type.name.lowercase(), streamIndex, track.id)
		return true
	}

	private fun findTrack(stream: PlayableMediaStream, type: TrackType, streamIndex: Int): LibMPVTrack? {
		if (type == TrackType.AUDIO) {
			return tracks.firstOrNull { it.type == type && audioSources[it.id]?.index == streamIndex }
		}
		val external = stream.externalSubtitles.firstOrNull { it.index == streamIndex }
		return tracks.firstOrNull { track ->
			track.type == type && if (external != null) track.matchesExternalSubtitle(external, languageMatcher)
			else !track.isExternal && embeddedSubtitleSources[track.id]?.index == streamIndex
		}
	}

	override fun getAvailableTracks(type: TrackType): List<PlayerTrack> {
		val stream = currentStream
		val sourceTracks = stream?.mpvSourceTracks(type).orEmpty()
		val selectable = tracks.filter { track -> track.type == type }
		val pending = if (type != TrackType.SUBTITLE) null else pendingExternalIndex
			?: stream?.takeUnless { externalSubtitlesAdded }?.externalSubtitles?.lastOrNull {
				shouldSelectExternalSubtitle(it, stream.selectedSubtitleStreamIndex)
			}?.index
		val availableTracks = selectable.mapIndexed { index, track ->
			val source = stream?.sourceTrackFor(track, sourceTracks)
			val streamIndex = source?.index ?: if (type == TrackType.SUBTITLE && track.isExternal) {
				stream?.externalSubtitles?.firstOrNull { track.matchesExternalSubtitle(it, languageMatcher) }?.index
			} else null
			PlayerTrack(
				index = index,
				type = type,
				label = track.title ?: source.label(),
				language = track.language ?: source.language(),
				codec = track.codec ?: source?.codec,
				isSelected = if (pending == null) track.isSelected else streamIndex == pending,
				streamIndex = streamIndex,
				trackIndex = track.id,
			)
		}
		if (type != TrackType.SUBTITLE) return availableTracks
		// Reserve high indices so newly loaded native tracks cannot shift an open menu's choices.
		val unloaded = stream?.externalSubtitles.orEmpty().mapIndexedNotNull { ordinal, subtitle ->
			if (selectable.any { it.matchesExternalSubtitle(subtitle, languageMatcher) }) return@mapIndexedNotNull null
			PlayerTrack(
				index = Int.MAX_VALUE - ordinal,
				type = type,
				label = subtitle.title,
				language = subtitle.language,
				codec = sourceTracks.firstOrNull { it.index == subtitle.index }?.codec,
				isSelected = pending == subtitle.index,
				streamIndex = subtitle.index,
			)
		}
		return (availableTracks + unloaded).sortedBy { track -> track.streamIndex ?: Int.MAX_VALUE }
	}

	override fun selectTrack(type: TrackType, index: Int): Boolean {
		val stream = currentStream ?: return false
		if (type == TrackType.SUBTITLE && index == -1) {
			if (!stream.allowsLocalSubtitleDisable()) return false
			cancelPendingSubtitle()
			nativeSubtitleView?.clear()
			return runCommand("set", "sid", "no")
		}
		val sourceTracks = stream.mpvSourceTracks(type)
		if (type == TrackType.SUBTITLE && index >= 0) {
			val external = stream.externalSubtitles.getOrNull(Int.MAX_VALUE - index)
			if (external != null) {
				val source = sourceTracks.firstOrNull { it.index == external.index }
				if (!stream.allowsLocalTrackSelection(type, source)) return false
				val loaded = findTrack(stream, type, external.index) ?: return requestExternalSubtitle(external)
				cancelPendingSubtitle()
				return runCommand("set", "sid", loaded.id.toString())
			}
		}
		val track = tracks.filter { it.type == type }.getOrNull(index) ?: return false
		val sourceTrack = stream.sourceTrackFor(track, sourceTracks)
		if (!stream.allowsLocalTrackSelection(type, sourceTrack)) return false
		if (type == TrackType.SUBTITLE) {
			cancelPendingSubtitle()
			return runCommand("set", "sid", track.id.toString())
		}
		pendingInitialTrackTypes -= type
		if (!track.isSelected) setProperty(type.selectionProperty, track.id.toString())
		return true
	}

	private fun cancelDownload() = downloads.cancel()

	private fun cancelPendingSubtitle() {
		externalSubtitlesAdded = true
		pendingSidRequest = null
		cancelDownload()
		pendingInitialTrackTypes -= TrackType.SUBTITLE
		pendingExternalIndex = null
		notifyTracksChanged()
	}

	private fun PlayableMediaStream.sourceTrackFor(
		track: LibMPVTrack,
		sourceTracks: List<MediaStreamTrack>,
	): MediaStreamTrack? {
		if (track.type == TrackType.AUDIO) return audioSources[track.id]
		if (!track.isExternal) return embeddedSubtitleSources[track.id]
		val external = externalSubtitles.firstOrNull { subtitle ->
			track.matchesExternalSubtitle(subtitle, languageMatcher)
		} ?: return null
		return sourceTracks.firstOrNull { source -> source.index == external.index }
	}

	private fun setOption(name: String, value: String): Boolean =
		playerReady && runCatching { player.setPropertyString("options/$name", value) }
			.onFailure { error -> Timber.w(error, "Unable to set MPV option %s=%s", name, value) }
			.isSuccess

	private fun setProperty(name: String, value: String) {
		if (!playerReady) return
		runCatching { player.setPropertyString(name, value) }
			.onFailure { error -> Timber.w(error, "Unable to set MPV property %s", name) }
	}

	private fun setBooleanProperty(name: String, value: Boolean): Boolean =
		playerReady && runCatching { player.setPropertyBoolean(name, value) }
			.onFailure { error -> Timber.w(error, "Unable to set MPV property %s", name) }
			.isSuccess

	private fun setDoubleProperty(name: String, value: Double) {
		if (!playerReady) return
		runCatching { player.setPropertyDouble(name, value) }
			.onFailure { error -> Timber.w(error, "Unable to set MPV property %s", name) }
	}

	private fun runCommand(vararg command: String): Boolean = enqueueCommand(*command) != null

	private fun enqueueCommand(vararg command: String): Long? {
		if (!playerReady) return null
		return runCatching {
			val requestId = commandRequests.nextId()
			check(player.commandAsync(requestId, *command)) { "Unable to queue libMPV command" }
			commandRequests.accepted(command.first(), requestId)
			requestId
		}.onFailure { error ->
			Timber.e(error, "MPV command failed: %s", command.firstOrNull())
		}.getOrNull()
	}

	private fun onPlayerEvent(generation: Long, block: () -> Unit) {
		if (generation != playerGeneration) return
		val guardedBlock = {
			if (generation == playerGeneration) block()
		}
		if (Looper.myLooper() == Looper.getMainLooper()) guardedBlock() else handler.post(guardedBlock)
	}
}

internal fun mpvPlaybackErrorCode(message: String): String = when {
	message.contains("http", ignoreCase = true) -> "MPV_HTTP_ERROR"
	else -> "MPV_ERROR"
}

private val TrackType.selectionProperty: String
	get() = when (this) {
		TrackType.AUDIO -> "aid"
		TrackType.SUBTITLE -> "sid"
	}

private fun MediaStreamTrack?.label(): String? = when (this) {
	is MediaStreamAudioTrack -> title ?: language
	is MediaStreamSubtitleTrack -> title ?: language
	else -> null
}

internal fun MediaStreamTrack?.language(): String? = when (this) {
	is MediaStreamAudioTrack -> language
	is MediaStreamSubtitleTrack -> language
	else -> null
}

private fun String?.matchesExternalUrl(url: String): Boolean {
	if (this == null) return false
	return substringBefore('#') == url.substringBefore('#')
}

private fun LibMPVTrack.matchesExternalSubtitle(
	subtitle: ExternalSubtitle,
	languageMatcher: ((String?, String?) -> Boolean)?,
): Boolean {
	if (!isExternal || !externalFilename.matchesExternalUrl(subtitle.url)) return false
	val expectedLanguage = subtitle.language?.trim().orEmpty()
	val actualLanguage = language?.trim().orEmpty()
	if (
		expectedLanguage.isEmpty() ||
		actualLanguage.isEmpty() ||
		expectedLanguage.equals(actualLanguage, ignoreCase = true) ||
		languageMatcher?.invoke(expectedLanguage, actualLanguage) == true
	) return true
	Timber.w(
		"External subtitle stream %d URL matched MPV track %d but language differed: expected=%s actual=%s",
		subtitle.index,
		id,
		expectedLanguage,
		actualLanguage,
	)
	return false
}

internal fun mpvPositionInfo(
	activeSeconds: Double?,
	durationSeconds: Double?,
	cacheEndSeconds: Double?,
	cacheDurationSeconds: Double?,
	fallback: PositionInfo,
): PositionInfo {
	val activeValue = activeSeconds?.takeIf { it.isFinite() && it >= 0.0 } ?: return fallback
	val active = activeValue.seconds
	val duration = durationSeconds
		?.takeIf { it.isFinite() && it >= 0.0 }
		?.seconds
		?: fallback.duration
	val cacheEnd = cacheEndSeconds?.takeIf { it.isFinite() && it >= 0.0 }?.seconds
	val cacheDuration = cacheDurationSeconds?.takeIf { it.isFinite() && it >= 0.0 }?.seconds
	val buffered = maxOf(
		active,
		when {
			cacheDuration != null -> active + cacheDuration
			cacheEnd != null -> cacheEnd
			else -> fallback.buffer
		},
	).let { value ->
		if (duration > Duration.ZERO) minOf(value, duration) else value
	}
	return PositionInfo(active, buffered, duration)
}

private fun Double.toLibMPVString() = String.format(Locale.US, "%.3f", this)

internal enum class LibMPVSeekPrecision(val argument: String) {
	EXACT("absolute+exact"),
	KEYFRAME("absolute+keyframes"),
}

internal data class LibMPVSeekRequest(
	val position: Duration,
	val precision: LibMPVSeekPrecision,
	val origin: Duration? = null,
)

internal class LibMPVScrubState {
	private var previewArmed = false
	private var pendingPosition: Duration? = null
	private var origin: Duration? = null

	fun begin(position: Duration) {
		previewArmed = true
		pendingPosition = null
		if (origin == null) origin = position
	}

	fun seek(position: Duration): LibMPVSeekRequest {
		val precision = if (previewArmed) LibMPVSeekPrecision.KEYFRAME else LibMPVSeekPrecision.EXACT
		previewArmed = false
		pendingPosition = if (precision == LibMPVSeekPrecision.KEYFRAME) position else null
		return LibMPVSeekRequest(position, precision)
	}

	fun finish(): LibMPVSeekRequest? {
		previewArmed = false
		val position = pendingPosition
		pendingPosition = null
		val request = position?.let { LibMPVSeekRequest(it, LibMPVSeekPrecision.EXACT, origin) }
		origin = null
		return request
	}

	fun reset() {
		previewArmed = false
		pendingPosition = null
		origin = null
	}
}

internal fun mpvHdrMode(gamma: String?, dolbyVisionProfile: Int?, hasHdr10Plus: Boolean): String? = when {
	dolbyVisionProfile != null -> "Dolby Vision (Profile $dolbyVisionProfile)"
	hasHdr10Plus -> "HDR10+"
	gamma == "pq" -> "HDR10"
	gamma == "hlg" -> "HLG"
	gamma == "scrgb" -> "scRGB (HDR)"
	gamma == "v-log" -> "Panasonic V-Log"
	gamma == "s-log1" -> "Sony S-Log1"
	gamma == "s-log2" -> "Sony S-Log2"
	gamma == "st428" -> "DCI ST 428"
	gamma == "bt.1886" -> "SDR (BT.1886)"
	gamma == "srgb" -> "SDR (sRGB)"
	gamma?.startsWith("gamma") == true -> "SDR ($gamma)"
	gamma != null -> gamma
	else -> null
}

internal fun mpvHdrPipeline(
	gamma: String?,
	dolbyVisionProfile: Int?,
	hasHdr10Plus: Boolean,
	videoOutput: String?,
): String? {
	val source = mpvHdrMode(gamma, dolbyVisionProfile, hasHdr10Plus) ?: return null
	if (dolbyVisionProfile == null || videoOutput == "mediacodec_embed") return source

	val output = if (videoOutput == "gpu" || videoOutput == "gpu-next") {
		mpvHdrMode(gamma, null, hasHdr10Plus)?.let { if (gamma == "pq") "$it/PQ" else it }
	} else null
	return "$source \u2192 ${output ?: "Unknown"}"
}

internal fun mpvGpuApi(currentContext: String?): String? =
	when (currentContext) {
		"android" -> "opengl"
		"androidvk" -> "vulkan"
		else -> null
	}

internal fun mpvSelectionDisplay(requested: String, actual: String?) =
	actual?.let { if (requested != it) "$requested \u2192 $it" else it }

internal fun mpvGpuApiDisplay(
	requested: String,
	actual: String?,
	requestedVersion: String?,
	actualVersion: String?,
): String? {
	actual ?: return null
	fun apiVersion(api: String, version: String?) = listOfNotNull(api, version).joinToString(" ")
	return if (requested != actual) {
		"${apiVersion(requested, requestedVersion)} \u2192 ${apiVersion(actual, actualVersion)}"
	} else {
		apiVersion(actual, actualVersion)
	}
}

internal fun mpvSubtitleMarginY(bottomPaddingFraction: Float, canvasHeight: Int) =
	(bottomPaddingFraction * canvasHeight).roundToInt().coerceIn(0, canvasHeight.coerceAtLeast(0))

// Android paints a centered stroke and covers its inner half with the glyph fill.
internal fun mpvSubtitleOutlineSize(density: Float) = (2f * density).roundToInt() / 2f

internal fun mpvSubtitleFontSize(textSizeDp: Float, density: Float, fontHeightEm: Float): Float {
	val size = textSizeDp.takeIf { it.isFinite() && it > 0f } ?: 24f
	val pixelDensity = density.takeIf { it.isFinite() && it > 0f } ?: 1f
	val fontHeight = fontHeightEm.takeIf { it.isFinite() && it > 0f } ?: 1f
	return (size * pixelDensity * fontHeight).coerceIn(1f, 9000f)
}

internal fun Duration?.mpvStartOption() =
	this?.takeIf { it > Duration.ZERO }?.let { "start=${it.inWholeMilliseconds / 1_000.0}" }

internal fun localAudioConversionCodec(inputFormat: String?, outputFormat: String?): String? =
	outputFormat
		?.takeIf { inputFormat != null && !inputFormat.startsWith("spdif") && it.startsWith("spdif-") }
		?.removePrefix("spdif-")
		?.takeIf(String::isNotEmpty)

internal fun formatLibMPVBufferDetails(
	bufferedBytes: Long?,
	isPausedForCache: Boolean,
	isCacheIdle: Boolean,
	cacheSpeed: Double?,
) = buildList {
	bufferedBytes?.formatBufferBytes()?.let(::add)
	if (isPausedForCache) add("paused") else if (isCacheIdle) add("idle")
	if (!isCacheIdle) {
		cacheSpeed
			?.takeIf { it.isFinite() && it > 0 }
			?.toLong()
			?.formatBufferBytes()
			?.let { add("$it/s") }
	}
}.joinToString(", ").takeIf(String::isNotEmpty)

private fun Int.mpvColor() = String.format(Locale.US, "#%08X", toLong() and 0xFFFF_FFFFL)

private fun Int.alpha() = this ushr 24 and 0xFF

private const val VIDEO_TRANSFER_PROPERTY = "video-params/gamma"
