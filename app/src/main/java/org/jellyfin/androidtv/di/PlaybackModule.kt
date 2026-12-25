package org.jellyfin.androidtv.di

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.getSystemService
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.preference.ExoPlayerBackendSettings
import org.jellyfin.androidtv.preference.LibVLCBackendSettings
import org.jellyfin.androidtv.preference.LibMPVBackendSettings
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.preference.UserSettingPreferences
import org.jellyfin.androidtv.preference.isAudioPassthroughEnabled
import org.jellyfin.androidtv.preference.managedAudioPassthroughMimeTypes
import org.jellyfin.androidtv.preference.constant.AudioBehavior
import org.jellyfin.androidtv.preference.libVLCAudioOutput
import org.jellyfin.androidtv.preference.libVLCDecoder
import org.jellyfin.androidtv.preference.mpvDecoder
import org.jellyfin.androidtv.preference.playbackBackend
import org.jellyfin.androidtv.preference.preferExoPlayerFfmpeg
import org.jellyfin.androidtv.preference.preferExoPlayerFfmpegAudioForLiveTv
import org.jellyfin.androidtv.preference.preferExoPlayerFfmpegVideo
import org.jellyfin.androidtv.preference.preferExoPlayerFfmpegVideoForLiveTv
import org.jellyfin.androidtv.preference.constant.PlaybackBackend
import org.jellyfin.androidtv.preference.constant.libVLCPlaybackOptions
import org.jellyfin.androidtv.preference.constant.libVLCStartupOptions
import org.jellyfin.androidtv.preference.constant.mpvPlaybackOptions
import org.jellyfin.androidtv.preference.constant.toPlaybackBufferOptions
import org.jellyfin.androidtv.ui.browsing.MainActivity
import org.jellyfin.androidtv.ui.playback.MediaManager
import org.jellyfin.androidtv.ui.playback.PlaybackLauncher
import org.jellyfin.androidtv.util.DeviceGraphicsInfoProvider
import org.jellyfin.androidtv.ui.playback.VideoQueueManager
import org.jellyfin.androidtv.ui.playback.rewrite.RewriteMediaManager
import org.jellyfin.androidtv.util.AndroidVersion
import org.jellyfin.androidtv.util.languageCodesMatch
import org.jellyfin.androidtv.util.sdk.isLiveTv
import org.jellyfin.androidtv.util.TrackSelectionResolver
import org.jellyfin.androidtv.util.profile.createDeviceProfile
import org.jellyfin.androidtv.util.profile.MediaCodecCapabilitiesTest
import org.jellyfin.androidtv.util.profile.createDoviPlaybackPlan
import org.jellyfin.androidtv.util.profile.DoviPlaybackNegotiationStore
import org.jellyfin.androidtv.util.profile.retainsDoviDecision
import org.jellyfin.androidtv.util.profile.getSupportedDisplayHdrTypes
import org.jellyfin.androidtv.util.profile.getSupportedMPVPassthroughAudioMimes
import org.jellyfin.androidtv.util.profile.softwareCodecsEnabledForProfile
import org.jellyfin.playback.core.playbackManager
import org.jellyfin.playback.core.PlaybackManager
import org.jellyfin.playback.core.plugin.playbackPlugin
import org.jellyfin.playback.core.queue.QueueEntry
import org.jellyfin.playback.dovi.doviTransformationSuppressed
import org.jellyfin.playback.jellyfin.jellyfinPlugin
import org.jellyfin.playback.jellyfin.JellyfinDeviceProfileRequest
import org.jellyfin.playback.jellyfin.queue.baseItem
import org.jellyfin.playback.jellyfin.queue.mediaSourceId
import org.jellyfin.playback.jellyfin.mediastream.JellyfinMediaStreamOptions
import org.jellyfin.playback.libvlc.LibVLCBackend
import org.jellyfin.playback.libvlc.LibVLCInstanceOptions
import org.jellyfin.playback.mpv.LibMPVBackend
import org.jellyfin.playback.media3.exoplayer.ExoPlayerBackend
import org.jellyfin.playback.media3.exoplayer.ExoPlayerOptions
import org.jellyfin.playback.media3.session.MediaSessionOptions
import org.jellyfin.playback.media3.session.media3SessionPlugin
import org.jellyfin.sdk.api.client.HttpClientOptions
import org.jellyfin.sdk.api.okhttp.OkHttpFactory
import org.jellyfin.sdk.model.api.BaseItemDto
import org.koin.android.ext.koin.androidContext
import org.koin.core.scope.Scope
import org.koin.dsl.module
import org.jellyfin.androidtv.util.AppLogging
import timber.log.Timber
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import org.jellyfin.androidtv.ui.playback.PlaybackManager as LegacyPlaybackManager

