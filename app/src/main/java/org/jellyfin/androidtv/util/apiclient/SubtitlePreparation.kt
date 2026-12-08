package org.jellyfin.androidtv.util.apiclient

import kotlinx.serialization.Serializable
import org.jellyfin.sdk.api.client.ApiClient
import org.jellyfin.sdk.api.client.HttpMethod
import org.jellyfin.sdk.model.api.MediaStream
import org.jellyfin.sdk.model.api.MediaStreamType
import java.util.UUID

private val virtualSubtitlePath = Regex(
	"""/Videos/[^/]+/[^/]+/Subtitles/1000000/0/Stream\.(ass|vtt)$""",
	RegexOption.IGNORE_CASE,
)
private val virtualLanguageQuery = Regex("""[?&]translationLanguage=([a-z]{2}(?:-Han[st])?)(?:&|$)""", RegexOption.IGNORE_CASE)
private val virtualTitle = Regex("""^(.+?) \(Auto-translated\)(?:\s|$)""", RegexOption.IGNORE_CASE)
private val translatedTitle = Regex("""Auto-translated(?:\.zh-Han[st])?""", RegexOption.IGNORE_CASE)
private val translatedSubtitleFileName = Regex(
	"""\.Auto-translated\.(?:(zh-Han[st])\.)?[a-z]{2}\.(?:srt|ass)$""",
	RegexOption.IGNORE_CASE,
)

internal fun MediaStream.autoTranslatedSubtitleFormat(): String? =
	deliveryUrl?.substringBefore('?')?.takeIf { type == MediaStreamType.SUBTITLE }
		?.let(virtualSubtitlePath::find)?.groupValues?.get(1)?.lowercase()

internal fun MediaStream.isAutoTranslatedSubtitle(): Boolean = type == MediaStreamType.SUBTITLE &&
	(autoTranslatedSubtitleFormat() != null || isExternal && (
		path?.let(translatedSubtitleFileName::containsMatchIn) == true || title?.let(translatedTitle::matches) == true
	))

internal fun MediaStream.hasStyledSubtitleFormat(): Boolean =
	codec.equals("ass", ignoreCase = true) || codec.equals("ssa", ignoreCase = true) ||
		path?.endsWith(".ass", ignoreCase = true) == true

internal fun MediaStream.autoTranslatedTargetLanguage(): String? =
	deliveryUrl?.let(virtualLanguageQuery::find)?.groups?.get(1)?.value
		?: autoTranslatedTitleScript(title)
		?: (title ?: displayTitle)?.let(virtualTitle::find)?.groups?.get(1)?.value

internal fun MediaStream.autoTranslatedSubtitleScript(): String? =
	if (autoTranslatedSubtitleFormat() != null) {
		autoTranslatedTargetLanguage()?.takeIf { it.startsWith("zh-Han", ignoreCase = true) } ?: autoTranslatedTitleScript(title)
	} else {
		path?.let(translatedSubtitleFileName::find)?.groups?.get(1)?.value ?: autoTranslatedTitleScript(title)
	}

internal fun autoTranslatedTitleScript(title: String?): String? = when {
	title?.contains("zh-Hans", ignoreCase = true) == true || title?.contains("(Simplified", ignoreCase = true) == true -> "zh-Hans"
	title?.contains("zh-Hant", ignoreCase = true) == true || title?.contains("(Traditional", ignoreCase = true) == true -> "zh-Hant"
	else -> null
}

@Serializable
internal data class SubtitlePreparation(val state: String, val percent: Int, val subtitleIndex: Int? = null)

internal suspend fun ApiClient.getSubtitlePreparation(
	itemId: UUID,
	sourceId: String,
	format: String,
	translationLanguage: String?,
	start: Boolean,
	regenerate: Boolean = false,
): SubtitlePreparation = request(
	method = if (start) HttpMethod.POST else HttpMethod.GET,
	pathTemplate = "/OllamaSubtitles/Prepare/{itemId}/{sourceId}",
	pathParameters = mapOf("itemId" to itemId, "sourceId" to sourceId),
	queryParameters = buildMap {
		put("format", format)
		if (start && regenerate) put("regenerate", "true")
		translationLanguage?.let { put("translationLanguage", it) }
	},
).createContent()
