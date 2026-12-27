package org.jellyfin.playback.jellyfin.mediastream

import org.jellyfin.playback.core.mediastream.MediaConversionMethod
import org.jellyfin.playback.core.mediastream.MediaStreamResolver
import org.jellyfin.playback.core.mediastream.PlayableMediaStream
import org.jellyfin.playback.core.backend.createPlaybackErrorOrigin
import org.jellyfin.playback.core.queue.QueueEntry
import org.jellyfin.playback.core.queue.liveStreamTargetOffset
import org.jellyfin.playback.dovi.DoviDecision
import org.jellyfin.playback.dovi.doviDecision
import org.jellyfin.playback.jellyfin.DoviNegotiationOwner
import org.jellyfin.playback.jellyfin.JellyfinDeviceProfileProvider
import org.jellyfin.playback.jellyfin.JellyfinMediaStreamOptionsProvider
import org.jellyfin.playback.jellyfin.livetv.LiveTvPlaybackPolicy
import org.jellyfin.playback.jellyfin.queue.baseItem
import org.jellyfin.playback.jellyfin.queue.forceTranscoding
import org.jellyfin.playback.jellyfin.queue.forceTranscodingRecoveryAttempts
import org.jellyfin.playback.jellyfin.queue.forceTranscodingSourceBitrate
import org.jellyfin.playback.jellyfin.queue.liveStreamId
import org.jellyfin.playback.jellyfin.queue.mediaSourceId
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.extensions.audioApi
import org.jellyfin.sdk.api.client.extensions.mediaInfoApi
import org.jellyfin.sdk.api.client.extensions.videoApi
import org.jellyfin.sdk.model.api.BaseItemDto
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaProtocol
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.MediaType
import org.jellyfin.sdk.model.api.PlaybackInfoDto
import org.jellyfin.sdk.model.extensions.inWholeTicks
import timber.log.Timber
import kotlin.time.Duration