val playbackModule = module {
	single { DoviPlaybackNegotiationStore() }
	single { LegacyPlaybackManager(get()) }
	single { VideoQueueManager(get()) }
	single<MediaManager> { RewriteMediaManager(get(), get()) }

	single { PlaybackLauncher(get(), get(), get(), get()) }

	single<HttpDataSource.Factory> {
		val okHttpFactory = get<OkHttpFactory>()
		val httpClientOptions = get<HttpClientOptions>().copy(
			// Disable request timeout for media playback as this causes issues with Live TV
			requestTimeout = Duration.ZERO
		)

		OkHttpDataSource.Factory(okHttpFactory.createClient(httpClientOptions))
	}

	single { createExoPlayerBackend() }
	single { createLibVLCBackend() }
	single { createLibMPVBackend() }
	// Share the deferred player so login cleanup can stop existing playback without starting a backend.
	single { lazy { createPlaybackManager() } }
	single { get<Lazy<PlaybackManager>>().value }
	single { ExoPlayerBackendSettings(get(), get()) }
	single { LibVLCBackendSettings(get(), get()) }
	single {
		val userPreferences = get<UserPreferences>()
		LibMPVBackendSettings(
			userPreferences = userPreferences,
			backend = get<LibMPVBackend>(),
			playbackOptionsProvider = { userPreferences.detectedMPVPlaybackOptions(androidContext()) },
		)
	}
}

private fun Scope.createExoPlayerBackend(): ExoPlayerBackend {
	val userPreferences = get<UserPreferences>()
	val exoPlayerOptions = ExoPlayerOptions(
		isAudioPassthroughEnabled = userPreferences::isAudioPassthroughEnabled,
		convertToSupportedSurround = { userPreferences[UserPreferences.audioBehaviour] == AudioBehavior.TRANSCODE_TO_PASSTHROUGH },
		downmixToStereo = { userPreferences[UserPreferences.audioBehaviour] == AudioBehavior.DOWNMIX_TO_STEREO },
		surroundVolumeBoost = { userPreferences[UserPreferences.surroundVolumeBoost] },
		preferFfmpegAudio = { userPreferences[UserPreferences.preferExoPlayerFfmpeg] },
		preferFfmpegAudioForLiveTv = { userPreferences[UserPreferences.preferExoPlayerFfmpegAudioForLiveTv] },
		preferFfmpegVideo = { userPreferences[UserPreferences.preferExoPlayerFfmpegVideo] },
		preferFfmpegVideoForLiveTv = { userPreferences[UserPreferences.preferExoPlayerFfmpegVideoForLiveTv] },
		enableLibass = userPreferences[UserPreferences.assDirectPlay],
		libassRenderType = userPreferences[UserPreferences.libassRenderType].assRenderType,
		libassGlyphSize = userPreferences[UserPreferences.libassGlyphSize].glyphs,
		libassCacheSize = userPreferences[UserPreferences.libassCacheSize].megabytes,
		libassMaxRenderPixels = userPreferences[UserPreferences.libassMaxRenderPixels].pixels,
		libassMaxFps = userPreferences[UserPreferences.libassMaxFps].framesPerSecond,
		parseSubtitlesDuringExtraction = userPreferences[UserPreferences.exoPlayerParseSubtitlesDuringExtraction],
		enableDebugLogging = userPreferences[UserPreferences.debuggingEnabled],
		baseDataSourceFactory = get<HttpDataSource.Factory>(),
	)
	return ExoPlayerBackend(
		context = androidContext(),
		exoPlayerOptions = exoPlayerOptions,
	)
}

