package org.jellyfin.playback.mpv

import org.jellyfin.playback.core.backend.TrackType
import org.jellyfin.playback.core.mediastream.MediaStreamAudioTrack
import org.jellyfin.playback.core.mediastream.MediaStreamSubtitleTrack
import org.jellyfin.playback.core.mediastream.MediaStreamTrack

/** MPV audio ID to source track. FFmpeg indices can shift when streams are omitted. */
internal fun mapMpvAudioTracks(
	sources: List<MediaStreamAudioTrack>,
	audio: List<LibMPVTrack>,
	languageMatcher: ((String?, String?) -> Boolean)?,
	serverSelectedIndex: Int? = null,
): Map<Int, MediaStreamAudioTrack> {
	if (audio.isEmpty() || sources.isEmpty()) return emptyMap()
	if (serverSelectedIndex != null && audio.size == 1) {
		// The server may have changed both codec and channel count.
		val selected = sources.firstOrNull { it.index == serverSelectedIndex } ?: return emptyMap()
		return mapOf(audio.single().id to selected)
	}

	return mapByOrdinal(sources, audio, languageMatcher) { source, track ->
		source.channels == track.sourceChannels && source.channels > 0
	}
}

/** MPV subtitle ID to Jellyfin source. External tracks have their own URL-based mapping. */
internal fun mapMpvEmbeddedSubtitles(
	subtitles: List<MediaStreamSubtitleTrack>,
	tracks: List<LibMPVTrack>,
	languageMatcher: ((String?, String?) -> Boolean)?,
): Map<Int, MediaStreamSubtitleTrack> {
	val embedded = tracks.filter { it.type == TrackType.SUBTITLE && !it.isExternal }
	if (embedded.isEmpty()) return emptyMap()
	val sources = subtitles.filterNot { it.isExternal }
	if (sources.isEmpty()) return emptyMap()

	return mapByOrdinal(sources, embedded, languageMatcher) { source, track ->
		!track.title.isNullOrBlank() && track.title.equals(source.title, ignoreCase = true)
	}
}

// Reserve compatible ordinals first. A partial list cannot establish track order.
private fun <T : MediaStreamTrack> mapByOrdinal(
	sources: List<T>,
	tracks: List<LibMPVTrack>,
	languageMatcher: ((String?, String?) -> Boolean)?,
	detailMatches: (T, LibMPVTrack) -> Boolean,
): Map<Int, T> = buildMap {
	val aligned = sources.size == tracks.size
	val used = BooleanArray(sources.size)
	if (aligned) {
		for ((i, track) in tracks.withIndex()) {
			val source = sources[i]
			if (!track.compatibleWith(source, languageMatcher)) continue
			val hasDetail = when (track.type) {
				TrackType.AUDIO -> (track.sourceChannels ?: 0) > 0
				TrackType.SUBTITLE -> !track.title.isNullOrBlank()
			}
			if (hasDetail && !detailMatches(source, track)) continue
			put(track.id, source)
			used[i] = true
		}
	}
	for ((i, track) in tracks.withIndex()) {
		if (track.id in this) continue
		val compatible = sources.indices.filter { !used[it] && track.compatibleWith(sources[it], languageMatcher) }
		val match = compatible.singleOrNull()
			?: compatible.singleOrNull { detailMatches(sources[it], track) }
			?: i.takeIf { aligned && it in compatible }
			?: continue
		put(track.id, sources[match])
		used[match] = true
	}
}

private fun LibMPVTrack.compatibleWith(
	source: MediaStreamTrack,
	languageMatcher: ((String?, String?) -> Boolean)?,
): Boolean {
	val actual = language.knownTag()
	val expected = source.language().knownTag()
	if (actual != null && expected != null && actual != expected && languageMatcher?.invoke(actual, expected) != true) return false
	val actualCodec = codec.normalizedCodec()
	val expectedCodec = source.codec.normalizedCodec()
	return actualCodec == null || expectedCodec == null || actualCodec == expectedCodec
}

private fun String?.knownTag() = this?.trim()?.lowercase()?.takeUnless { it.isEmpty() || it == "und" || it == "unknown" }

private fun String?.normalizedCodec() = when (val codec = knownTag()) {
	"subrip" -> "srt"
	"ssa" -> "ass"
	"hdmv_pgs_subtitle", "pgssub" -> "pgs"
	"dvd_subtitle", "dvdsub" -> "vobsub"
	"vtt" -> "webvtt"
	"tx3g" -> "mov_text"
	else -> codec
}
