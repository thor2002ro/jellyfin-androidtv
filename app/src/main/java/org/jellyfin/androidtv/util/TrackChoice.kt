package org.jellyfin.androidtv.util

import kotlinx.serialization.Serializable
import org.jellyfin.androidtv.util.apiclient.autoTranslatedSubtitleScript
import org.jellyfin.androidtv.util.apiclient.autoTranslatedSubtitleFormat
import org.jellyfin.androidtv.util.apiclient.autoTranslatedTitleScript
import org.jellyfin.androidtv.util.apiclient.hasStyledSubtitleFormat
import org.jellyfin.androidtv.util.apiclient.isAutoTranslatedSubtitle
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType

private fun MediaStream.externalSubtitleFilename(): String? =
	path?.takeIf { type == MediaStreamType.SUBTITLE && isExternal && !it.contains("://") }
		?.substringAfterLast('/')?.substringAfterLast('\\')?.takeIf(String::isNotBlank)

/** Track identity survives different stream ordering and missing tracks in other episodes. */
@Serializable
data class TrackChoice(
	val index: Int,
	val language: String? = null,
	val codec: String? = null,
	val title: String? = null,
	val forced: Boolean = false,
	val hearingImpaired: Boolean = false,
	val original: Boolean? = null,
	val channels: Int? = null,
	val autoTranslated: Boolean = false,
	val subtitleScript: String? = null,
	val preparedSourceId: String? = null,
	val externalFilename: String? = null,
) {
	internal val isAutoTranslatedChoice: Boolean
		get() = autoTranslated || title?.endsWith(" (Auto-translated)", ignoreCase = true) == true

	fun match(streams: List<MediaStream>, sameItem: Boolean, preferredIndex: Int? = null): MediaStream? {
		if (sameItem && externalFilename != null) {
			streams.singleOrNull { it.externalSubtitleFilename() == externalFilename }?.let { return it }
		}
		val candidates = streams.filter { stream ->
			matchesLanguage(stream) && stream.isForced == forced
		}
		if (isAutoTranslatedChoice && streams.any { it.type == MediaStreamType.SUBTITLE }) {
			val script = subtitleScript ?: autoTranslatedTitleScript(title)
			val styled = codec.equals("ass", ignoreCase = true) || codec.equals("ssa", ignoreCase = true)
			val translations = candidates.filter {
				it.isAutoTranslatedSubtitle() && it.hasStyledSubtitleFormat() == styled &&
					script.equals(it.autoTranslatedSubtitleScript(), ignoreCase = true)
			}
			val savedTranslations = translations.filter { it.autoTranslatedSubtitleFormat() == null }
			val preferred = savedTranslations.ifEmpty { translations }
			return preferred.firstOrNull { sameItem && it.index == index } ?: preferred.firstOrNull()
		}

		// Preserve an episode's index only when it still identifies the selected track.
		if (sameItem) candidates.firstOrNull { stream ->
			stream.index == index && matchesIdentity(stream)
		}?.let { return it }

		// Flags define the kind of track; title, codec and channel count refine that choice.
		return candidates.maxWithOrNull(
			compareBy<MediaStream> { it.isHearingImpaired == hearingImpaired }
				.thenBy { original != null && original == it.isOriginal }
				.thenBy { title != null && (title == it.title || title == it.displayTitle) }
				.thenBy { codec != null && codec.equals(it.codec, ignoreCase = true) }
				.thenBy { channels != null && channels == it.channels }
				.thenBy { preferredIndex != null && it.index == preferredIndex }
				.thenBy { it.isDefault }
		)
	}

	private fun matchesIdentity(stream: MediaStream): Boolean =
		stream.isHearingImpaired == hearingImpaired &&
			(original == null || original == stream.isOriginal) &&
			(codec == null || codec.equals(stream.codec, ignoreCase = true)) &&
			(title == null || title == stream.title || title == stream.displayTitle) &&
			(channels == null || channels == stream.channels)

	internal fun matchesLanguage(stream: MediaStream): Boolean = when {
		language == null -> stream.language.toIso2LanguageCodeOrNull() == null
		else -> languageCodesMatch(stream.language, language) || language.equals(stream.language?.trim(), ignoreCase = true)
	}

	companion object {
		fun from(stream: MediaStream) = TrackChoice(
			index = stream.index,
			language = stream.language.toIso2LanguageCodeOrNull() ?: stream.language?.trim()?.takeIf(String::isNotBlank),
			codec = stream.codec,
			title = stream.title?.takeIf(String::isNotBlank) ?: stream.displayTitle?.takeIf(String::isNotBlank),
			forced = stream.isForced,
			hearingImpaired = stream.isHearingImpaired,
			original = stream.isOriginal,
			channels = stream.channels,
			externalFilename = stream.externalSubtitleFilename(),
			autoTranslated = stream.isAutoTranslatedSubtitle(),
			subtitleScript = stream.takeIf { it.isAutoTranslatedSubtitle() }?.autoTranslatedSubtitleScript(),
		)
	}
}
