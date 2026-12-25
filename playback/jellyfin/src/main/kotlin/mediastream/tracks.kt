package org.jellyfin.playback.jellyfin.mediastream

import org.jellyfin.playback.core.mediastream.ExternalSubtitle
import org.jellyfin.playback.core.mediastream.MediaStreamAudioTrack
import org.jellyfin.playback.core.mediastream.MediaStreamContainer
import org.jellyfin.playback.core.mediastream.MediaStreamSubtitleTrack
import org.jellyfin.playback.core.mediastream.MediaStreamVideoTrack
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import org.jellyfin.sdk.model.api.SubtitleDeliveryMethod

fun MediaInfo.getMediaStreamContainer() = MediaStreamContainer(
	format = mediaSource.container ?: mediaSource.transcodingContainer ?: "ts"
)

fun MediaInfo.getTracks() =
	mediaSource.mediaStreams
		.orEmpty()
		.mapNotNull(MediaStream::getMediaStreamTrack)

fun MediaInfo.getExternalSubtitles(api: ApiClient): List<ExternalSubtitle> =
	mediaSource.mediaStreams
		.orEmpty()
		.filter { it.type == MediaStreamType.SUBTITLE && it.deliveryMethod == SubtitleDeliveryMethod.EXTERNAL }
		.mapNotNull { stream ->
			val deliveryUrl = stream.deliveryUrl ?: return@mapNotNull null
			ExternalSubtitle(
				url = api.createUrl(deliveryUrl, ignorePathParameters = true),
				mimeType = subtitleMimeType(stream.codec),
				language = stream.language,
				title = stream.displayTitle,
				index = stream.index,
				isDefault = stream.isDefault,
				isForced = stream.isForced,
			)
		}

internal fun subtitleMimeType(codec: String?): String = when (codec?.lowercase()) {
	"srt", "subrip" -> "application/x-subrip"
	"ass", "ssa" -> "text/x-ssa"
	"vtt", "webvtt" -> "text/vtt"
	"ttml" -> "application/ttml+xml"
	"pgs", "pgssub", "hdmv_pgs_subtitle" -> "application/pgs"
	"vobsub", "dvdsub", "dvd_subtitle" -> "application/vobsub"
	"dvbsub", "dvb_subtitle" -> "application/dvbsubs"
	else -> "application/x-subrip" // default to SRT
}

fun MediaStream.getMediaStreamTrack() = when (type) {
	MediaStreamType.AUDIO -> getAudioTrack(this)
	MediaStreamType.VIDEO -> getVideoTrack(this)
	MediaStreamType.SUBTITLE -> getSubtitleTrack(this)

	// Ignore other track types
	MediaStreamType.EMBEDDED_IMAGE,
	MediaStreamType.DATA,
	MediaStreamType.LYRIC -> null
}

private fun getAudioTrack(stream: MediaStream): MediaStreamAudioTrack? {
	val codec = stream.codec ?: return null
	return MediaStreamAudioTrack(
		index = stream.index,
		codec = codec,
		bitrate = stream.bitRate ?: 0,
		channels = stream.channels ?: 1,
		sampleRate = stream.sampleRate ?: 0,
		language = stream.language,
		title = stream.displayTitle,
	)
}

private fun getVideoTrack(stream: MediaStream): MediaStreamVideoTrack? {
	val codec = stream.codec ?: return null
	return MediaStreamVideoTrack(
		index = stream.index,
		codec = codec,
		bitrate = stream.bitRate ?: 0,
		width = stream.width ?: 0,
		height = stream.height ?: 0,
		videoRange = stream.videoRangeType.name,
		realFrameRate = stream.referenceFrameRate ?: stream.realFrameRate,
		isInterlaced = stream.isInterlaced,
		profile = stream.profile,
		bitDepth = stream.bitDepth,
		dvProfile = stream.dvProfile,
		dvLevel = stream.dvLevel,
	)
}

private fun getSubtitleTrack(stream: MediaStream): MediaStreamSubtitleTrack {
	// Keep the server index and delivery method even when Jellyfin omits the codec.
	return MediaStreamSubtitleTrack(
		index = stream.index,
		codec = stream.codec.orEmpty(),
		language = stream.language,
		title = stream.displayTitle,
		isExternal = stream.deliveryMethod == SubtitleDeliveryMethod.EXTERNAL,
	)
}