private fun Scope.createLibVLCBackend(): LibVLCBackend {
	val userPreferences = get<UserPreferences>()
	return LibVLCBackend(
		context = androidContext(),
		instanceOptionsProvider = {
			LibVLCInstanceOptions(
				arguments = userPreferences.libVLCStartupOptions(),
				audioOutput = userPreferences[UserPreferences.libVLCAudioOutput].vlcValue,
			)
		},
		videoDecoderProvider = { userPreferences[UserPreferences.libVLCDecoder].decoder },
		playbackOptionsProvider = { userPreferences.libVLCPlaybackOptions() },
		nativeLogSink = AppLogging::appendNativeLog,
	)
}

private fun Scope.createLibMPVBackend(): LibMPVBackend {
	val userPreferences = get<UserPreferences>()
	return LibMPVBackend(
		context = androidContext(),
		videoDecoderProvider = { userPreferences[UserPreferences.mpvDecoder].decoder },
		playbackOptionsProvider = { userPreferences.detectedMPVPlaybackOptions(androidContext()) },
		gpuApiVersionProvider = { api -> DeviceGraphicsInfoProvider.getNow()?.apiVersion(api) },
		languageMatcher = ::languageCodesMatch,
		subtitleClient = { get<OkHttpFactory>().createClient(get<HttpClientOptions>().copy(requestTimeout = Duration.ZERO)) },
	)
}

private fun UserPreferences.detectedMPVPlaybackOptions(context: Context) = mpvPlaybackOptions {
	getSupportedMPVPassthroughAudioMimes(context, managedAudioPassthroughMimeTypes)
}

fun Scope.createPlaybackManager() = playbackManager(androidContext()) {
	val activityIntent = Intent(get(), MainActivity::class.java)
	val pendingIntent = PendingIntent.getActivity(get(), 0, activityIntent, PendingIntent.FLAG_IMMUTABLE)

	val notificationChannelId = "session"
	if (AndroidVersion.isAtLeastO) {
		val channel = NotificationChannel(
			notificationChannelId,
			notificationChannelId,
			NotificationManager.IMPORTANCE_LOW
		)
		channel.setShowBadge(false)
		NotificationManagerCompat.from(get()).createNotificationChannel(channel)
	}

	val userPreferences = get<UserPreferences>()
	val playbackBackend = userPreferences[UserPreferences.playbackBackend]
	val mpvDecoder = userPreferences[UserPreferences.mpvDecoder]
	val backend = when (playbackBackend) {
		PlaybackBackend.SAME_VIDEO_PLAYER,
		PlaybackBackend.EXOPLAYER -> get<ExoPlayerBackend>()
		PlaybackBackend.LIBVLC -> get<LibVLCBackend>()
		PlaybackBackend.MPV -> get<LibMPVBackend>()
	}
	install(playbackPlugin { provide(backend) })

	val mediaSessionOptions = MediaSessionOptions(
		channelId = notificationChannelId,
		notificationId = 1,
		iconSmall = R.drawable.app_icon_foreground,
		openIntent = pendingIntent,
	)
	install(media3SessionPlugin(get(), mediaSessionOptions))

	val profileSoftwareCodecsEnabled = softwareCodecsEnabledForProfile(
		backend = playbackBackend,
		mpvDecoder = mpvDecoder,
		softwareCodecsEnabled = userPreferences[UserPreferences.softwareCodecsEnabled],
	)
	val doviMediaTest = MediaCodecCapabilitiesTest(profileSoftwareCodecsEnabled)
	val doviNegotiations = get<DoviPlaybackNegotiationStore>()
	val deviceProfileBuilder = { queueEntry: QueueEntry ->
		val doviPlan = queueEntry.baseItem?.let { item ->
			createDoviPlaybackPlan(
				item = item,
				mediaSourceId = queueEntry.mediaSourceId,
				userPreferences = userPreferences,
				mediaTest = doviMediaTest,
				retrySuppressed = queueEntry.doviTransformationSuppressed == true,
				displayHdrTypes = getSupportedDisplayHdrTypes(androidContext()),
			)
		}
		if (doviPlan != null) {
			Timber.i(
				"Dolby Vision negotiation itemId=%s range=%s route=%s reason=%s",
				queueEntry.baseItem?.id,
				doviPlan.sourceRangeType,
				doviPlan.decision.route,
				doviPlan.decision.reason,
			)
		}
		val (profile, token) = doviNegotiations.prepare(queueEntry, doviPlan) {
			createDeviceProfile(
				context = androidContext(),
				userPreferences = userPreferences,
				serverVersion = get(),
				doviPlaybackPlan = doviPlan,
				softwareCodecsEnabled = profileSoftwareCodecsEnabled,
				mediaTest = doviMediaTest,
				enableFfmpegAudio = get<PlaybackManager>().backend is ExoPlayerBackend,
				enableMpvAudio = get<PlaybackManager>().backend is LibMPVBackend,
				enableFfmpegVideo = get<PlaybackManager>().backend is ExoPlayerBackend && (
					userPreferences[UserPreferences.preferExoPlayerFfmpegVideo] ||
						(queueEntry.baseItem?.isLiveTv() == true && userPreferences[UserPreferences.preferExoPlayerFfmpegVideoForLiveTv])
					),
			)
		}
		JellyfinDeviceProfileRequest(profile, token, protectsHlsVideoCopy = backend is ExoPlayerBackend)
	}
	val videoQueueManager = get<VideoQueueManager>()
	install(jellyfinPlugin(
		api = get(),
		deviceProfileBuilder = deviceProfileBuilder,
		mediaStreamOptionsProvider = { item, mediaSourceId ->
			createJellyfinMediaStreamOptions(
				item = item,
				mediaSourceId = mediaSourceId,
				videoQueueManager = videoQueueManager,
				userPreferences = userPreferences,
			)
		},
		lifecycle = ProcessLifecycleOwner.get().lifecycle,
		liveTvDirectPlayEnabled = { userPreferences[UserPreferences.liveTvDirectPlayEnabled] },
		networkAvailable = { androidContext().isNetworkAvailable() },
		doviDecisionValidator = { queueEntry, token, mediaSource, conversionMethod, expectedDecision ->
			if (
				mediaSource == null ||
				!conversionMethod.retainsDoviDecision()
			) {
				doviNegotiations.cancel(queueEntry, token)
			} else {
				doviNegotiations.complete(queueEntry, token, mediaSource, expectedDecision)
			}
		},
	))

	// Options
	val userSettingPreferences = get<UserSettingPreferences>()
	defaultRewindAmount = { userSettingPreferences[UserSettingPreferences.skipBackLength].milliseconds }
	defaultFastForwardAmount = { userSettingPreferences[UserSettingPreferences.skipForwardLength].milliseconds }
	bufferOptions = { userPreferences[UserPreferences.bufferLength].toPlaybackBufferOptions() }
}