class JellyfinMediaStreamResolver(
	private val api: ApiClient,
	private val deviceProfileBuilder: JellyfinDeviceProfileProvider,
	private val mediaStreamOptionsProvider: JellyfinMediaStreamOptionsProvider = { _, _ ->
		JellyfinMediaStreamOptions()
	},
	private val liveTvPlaybackPolicy: LiveTvPlaybackPolicy = LiveTvPlaybackPolicy(),
	private val doviDecisionValidator: (QueueEntry, Long, MediaSourceInfo?, MediaConversionMethod?, DoviDecision?) -> Unit = { _, _, _, _, _ -> },
) : MediaStreamResolver {
	companion object {
		private val supportedMediaTypes = arrayOf(MediaType.VIDEO, MediaType.AUDIO)
		private const val LIVE_TV_UNKNOWN_SOURCE_BITRATE = 40_000_000
	}

	override suspend fun getStream(
		queueEntry: QueueEntry,
		startPosition: Duration?,
	): PlayableMediaStream? {
		val baseItem = queueEntry.baseItem
		if (baseItem == null) return null

		val isLiveTv = liveTvPlaybackPolicy.isLiveTv(baseItem)
		val mediaType = when {
			isLiveTv -> MediaType.VIDEO
			else -> baseItem.mediaType
		}
		if (!supportedMediaTypes.contains(mediaType)) return null

		val preferDirectPlay = isLiveTv && queueEntry.forceTranscoding == false

		val playbackOptions = liveTvPlaybackPolicy.getPlaybackOptions(baseItem)
		var forceTranscoding = queueEntry.forceTranscoding == true
		// Live TV tracks may be incomplete before PlaybackInfo opens and probes the stream.
		// Preserve saved indexes until the returned source can validate them.
		val mediaStreamOptionsItem = if (isLiveTv) baseItem.copy(mediaSources = null) else baseItem
		val mediaStreamOptions = mediaStreamOptionsProvider(mediaStreamOptionsItem, queueEntry.mediaSourceId)
		val playbackInfoMediaSourceId = queueEntry.mediaSourceId.takeUnless { isLiveTv }
		val profileRequest = deviceProfileBuilder(queueEntry)
		val profile = profileRequest.profile
		val requestedDoviDecision = queueEntry.doviDecision
		val doviNegotiation = DoviNegotiationOwner(
			queueEntry,
			profileRequest.requestToken,
			requestedDoviDecision,
			doviDecisionValidator,
		)
		return doviNegotiation.run { negotiation ->
			var mediaInfo = getPlaybackInfo(
				item = baseItem,
				mediaSourceId = playbackInfoMediaSourceId,
				startPosition = startPosition,
				playbackOptions = playbackOptions,
				forceTranscoding = forceTranscoding,
				mediaStreamOptions = mediaStreamOptions,
				profile = profile,
			)

			val liveTvSourceBitrate = mediaInfo.mediaSource.liveTvSourceBitrate()
			val forceLiveTvTranscoding =
				isLiveTv &&
				!preferDirectPlay &&
				!forceTranscoding &&
				shouldForceLiveTvTranscoding(profile.maxStreamingBitrate, liveTvSourceBitrate)
			var resolvedMediaStreamOptions = mediaStreamOptionsProvider(
				baseItem.copy(mediaSources = listOf(mediaInfo.mediaSource)),
				mediaInfo.mediaSource.id,
			)
			val directPlayAvailable =
				!forceTranscoding &&
				playbackOptions.enableDirectPlay &&
				mediaInfo.mediaSource.supportsDirectPlay
			val serverOutputAvailable =
				mediaInfo.mediaSource.transcodingUrl != null &&
				(
					(!forceTranscoding && playbackOptions.enableDirectStream && mediaInfo.mediaSource.supportsDirectStream) ||
						mediaInfo.mediaSource.supportsTranscoding
				)
			if (forceLiveTvTranscoding) {
				forceTranscoding = true
				Timber.i("Forcing Live TV transcoding because source bitrate %s exceeds configured bitrate %s", liveTvSourceBitrate, profile.maxStreamingBitrate)
			}
			// Server-generated URLs encode track choices, so renegotiate once when the
			// returned track list changes the requested selection.
			val renegotiateServerOutput =
				!directPlayAvailable && serverOutputAvailable && resolvedMediaStreamOptions != mediaStreamOptions
			if (forceLiveTvTranscoding || renegotiateServerOutput) {
				val openedMediaSource = mediaInfo.mediaSource
				// Reuse the opened source so this request cannot open another tuner session.
				mediaInfo = getPlaybackInfo(
					item = baseItem,
					mediaSourceId = openedMediaSource.id,
					liveStreamId = openedMediaSource.liveStreamId,
					startPosition = startPosition,
					playbackOptions = playbackOptions,
					forceTranscoding = forceTranscoding,
					mediaStreamOptions = resolvedMediaStreamOptions,
					profile = profile,
				)
				resolvedMediaStreamOptions = mediaStreamOptionsProvider(
					baseItem.copy(mediaSources = listOf(mediaInfo.mediaSource)),
					mediaInfo.mediaSource.id,
				)
			}
			val serverMediaStreamOptions = JellyfinMediaStreamOptions(
				audioStreamIndex = mediaInfo.mediaSource.defaultAudioStreamIndex,
				subtitleStreamIndex = mediaInfo.mediaSource.defaultSubtitleStreamIndex,
			)
			val stream = when {
				// Direct play video
				!forceTranscoding && playbackOptions.enableDirectPlay && mediaInfo.mediaSource.supportsDirectPlay && mediaType == MediaType.VIDEO -> mediaInfo.toStream(
					queueEntry = queueEntry,
					conversionMethod = MediaConversionMethod.None,
					url = mediaInfo.getDirectPlayVideoUrl(baseItem),
					mediaStreamOptions = resolvedMediaStreamOptions,
				)

				// Direct play audio
				!forceTranscoding && playbackOptions.enableDirectPlay && mediaInfo.mediaSource.supportsDirectPlay && mediaType == MediaType.AUDIO -> mediaInfo.toStream(
					queueEntry = queueEntry,
					conversionMethod = MediaConversionMethod.None,
					mediaStreamOptions = resolvedMediaStreamOptions,
					url = api.audioApi.getAudioStreamUrl(
						itemId = baseItem.id,
						container = mediaInfo.mediaSource.container,
						mediaSourceId = mediaInfo.mediaSource.id,
						static = true,
						tag = mediaInfo.mediaSource.eTag,
						liveStreamId = mediaInfo.mediaSource.liveStreamId,
					)
				)

				// Remux (direct stream)
				!forceTranscoding && playbackOptions.enableDirectStream && mediaInfo.mediaSource.supportsDirectStream && mediaInfo.mediaSource.transcodingUrl != null -> mediaInfo.toStream(
					queueEntry = queueEntry,
					conversionMethod = MediaConversionMethod.Remux,
					url = api.createUrl(requireNotNull(mediaInfo.mediaSource.transcodingUrl), ignorePathParameters = true),
					mediaStreamOptions = serverMediaStreamOptions,
				)

				// Transcode
				mediaInfo.mediaSource.supportsTranscoding && mediaInfo.mediaSource.transcodingUrl != null -> mediaInfo.toStream(
					queueEntry = queueEntry,
					conversionMethod = if (
						!forceTranscoding && profileRequest.protectsHlsVideoCopy &&
							mediaInfo.mediaSource.isHlsVideoCopyCandidate(
								clientTransformsVideo = requestedDoviDecision?.request != null,
							)
					) MediaConversionMethod.Remux else MediaConversionMethod.Transcode,
					url = api.createUrl(requireNotNull(mediaInfo.mediaSource.transcodingUrl), ignorePathParameters = true),
					mediaStreamOptions = serverMediaStreamOptions,
				)

				// No compatible stream found
				else -> null
			}

			Timber.tag("AudioSelection").i(
				"final item=%s method=%s resolvedLocal=%s serverDefault=%s selected=%s",
				baseItem.id, stream?.conversionMethod, resolvedMediaStreamOptions.audioStreamIndex,
				mediaInfo.mediaSource.defaultAudioStreamIndex, stream?.selectedAudioStreamIndex,
			)
			negotiation.finish(mediaInfo.mediaSource, stream?.conversionMethod)

			val acceptedMediaSourceId = mediaInfo.mediaSource.id
			val acceptedLiveStreamId = mediaInfo.mediaSource.liveStreamId
			val acceptedSource = mediaInfo.mediaSource
			stream?.copy(onAccepted = {
				// Track selection must use the probed source that produced this stream.
				// Preserve VOD versions in order; old opened Live TV sources are obsolete.
				queueEntry.baseItem = queueEntry.baseItem?.let { item ->
					val sources = item.mediaSources.orEmpty()
					val updatedSources = when {
						isLiveTv -> listOf(acceptedSource)
						sources.any { it.id == acceptedMediaSourceId } -> sources.map { if (it.id == acceptedMediaSourceId) acceptedSource else it }
						else -> sources + acceptedSource
					}
					item.copy(mediaSources = updatedSources)
				}
				queueEntry.mediaSourceId = acceptedMediaSourceId
				queueEntry.liveStreamId = acceptedLiveStreamId
				if (preferDirectPlay) {
					queueEntry.liveStreamTargetOffset = LiveTvPlaybackPolicy.INITIAL_LIVE_STREAM_TARGET_OFFSET
					queueEntry.forceTranscoding = null
				}
				if (forceLiveTvTranscoding) {
					queueEntry.forceTranscoding = true
					queueEntry.forceTranscodingRecoveryAttempts = null
					queueEntry.forceTranscodingSourceBitrate = liveTvSourceBitrate
				}
			})
		}
	}

	private suspend fun getPlaybackInfo(
		item: BaseItemDto,
		mediaSourceId: String? = null,
		liveStreamId: String? = null,
		startPosition: Duration? = null,
		playbackOptions: LiveTvPlaybackPolicy.PlaybackOptions,
		forceTranscoding: Boolean,
		mediaStreamOptions: JellyfinMediaStreamOptions,
		profile: DeviceProfile,
	): MediaInfo {
		val requestedAudio = mediaStreamOptions.audioStreamIndex?.takeIf { it >= 0 }
		Timber.tag("AudioSelection").i("PlaybackInfo request item=%s audio=%s", item.id, requestedAudio)
		val response by api.mediaInfoApi.getPostedPlaybackInfo(
			itemId = item.id,
			data = PlaybackInfoDto(
				mediaSourceId = mediaSourceId,
				liveStreamId = liveStreamId,
				startTimeTicks = startPosition?.inWholeTicks,
				deviceProfile = profile,
				maxStreamingBitrate = profile.maxStreamingBitrate,
				enableDirectPlay = playbackOptions.enableDirectPlay && !forceTranscoding,
				enableDirectStream = playbackOptions.enableDirectStream && !forceTranscoding,
				enableTranscoding = true,
				audioStreamIndex = requestedAudio,
				subtitleStreamIndex = mediaStreamOptions.subtitleStreamIndex,
				allowVideoStreamCopy = !forceTranscoding,
				allowAudioStreamCopy = true,
				autoOpenLiveStream = playbackOptions.autoOpenLiveStream,
				alwaysBurnInSubtitleWhenTranscoding = mediaStreamOptions.alwaysBurnInSubtitleWhenTranscoding,
			)
		)

		if (response.errorCode != null) {
			error("Failed to get media info for item ${item.id} source ${mediaSourceId}: ${response.errorCode}")
		}

		val isLiveTv = liveTvPlaybackPolicy.isLiveTv(item)
		val mediaSource = response.mediaSources
			// Filter out invalid streams (like strm files)
			.filter { isLiveTv || (it.protocol == MediaProtocol.FILE && !it.isRemote) }
			// Select first media source
			.firstOrNull { mediaSourceId == null || it.id == mediaSourceId }

		requireNotNull(mediaSource) {
			"Failed to get media info for item ${item.id} source ${mediaSourceId}: media source missing in response"
		}

		val audioTracks = mediaSource.mediaStreams.orEmpty().filter { it.type == MediaStreamType.AUDIO }
		Timber.tag("AudioSelection").i(
			"PlaybackInfo response item=%s serverDefault=%s tracks=%s",
			item.id, mediaSource.defaultAudioStreamIndex,
			audioTracks.joinToString { "${it.index}:${it.language}/${it.codec} default=${it.isDefault} forced=${it.isForced}" },
		)
		return MediaInfo(
			playSessionId = response.playSessionId.orEmpty(),
			mediaSource = mediaSource.copy(
				transcodingUrl = mediaSource.transcodingUrl?.withDtsEncodingBitrateFloor(),
			)
		)
	}

	private fun shouldForceLiveTvTranscoding(maxStreamingBitrate: Int?, sourceBitrate: Int?): Boolean {
		val maxBitrate = maxStreamingBitrate?.takeIf { it > 0 } ?: return false
		val source = sourceBitrate ?: LIVE_TV_UNKNOWN_SOURCE_BITRATE

		return maxBitrate < source
	}

	private fun MediaSourceInfo.liveTvSourceBitrate(): Int? {
		val streams = mediaStreams.orEmpty()
		val videoBitrate = streams
			.firstOrNull { it.type == MediaStreamType.VIDEO }
			?.bitRate
			?.takeIf { it > 0 }
		val audioBitrate = streams
			.firstOrNull { it.type == MediaStreamType.AUDIO && it.index == defaultAudioStreamIndex }
			?: streams.firstOrNull { it.type == MediaStreamType.AUDIO }

		return listOfNotNull(videoBitrate, audioBitrate?.bitRate?.takeIf { it > 0 })
			.takeIf { it.isNotEmpty() }
			?.sum()
			?: bitrate?.takeIf { it > 0 }
	}

	private fun MediaInfo.getDirectPlayVideoUrl(item: BaseItemDto): String = when {
		mediaSource.isRemote && mediaSource.path != null -> mediaSource.path!!
		else -> api.videoApi.getVideoStreamUrl(
			itemId = item.id,
			container = mediaSource.container,
			mediaSourceId = mediaSource.id,
			static = true,
			tag = mediaSource.eTag,
			liveStreamId = mediaSource.liveStreamId,
		)
	}

	private fun MediaInfo.toStream(
		queueEntry: QueueEntry,
		conversionMethod: MediaConversionMethod,
		url: String,
		mediaStreamOptions: JellyfinMediaStreamOptions,
	) = PlayableMediaStream(
		identifier = playSessionId,
		conversionMethod = conversionMethod,
		container = getMediaStreamContainer(),
		tracks = getTracks(),
		queueEntry = queueEntry,
		url = url,
		externalSubtitles = getExternalSubtitles(api),
		selectedAudioStreamIndex = mediaStreamOptions.audioStreamIndex ?: mediaSource.defaultAudioStreamIndex,
		selectedSubtitleStreamIndex = mediaStreamOptions.subtitleStreamIndex ?: mediaSource.defaultSubtitleStreamIndex,
		errorOrigin = queueEntry.createPlaybackErrorOrigin(requireNotNull(mediaSource.id)),
	)

}
