package org.jellyfin.androidtv.util.profile.codec

import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Size
import org.jellyfin.androidtv.util.AndroidVersion
import timber.log.Timber
import java.util.Locale

internal fun isSoftwareVideoCodecName(name: String): Boolean {
	val normalized = name.lowercase(Locale.US)
	if (normalized.startsWith("arc.")) return false

	return normalized.startsWith("omx.google.") ||
		normalized.startsWith("omx.ffmpeg.") ||
		(normalized.startsWith("omx.sec.") && normalized.contains(".sw.")) ||
		normalized == "omx.qcom.video.decoder.hevcswvdec" ||
		normalized.startsWith("c2.android.") ||
		normalized.startsWith("c2.google.") ||
		(!normalized.startsWith("omx.") && !normalized.startsWith("c2."))
}

/**
 * Queries device codec capabilities from Android's [MediaCodecList].
 */
class MediaCodecQuery(
	private val mediaCodecList: MediaCodecList,
	private val softwareCodecsEnabled: Boolean,
) {
	private val MediaCodecInfo.isSoftwareCodec: Boolean
		get() = if (AndroidVersion.isAtLeastQ) isSoftwareOnly else isSoftwareVideoCodecName(name)

	private fun decoderInfos(includeSoftwareAudio: Boolean = false): Sequence<MediaCodecInfo> =
		mediaCodecList.codecInfos.asSequence()
			.filter { !it.isEncoder }
			.filter { includeSoftwareAudio || softwareCodecsEnabled || !it.isSoftwareCodec }

	fun hasCodecForMime(mime: String): Boolean {
		// The software-codec preference controls video; Media3 always permits platform audio decoders.
		val info = decoderInfos(includeSoftwareAudio = mime.startsWith("audio/", ignoreCase = true)).firstOrNull { info ->
			info.supportedTypes.any { it.equals(mime, ignoreCase = true) }
		} ?: return false

		Timber.d("Found codec %s for mime %s", info.name, mime)
		return true
	}

	fun hasDecoder(mime: String, profile: Int, level: Int): Boolean =
		decoderInfos().any { info -> supportsProfileLevel(info, mime, profile, level) }

	fun hasDecoderForFormat(mime: String, format: MediaFormat): Boolean = decoderInfos().any { info ->
		getCapabilitiesOrNull(info, mime)?.isFormatSupported(format) == true
	}

	fun getDecoderLevel(mime: String, profile: Int): Int {
		var maxLevel = 0

		for (info in decoderInfos()) {
			val capabilities = getCapabilitiesOrNull(info, mime) ?: continue
			for (profileLevel in capabilities.profileLevels) {
				if (profileLevel.profile == profile) {
					maxLevel = maxOf(maxLevel, profileLevel.level)
				}
			}
		}

		return maxLevel
	}

	fun getMaxResolution(mime: String): Size {
		val hardwareResolutions = mutableListOf<Size>()
		val softwareResolutions = mutableListOf<Size>()

		for (info in decoderInfos()) {
			val capabilities = getCapabilitiesOrNull(info, mime)?.videoCapabilities ?: continue
			val width = capabilities.supportedWidths?.upper ?: continue
			val height = capabilities.supportedHeights?.upper ?: continue
			if (width <= 0 || height <= 0) continue

			val resolutions = if (info.isSoftwareCodec) softwareResolutions else hardwareResolutions
			resolutions.add(Size(width, height))
		}

		val resolutions = hardwareResolutions.ifEmpty { softwareResolutions }
		val maxWidth = resolutions.maxOfOrNull { it.width } ?: 0
		val maxHeight = resolutions.maxOfOrNull { it.height } ?: 0

		Timber.d("Computed max resolution for %s: %dx%d", mime, maxWidth, maxHeight)
		return Size(maxWidth, maxHeight)
	}

	fun supportsMultiInstance(mime: String): Boolean =
		decoderInfos().any { info -> hasMultipleInstances(info, mime) }

	private fun supportsProfileLevel(info: MediaCodecInfo, mime: String, profile: Int, level: Int): Boolean {
		val capabilities = getCapabilitiesOrNull(info, mime) ?: return false

		return capabilities.profileLevels.any { profileLevel ->
			profileLevel.profile == profile && meetsLevelRequirement(mime, profileLevel.level, level)
		}
	}

	private fun meetsLevelRequirement(mime: String, decoderLevel: Int, requiredLevel: Int): Boolean {
		// H.263 levels are not completely ordered:
		// Level45 support only implies Level10 support
		if (mime.equals(MediaFormat.MIMETYPE_VIDEO_H263, ignoreCase = true)) {
			if (decoderLevel != requiredLevel &&
				decoderLevel == CodecProfileLevel.H263Level45 &&
				requiredLevel > CodecProfileLevel.H263Level10
			) {
				return false
			}
		}

		return decoderLevel >= requiredLevel
	}

	private fun hasMultipleInstances(info: MediaCodecInfo, mime: String): Boolean {
		if (!info.supportedTypes.contains(mime)) return false
		val capabilities = getCapabilitiesOrNull(info, mime) ?: return false
		return capabilities.maxSupportedInstances > 1
	}

	private fun getCapabilitiesOrNull(
		info: MediaCodecInfo,
		mime: String,
	): MediaCodecInfo.CodecCapabilities? = try {
		info.getCapabilitiesForType(mime)
	} catch (_: IllegalArgumentException) {
		null
	}
}