private fun createJellyfinMediaStreamOptions(
	item: BaseItemDto,
	mediaSourceId: String?,
	videoQueueManager: VideoQueueManager,
	userPreferences: UserPreferences,
): JellyfinMediaStreamOptions {
	val mediaSource = item.mediaSources
		?.firstOrNull { mediaSource -> mediaSourceId == null || mediaSource.id == mediaSourceId }
		?: item.mediaSources?.firstOrNull()

	return JellyfinMediaStreamOptions(
		audioStreamIndex = TrackSelectionResolver.resolvePlaybackAudioStreamIndex(item, mediaSource, videoQueueManager),
		subtitleStreamIndex = TrackSelectionResolver.resolvePlaybackSubtitleStreamIndex(item, mediaSource, videoQueueManager, usePreparedIndex = true),
		alwaysBurnInSubtitleWhenTranscoding = userPreferences[UserPreferences.subtitlesBurnDuringTranscode],
	)
}

@Suppress("DEPRECATION")
private fun Context.isNetworkAvailable(): Boolean {
	val connectivityManager = getSystemService<ConnectivityManager>() ?: return true
	fun fallbackConnected() = connectivityManager.activeNetworkInfo?.isConnectedOrConnecting == true

	if (AndroidVersion.sdkInt < 23) {
		return fallbackConnected()
	}

	val network = connectivityManager.activeNetwork ?: return fallbackConnected()
	val capabilities = connectivityManager.getNetworkCapabilities(network) ?: return fallbackConnected()
	return capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
		capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
		capabilities.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) ||
		capabilities.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) ||
		capabilities.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
		capabilities.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) ||
		fallbackConnected()
}
