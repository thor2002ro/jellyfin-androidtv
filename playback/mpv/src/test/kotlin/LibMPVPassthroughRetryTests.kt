package org.jellyfin.playback.mpv

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe

class LibMPVPassthroughRetryTests : StringSpec({
	val options = LibMPVPlaybackOptions(audioSpdif = "ac3,eac3,dts,dts-hd,truehd", convertAudioToEac3 = true)

	"transcoding can retry E-AC-3 after Direct Play rejected DTS-HD without enabling DTS again" {
		val retry = LibMPVPassthroughRetry()
		retry.requested("spdif-dtshd")
		retry.reject(true) shouldBe "dts-hd"
		retry.begin(sameEntry = true, sameStream = true)
		retry.options(options) shouldBe options.copy(audioSpdif = "ac3,eac3,truehd")
		retry.requested("spdif-eac3")
		retry.reject(true) shouldBe null

		retry.begin(sameEntry = true, sameStream = false)
		retry.requested("spdif-eac3")
		retry.reject(true) shouldBe "eac3"
		retry.options(options) shouldBe options.copy(
			audioSpdif = "ac3,truehd", convertAudioToEac3 = false, convertAudioToAc3 = true,
		)
		retry.begin(sameEntry = false, sameStream = false)
		retry.options(options) shouldBe options
	}

	"copied audio and delayed failures cannot consume the replacement retry" {
		val retry = LibMPVPassthroughRetry()
		retry.requested("spdif-ac3")
		retry.reject(true) shouldBe "ac3"
		retry.requested("spdif-truehd")
		retry.begin(sameEntry = true, sameStream = false)
		retry.reject(true) shouldBe null
		retry.requested("spdif-ac3")
		retry.reject(true) shouldBe null
		retry.requested("spdif-truehd")
		retry.reject(true) shouldBe "truehd"
		retry.reject(true) shouldBe null
	}

	"PCM and non-startup failures do not retry or enable disabled conversion" {
		val retry = LibMPVPassthroughRetry()
		retry.requested("spdif-dts")
		retry.requested("float")
		retry.reject(true) shouldBe null
		retry.requested("spdif-eac3")
		retry.reject(false) shouldBe null
		retry.reject(true) shouldBe null
		retry.requested("spdif-eac3")
		retry.reject(true) shouldBe "eac3"
		retry.options(options.copy(convertAudioToEac3 = false)).convertAudioToAc3 shouldBe false
	}

	"both AudioTrack initialization failures qualify but playback write errors do not" {
		isAudioTrackInitFailure("AudioTrack Init failed") shouldBe true
		isAudioTrackInitFailure("AudioTrack.getState failed") shouldBe true
		isAudioTrackInitFailure("AudioTrack.write failed") shouldBe false
	}
})
