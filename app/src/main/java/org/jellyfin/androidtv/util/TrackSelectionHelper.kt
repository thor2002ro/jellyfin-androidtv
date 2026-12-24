package org.jellyfin.androidtv.util

import android.content.Context
import androidx.appcompat.app.AlertDialog
import org.jellyfin.androidtv.R
import org.jellyfin.androidtv.util.apiclient.StreamHelper
import org.jellyfin.sdk.model.api.MediaSourceInfo
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import java.util.Locale

object TrackSelectionHelper {

	fun showAudioTrackSelection(
		context: Context,
		mediaSource: MediaSourceInfo?,
		currentIndex: Int?,
		onTrackSelected: (Int?) -> Unit
	) {
		val audioStreams = StreamHelper.getAudioStreams(mediaSource)
		if (audioStreams.isEmpty()) return

		showAudioPicker(context, audioStreams, currentIndex) { onTrackSelected(it) }
	}

	internal fun showAudioPicker(
		context: Context,
		streams: List<MediaStream>,
		currentIndex: Int?,
		select: (Int) -> Unit,
	): AlertDialog {
		val labels = trackRows(context, streams)
		return TvPicker.showRows(context, R.string.lbl_audio, labels, streams.indexOfFirst { it.index == currentIndex }) { i, _ ->
			select(streams[i].index)
			false
		}
	}

	fun showSubtitleTrackSelection(
		context: Context,
		mediaSource: MediaSourceInfo?,
		currentIndex: Int?,
		onDownload: ((AlertDialog) -> Unit)? = null,
		secondaryAction: Int? = R.string.subtitle_translation_regenerate,
		onTrackSelected: (Int?, AlertDialog) -> Boolean
	): AlertDialog {
		val subtitleStreams = StreamHelper.getSubtitleStreams(mediaSource)
		val rows = listOf(context.getString(R.string.lbl_audio_track_off) to "") + trackRows(context, subtitleStreams)
		val currentSelection = subtitleStreams.indexOfFirst { it.index == currentIndex } + 1
		return TvPicker.showRows(context, R.string.lbl_subtitles, rows, currentSelection, onDownload, secondaryAction) { which, dialog ->
			onTrackSelected(if (which == 0) -1 else subtitleStreams[which - 1].index, dialog)
		}
	}

	fun getCurrentAudioTrackName(mediaSource: MediaSourceInfo?, currentIndex: Int?): String? {
		if (currentIndex == null) return null
		val audioStreams = StreamHelper.getAudioStreams(mediaSource)
		val currentStream = audioStreams.find { it.index == currentIndex }
		return currentStream?.let { buildTrackName(it) }
	}

	fun getCurrentSubtitleTrackName(mediaSource: MediaSourceInfo?, currentIndex: Int?): String? {
		if (currentIndex == null || currentIndex == -1) return "Off"
		val subtitleStreams = StreamHelper.getSubtitleStreams(mediaSource)
		val currentStream = subtitleStreams.find { it.index == currentIndex }
		return currentStream?.let { buildTrackName(it) } ?: "Off"
	}

	private fun trackRows(context: Context, streams: List<MediaStream>): List<Pair<String, String>> {
		val labels = streams.map { trackLabel(context, it) }
		val counts = labels.groupingBy { it }.eachCount()
		return labels.mapIndexed { i, label ->
			if (counts[label] == 1) label else {
				val number = context.getString(R.string.subtitle_track_number, streams[i].index)
				"${label.first} · $number" to label.second
			}
		}
	}

	private fun trackLabel(context: Context, stream: MediaStream): Pair<String, String> {
		val codec = stream.codec?.uppercase(Locale.ROOT)
		val language = stream.language.toIso2LanguageCodeOrNull()?.let { Locale.forLanguageTag(it) }
		val customName = stream.title.withoutUndeterminedLanguagePrefix()
		val display = stream.displayTitle.withoutUndeterminedLanguagePrefix()
		val parts = display.orEmpty().split(" - ").map { it.trim() }
		val customParts = customName.orEmpty().split(" - ").map { it.trim() }
		val flags = buildList {
			if (!codec.isNullOrBlank()) add(if (codec == "SUBRIP") "SRT" else codec)
			if (stream.type == MediaStreamType.AUDIO) {
				stream.channelLayout?.takeIf { it.isNotBlank() }?.let { add(it) }
					?: stream.channels?.takeIf { it > 0 }?.let { add("${it}ch") }
			}
			if (stream.isDefault) add(context.getString(R.string.subtitle_track_default))
			if (stream.isForced) add(context.getString(R.string.subtitle_download_forced))
			if (stream.type == MediaStreamType.SUBTITLE && (stream.isHearingImpaired ||
					(parts + customParts).any { it.equals("SDH", true) })) {
				add(context.getString(R.string.indicator_subtitles_hearing_impaired))
			}
			if (stream.isExternal) add(context.getString(R.string.subtitle_track_external))
		}
		val metadata = flags + listOfNotNull(codec, "Default".takeIf { stream.isDefault },
			"Forced".takeIf { stream.isForced }, "External".takeIf { stream.isExternal })
		val languageNames = listOfNotNull(language?.displayLanguage, language?.getDisplayLanguage(Locale.ENGLISH),
			language?.language, stream.language?.takeIf { language != null })
		fun isLabel(part: String) = part.isNotBlank() &&
			languageNames.none { it.equals(part, true) } &&
			metadata.none { it.equals(part.trim('(', ')'), true) }

		// Jellyfin's generated display title can omit the embedded track name.
		val custom = customParts.filter(::isLabel).joinToString(" - ")
		val name = buildList<String> {
			language?.displayLanguage?.let { add(it) }
			if (custom.isBlank() || language == null) {
				addAll(parts.filter(::isLabel).filterNot { it in customParts && custom.isNotBlank() })
			}
			if (custom.isNotBlank()) add(custom)
		}.distinctBy { it.lowercase(Locale.ROOT) }.joinToString(" · ").ifBlank {
			context.getString(R.string.subtitle_track_number, stream.index)
		}
		return name to flags.joinToString("  ·  ")
	}

	private fun buildTrackName(stream: MediaStream): String {
		val parts = mutableListOf<String>()
		val displayTitle = stream.displayTitle.withoutUndeterminedLanguagePrefix()

		// Add language if available
		stream.language.toIso2LanguageDisplayOrSelf()?.let { parts.add(it) }

		// Add codec if available
		stream.codec?.let { parts.add(it.uppercase()) }

		// Add channel layout for audio
		if (stream.type == MediaStreamType.AUDIO) {
			stream.channelLayout?.let { parts.add(it) }
		}

		// Add profile for audio
		if (stream.type == MediaStreamType.AUDIO) {
			stream.profile?.let { parts.add(it) }
		}

		// Add display title if available
		displayTitle?.let { parts.add(it) }

		// Add title if no display title
		if (displayTitle == null) {
			stream.title.withoutUndeterminedLanguagePrefix()?.let { parts.add(it) }
		}

		// Add default/forced indicators
		if (stream.isDefault) parts.add("(Default)")
		if (stream.isForced) parts.add("(Forced)")

		return if (parts.isNotEmpty()) {
			parts.joinToString(" - ")
		} else {
			"Track ${stream.index}"
		}
	}
}
