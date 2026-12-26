package org.jellyfin.playback.mpv

// A transcode can copy the original audio or introduce another passthrough codec.
// Remember rejected formats for the item, but limit retries per resolved stream.
internal class LibMPVPassthroughRetry {
	private val rejected = mutableSetOf<String>()
	private var opening: String? = null
	private var retried = false

	fun begin(sameEntry: Boolean, sameStream: Boolean) {
		opening = null
		if (!sameEntry) rejected.clear()
		if (!sameStream) retried = false
	}

	fun requested(format: String) {
		opening = when (format) {
			"spdif-dtshd" -> "dts-hd"
			"spdif-ac3", "spdif-eac3", "spdif-dts", "spdif-truehd" -> format.removePrefix("spdif-")
			else -> null
		}
	}

	fun reject(allowRetry: Boolean): String? {
		val codec = opening ?: return null
		opening = null
		if (!allowRetry || retried || codec in rejected) return null
		retried = true
		if (codec == "dts" || codec == "dts-hd") {
			rejected.add("dts")
			rejected.add("dts-hd")
		} else {
			rejected.add(codec)
		}
		return codec
	}

	fun options(original: LibMPVPlaybackOptions): LibMPVPlaybackOptions {
		if (rejected.isEmpty()) return original
		val codecs = original.audioSpdif.split(',').filterNot { it in rejected }
		val convert = original.convertAudioToAc3 || original.convertAudioToEac3
		return original.copy(
			audioSpdif = codecs.joinToString(","),
			convertAudioToEac3 = convert && "eac3" in codecs,
			convertAudioToAc3 = convert && "eac3" !in codecs && "ac3" in codecs,
		)
	}
}

internal fun isAudioTrackInitFailure(message: String): Boolean =
	"AudioTrack Init failed" in message || "AudioTrack.getState failed" in message
