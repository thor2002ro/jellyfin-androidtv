package org.jellyfin.androidtv.util.profile

import android.content.Context
import android.util.Size
import androidx.media3.common.MimeTypes
import androidx.media3.decoder.ffmpeg.FfmpegLibrary
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkConstructor
import io.mockk.mockkStatic
import io.mockk.unmockkConstructor
import io.mockk.unmockkStatic
import io.mockk.verify
import org.jellyfin.androidtv.constant.Codec
import org.jellyfin.androidtv.preference.UserPreferences
import org.jellyfin.androidtv.preference.constant.AudioBehavior
import org.jellyfin.androidtv.preference.constant.BitstreamAudioFormat
import org.jellyfin.androidtv.preference.constant.BitstreamAudioMode
import org.jellyfin.androidtv.preference.constant.HdrFormat
import org.jellyfin.androidtv.preference.constant.HdrOverrideMode
import org.jellyfin.androidtv.preference.constant.PlaybackBackend
import org.jellyfin.androidtv.preference.constant.PlaybackResolution
import org.jellyfin.androidtv.preference.playbackBackend
import org.jellyfin.androidtv.preference.mpvAudioPreset
import org.jellyfin.androidtv.preference.mpvAudioOutput
import org.jellyfin.androidtv.preference.mpvConvertAudioToAc3
import org.jellyfin.androidtv.preference.constant.LibMPVAudioPresetOption
import org.jellyfin.androidtv.preference.constant.LibMPVAudioOutput
import org.jellyfin.sdk.model.ServerVersion
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.CodecType
import org.jellyfin.sdk.model.api.DlnaProfileType
import org.jellyfin.sdk.model.api.MediaStreamProtocol
import org.jellyfin.sdk.model.api.ProfileConditionType
import org.jellyfin.sdk.model.api.ProfileCondition
import org.jellyfin.sdk.model.api.ProfileConditionValue
import org.jellyfin.sdk.model.api.VideoRangeType

class DeviceProfileCompatibilityTests : FunSpec({
	beforeTest {
		mockkStatic(FfmpegLibrary::class)
		every { FfmpegLibrary.supportsFormat(any()) } returns false
	}
	afterTest {
		unmockkConstructor(Size::class)
		unmockkStatic(FfmpegLibrary::class)
	}

	test("server profile honors forced codec families without detected support or local decoders") {
		val codecsByFormat = mapOf(
			BitstreamAudioFormat.AC3 to setOf(Codec.Audio.AC3),
			BitstreamAudioFormat.EAC3 to setOf(Codec.Audio.EAC3),
			BitstreamAudioFormat.DTS to setOf(Codec.Audio.DCA, Codec.Audio.DTS),
			BitstreamAudioFormat.TRUEHD to setOf(Codec.Audio.MLP, Codec.Audio.TRUEHD),
		)
		for ((format, codecs) in codecsByFormat) for (mode in BitstreamAudioMode.entries) {
			val preferences = mockk<UserPreferences>()
			every { preferences[UserPreferences.audioNightMode] } returns false
			for (entry in BitstreamAudioFormat.entries) {
				every { preferences[entry.preference] } returns if (entry == format) mode else BitstreamAudioMode.AUTO
			}
			val resolved = preferences.profilePassthroughAudioCodecs(emptySet())
			resolved shouldBe if (mode == BitstreamAudioMode.ENABLE) codecs else emptySet()
			val announced = deviceProfile(passthroughAudioCodecs = resolved).announcedAudioCodecs()
			for (codec in codecs) (codec in announced) shouldBe (mode == BitstreamAudioMode.ENABLE)
			val downmixed = deviceProfile(downMixAudio = true, passthroughAudioCodecs = resolved).announcedAudioCodecs()
			for (codec in codecs) (codec in downmixed) shouldBe false
		}
	}

	test("forced EAC3 respects disabled AC3 and detected codec aliases survive auto mode") {
		val preferences = mockk<UserPreferences>()
		every { preferences[UserPreferences.audioNightMode] } returns false
		for (entry in BitstreamAudioFormat.entries) {
			every { preferences[entry.preference] } returns BitstreamAudioMode.AUTO
		}
		preferences.profilePassthroughAudioCodecs(setOf(MimeTypes.AUDIO_E_AC3_JOC, MimeTypes.AUDIO_DTS_HD)) shouldBe
			setOf(Codec.Audio.EAC3, Codec.Audio.DCA, Codec.Audio.DTS)
		every { preferences[UserPreferences.bitstreamAc3] } returns BitstreamAudioMode.DISABLE
		every { preferences[UserPreferences.bitstreamEac3] } returns BitstreamAudioMode.ENABLE
		preferences.profilePassthroughAudioCodecs(emptySet()) shouldBe emptySet()
	}

	test("MPV profile uses carrier-probed passthrough support") {
		mockkStatic(::getSupportedPassthroughAudioMimes)
		mockkStatic(::getSupportedMPVPassthroughAudioMimes)
		try {
			val context = mockk<Context>()
			val preferences = mockk<UserPreferences>()
			every { preferences[UserPreferences.audioNightMode] } returns false
			mockkConstructor(Size::class)
			every { anyConstructed<Size>().width } returns 0
			every { anyConstructed<Size>().height } returns 0
			val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true) {
				every { getMaxResolution(any()) } returns Size(0, 0)
			}
			every { getSupportedPassthroughAudioMimes(context, any()) } returns
				setOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3)
			every { getSupportedMPVPassthroughAudioMimes(context, any()) } returns setOf(MimeTypes.AUDIO_AC3)
			every { preferences[UserPreferences.playbackBackend] } returns PlaybackBackend.MPV
			every { preferences[UserPreferences.softwareCodecsEnabled] } returns false
			every { preferences[UserPreferences.audioBehaviour] } returns AudioBehavior.TRANSCODE_TO_PASSTHROUGH
			every { preferences[UserPreferences.mpvAudioPreset] } returns LibMPVAudioPresetOption.OFF
			every { preferences[UserPreferences.mpvAudioOutput] } returns LibMPVAudioOutput.AUDIOTRACK
			every { preferences[UserPreferences.mpvConvertAudioToAc3] } returns false
			every { preferences[UserPreferences.maxBitrate] } returns "100"
			every { preferences[UserPreferences.maxResolution] } returns PlaybackResolution.NATIVE
			every { preferences[UserPreferences.preferFmp4HlsContainer] } returns true
			every { preferences[UserPreferences.assDirectPlay] } returns true
			every { preferences[UserPreferences.pgsDirectPlay] } returns true
			every { preferences[UserPreferences.userAVCLevel] } returns UserPreferences.userAVCLevel.defaultValue
			every { preferences[UserPreferences.userHEVCLevel] } returns UserPreferences.userHEVCLevel.defaultValue
			for (format in BitstreamAudioFormat.entries) {
				every { preferences[format.preference] } returns BitstreamAudioMode.AUTO
			}
			for (format in HdrFormat.entries) {
				every { preferences[format.preference] } returns HdrOverrideMode.AUTO
			}

			val profile = createDeviceProfile(
				context = context,
				userPreferences = preferences,
				serverVersion = ServerVersion(12, 0, 0),
				mediaTest = mediaTest,
			)

			profile.codecProfiles.any { codecProfile ->
				codecProfile.type == CodecType.VIDEO_AUDIO &&
					Codec.Audio.EAC3 in codecProfile.codec.declarations() &&
					codecProfile.conditions.any { condition ->
						condition.property == ProfileConditionValue.AUDIO_CHANNELS && condition.value == "2"
					}
			} shouldBe true
			every { preferences[UserPreferences.mpvConvertAudioToAc3] } returns true
			val localProfile = createDeviceProfile(context, preferences, ServerVersion(12, 0, 0), mediaTest = mediaTest)
			(Codec.Audio.EAC3 in localProfile.announcedAudioCodecs()) shouldBe true
			localProfile.codecProfiles.any { codecProfile ->
				codecProfile.type == CodecType.VIDEO_AUDIO &&
					Codec.Audio.EAC3 in codecProfile.codec.declarations() &&
					codecProfile.conditions.any { condition ->
						condition.property == ProfileConditionValue.AUDIO_CHANNELS && condition.value == "2"
					}
			} shouldBe false
			localProfile.codecProfiles.filter { it.type == CodecType.VIDEO } shouldBe
				profile.codecProfiles.filter { it.type == CodecType.VIDEO }
			every { getSupportedMPVPassthroughAudioMimes(context, any()) } returns setOf(MimeTypes.AUDIO_E_AC3)
			val gatedProfile = createDeviceProfile(context, preferences, ServerVersion(12, 0, 0), mediaTest = mediaTest)
			every { preferences[UserPreferences.mpvConvertAudioToAc3] } returns false
			val serverProfile = createDeviceProfile(context, preferences, ServerVersion(12, 0, 0), mediaTest = mediaTest)
			gatedProfile.codecProfiles shouldBe serverProfile.codecProfiles
			gatedProfile.transcodingProfiles shouldBe serverProfile.transcodingProfiles
			every { getSupportedMPVPassthroughAudioMimes(context, any()) } returns setOf(MimeTypes.AUDIO_AC3)
			for (disabledBy in listOf("preset", "downmix", "codec switches")) {
				every { preferences[UserPreferences.mpvAudioPreset] } returns
					if (disabledBy == "preset") LibMPVAudioPresetOption.CINEMA_SPATIAL else LibMPVAudioPresetOption.OFF
				every { preferences[UserPreferences.audioBehaviour] } returns
					if (disabledBy == "downmix") AudioBehavior.DOWNMIX_TO_STEREO else AudioBehavior.TRANSCODE_TO_PASSTHROUGH
				for (format in BitstreamAudioFormat.entries) {
					every { preferences[format.preference] } returns
						if (disabledBy == "codec switches") BitstreamAudioMode.DISABLE else BitstreamAudioMode.ENABLE
				}
				val disabledProfile = createDeviceProfile(context, preferences, ServerVersion(12, 0, 0), mediaTest = mediaTest)
				disabledProfile.transcodingProfiles.count { it.type == DlnaProfileType.VIDEO } shouldBe 2
				disabledProfile.codecProfiles.any {
					it.type == CodecType.VIDEO_AUDIO && !it.codec.isNullOrBlank() &&
						it.conditions.any { condition -> condition.property == ProfileConditionValue.AUDIO_CHANNELS }
				} shouldBe false
			}
			verify(exactly = 4) { getSupportedMPVPassthroughAudioMimes(context, any()) }
			verify(exactly = 0) { getSupportedPassthroughAudioMimes(context, any()) }
		} finally {
			unmockkStatic(::getSupportedMPVPassthroughAudioMimes)
			unmockkStatic(::getSupportedPassthroughAudioMimes)
		}
	}

	test("preferred FFmpeg video permits missing platform codecs with bounded SDR claims") {
		every { FfmpegLibrary.supportsFormat(any()) } answers { firstArg<String>().startsWith("video/") }
		val profile = deviceProfile(enableFfmpegVideo = true)
		for (codec in listOf("h264", "hevc", "av1", "vp8", "vp9", "mpeg1video", "mpeg2video", "mpeg4", "vc1")) withClue(codec) {
			val conditions = profile.videoCodecConditions(codec)
			conditions.any { it.property == ProfileConditionValue.VIDEO_PROFILE && it.value == "none" } shouldBe false
			conditions.single { it.property == ProfileConditionValue.WIDTH }.value shouldBe "1920"
			conditions.single { it.property == ProfileConditionValue.HEIGHT }.value shouldBe "1080"
			conditions.single { it.property == ProfileConditionValue.VIDEO_BIT_DEPTH }.value shouldBe "8"
			conditions.single { it.property == ProfileConditionValue.VIDEO_FRAMERATE }.value shouldBe "30"
			profile.acceptsRange(codec, VideoRangeType.SDR) shouldBe true
			profile.acceptsRange(codec, VideoRangeType.HDR10) shouldBe false
			profile.acceptsRange(codec, VideoRangeType.DOVI) shouldBe false
		}
	}

	test("FFmpeg video does not relax an existing platform video profile") {
		every { FfmpegLibrary.supportsFormat(any()) } returns true
		val baseline = deviceProfile(supportsAv1 = true, supportsAv1Main10 = true, supportsAv1Hdr10 = true)
		val ffmpeg = deviceProfile(enableFfmpegVideo = true, supportsAv1 = true, supportsAv1Main10 = true, supportsAv1Hdr10 = true)
		ffmpeg.codecProfiles.filter { it.codec == "av1" } shouldBe baseline.codecProfiles.filter { it.codec == "av1" }
	}

	test("FFmpeg video respects a lower user resolution limit") {
		every { FfmpegLibrary.supportsFormat(MimeTypes.VIDEO_VC1) } returns true
		val conditions = deviceProfile(enableFfmpegVideo = true, maxResolution = PlaybackResolution.HD_720).videoCodecConditions("vc1")
		conditions.single { it.property == ProfileConditionValue.WIDTH }.value shouldBe "1280"
		conditions.single { it.property == ProfileConditionValue.HEIGHT }.value shouldBe "720"
	}

	test("FFmpeg video requires both opt-in and a decoder in the loaded library") {
		every { FfmpegLibrary.supportsFormat(MimeTypes.VIDEO_VC1) } returns true
		val disabled = deviceProfile(enableFfmpegVideo = false)
		val enabled = deviceProfile(enableFfmpegVideo = true)
		disabled.videoCodecConditions("vc1").any { it.value == "none" } shouldBe true
		enabled.videoCodecConditions("vc1").any { it.value == "none" } shouldBe false
		enabled.videoCodecConditions("av1").any { it.value == "none" } shouldBe true
	}

	test("software-only video excludes HDR from Server 12 transcode outputs") {
		every { FfmpegLibrary.supportsFormat(MimeTypes.VIDEO_H265) } returns true
		val profile = deviceProfile(enableFfmpegVideo = true)
		val excludedOutputs = profile.codecProfiles.filter { it.codec == "hevc" }
			.flatMap { it.conditions }
			.filter { it.property == ProfileConditionValue.VIDEO_RANGE_TYPE && it.condition == ProfileConditionType.NOT_EQUALS }
			.flatMap { it.value.orEmpty().split('|') }.toSet()
		(VideoRangeType.HDR10.serialName in excludedOutputs) shouldBe true
		(VideoRangeType.HLG.serialName in excludedOutputs) shouldBe true
		(VideoRangeType.DOVI.serialName in excludedOutputs) shouldBe true
		(VideoRangeType.SDR.serialName in excludedOutputs) shouldBe false
	}

	test("FFmpeg decoding keeps compressed audio available without platform decoders or passthrough") {
		val ffmpegMimes = setOf(MimeTypes.AUDIO_AC3, MimeTypes.AUDIO_E_AC3, MimeTypes.AUDIO_DTS, MimeTypes.AUDIO_TRUEHD)
		every { FfmpegLibrary.supportsFormat(any()) } answers { firstArg<String>() in ffmpegMimes }
		val profile = deviceProfile(ac3 = false, eac3 = false, dts = false, truehd = false, passthroughAudioCodecs = emptySet())
		val compressedCodecs = setOf("ac3", "eac3", "dca", "dts", "mlp", "truehd")

		for (directPlay in profile.directPlayProfiles.filter { it.type == DlnaProfileType.VIDEO || ',' in it.audioCodec.orEmpty() }) {
			directPlay.audioCodec.declarations().filter { it in compressedCodecs }.toSet() shouldBe compressedCodecs
		}
		profile.videoTranscodeProfile(Codec.Container.MP4).audioCodec.declarations()
			.filter { it in compressedCodecs }.toSet() shouldBe setOf("ac3", "eac3", "dts")
		(Codec.Audio.AC4 in profile.announcedAudioCodecs()) shouldBe false
	}

	test("audio direct play is limited to containers Media3 can demux") {
		val profile = deviceProfile()

		profile.generalAudioProfile().container.declarations() shouldContainExactlyInAnyOrder listOf(
			"aac",
			"ac3",
			"ac4",
			"eac3",
			"flac",
			"flv",
			"hls",
			"m4a",
			"mkv",
			"mov",
			"mp3",
			"mp4",
			"ogg",
			"ts",
			"wav",
			"webm",
		)
	}

	test("a backend without the Media3 FFmpeg renderer does not inherit its audio capabilities") {
		every { FfmpegLibrary.supportsFormat(any()) } returns true
		val profile = deviceProfile(enableFfmpegAudio = false, passthroughAudioCodecs = emptySet())

		profile.announcedAudioCodecs().any { it in setOf("ac3", "eac3", "dca", "dts", "mlp", "truehd", "ac4") } shouldBe false
	}

	test("local stereo downmix retains FFmpeg decodable audio and multichannel input") {
		every { FfmpegLibrary.supportsFormat(any()) } returns true
		val profile = deviceProfile(downMixAudio = true, passthroughAudioCodecs = emptySet())

		profile.announcedAudioCodecs().containsAll(listOf("ac3", "eac3", "dts", "truehd")) shouldBe true
		profile.codecProfiles.filter { it.type == CodecType.VIDEO_AUDIO }.flatMap { it.conditions }
			.single { it.property == ProfileConditionValue.AUDIO_CHANNELS }.value shouldBe "8"
	}

	test("MPV stereo downmix retains native audio codecs and multichannel input") {
		val profile = deviceProfile(
			downMixAudio = true,
			enableFfmpegAudio = false,
			enableMpvAudio = true,
			passthroughAudioCodecs = emptySet(),
		)

		profile.announcedAudioCodecs().containsAll(listOf("ac3", "eac3", "dts", "truehd")) shouldBe true
		profile.codecProfiles.filter { it.type == CodecType.VIDEO_AUDIO }.flatMap { it.conditions }
			.single { it.property == ProfileConditionValue.AUDIO_CHANNELS }.value shouldBe "8"
	}

	test("standalone audio downmix does not advertise channels beyond the local mixer limit") {
		val profile = deviceProfile(downMixAudio = true)
		profile.codecProfiles.filter { it.type == CodecType.AUDIO }.flatMap { it.conditions }
			.any { it.property == ProfileConditionValue.AUDIO_CHANNELS && it.value == "8" } shouldBe true
	}
	test("FFmpeg Opus remains available without an Android Opus decoder") {
		every { FfmpegLibrary.supportsFormat(MimeTypes.AUDIO_OPUS) } returns true
		("opus" in deviceProfile(supportsOpus = false, downMixAudio = true).announcedAudioCodecs()) shouldBe true
		("opus" in deviceProfile(supportsOpus = false, enableFfmpegAudio = false).announcedAudioCodecs()) shouldBe false
	}

	test("local stereo downmix accepts platform decoders but not passthrough-only codecs") {
		val profile = deviceProfile(downMixAudio = true, supportedAudioMimes = setOf(MimeTypes.AUDIO_AC3))
		("ac3" in profile.announcedAudioCodecs()) shouldBe true
		("truehd" in profile.announcedAudioCodecs()) shouldBe false
	}

	test("backends without local mixing retain server stereo conversion") {
		val profile = deviceProfile(downMixAudio = true, enableFfmpegAudio = false)
		profile.announcedAudioCodecs().toSet() shouldBe setOf("aac", "mp2", "mp3")
	}

	test("surround conversion uses route passthrough codecs for multichannel audio") {
		val profile = deviceProfile(
			enableMpvAudio = true,
			transcodeToPassthrough = true,
			passthroughAudioCodecs = setOf(Codec.Audio.AC3, Codec.Audio.DCA, Codec.Audio.DTS),
		)

		profile.videoTranscodeProfiles(Codec.Container.TS).first().run {
			audioCodec.declarations() shouldBe listOf(Codec.Audio.AC3)
			maxAudioChannels shouldBe null
		}
		profile.videoTranscodeProfiles(Codec.Container.MP4).first().run {
			audioCodec.declarations() shouldBe listOf(Codec.Audio.AC3, Codec.Audio.DTS)
			maxAudioChannels shouldBe null
		}
		profile.videoTranscodeProfiles(Codec.Container.TS).last().audioCodec.declarations() shouldBe
			listOf(Codec.Audio.AAC, Codec.Audio.EAC3, Codec.Audio.MP3)
		profile.videoTranscodeProfiles(Codec.Container.MP4).last().audioCodec.declarations() shouldBe
			listOf(Codec.Audio.AAC, Codec.Audio.EAC3, Codec.Audio.MP3, Codec.Audio.ALAC, Codec.Audio.FLAC, Codec.Audio.OPUS)
		profile.codecProfiles.single { codecProfile ->
			codecProfile.type == CodecType.VIDEO_AUDIO && codecProfile.codec.declarations().contains(Codec.Audio.AAC)
		}.run {
			codec.declarations().containsAll(listOf(Codec.Audio.AAC, Codec.Audio.FLAC, Codec.Audio.OPUS)) shouldBe true
			codec.declarations().any { it in setOf(Codec.Audio.AC3, Codec.Audio.DCA, Codec.Audio.DTS) } shouldBe false
			conditions.single { it.property == ProfileConditionValue.AUDIO_CHANNELS }.value shouldBe "2"
		}
	}

	test("DTS-only conversion rejects unsupported DTS-HD while allowing six channel core output") {
		val profile = deviceProfile(
			transcodeToPassthrough = true,
			supportsDtsHdPassthrough = false,
			passthroughAudioCodecs = setOf(Codec.Audio.DCA, Codec.Audio.DTS),
		)

		profile.codecProfiles.single { codecProfile ->
			codecProfile.type == CodecType.VIDEO_AUDIO &&
				codecProfile.codec.declarations().contains(Codec.Audio.DTS) &&
				codecProfile.conditions.any { it.property == ProfileConditionValue.AUDIO_PROFILE }
		}.run {
			conditions.single { it.property == ProfileConditionValue.AUDIO_CHANNELS }.value shouldBe "6"
			conditions.filter { it.property == ProfileConditionValue.AUDIO_PROFILE }.map { it.value }.toSet() shouldBe
				setOf("DTS-HD HRA", "DTS-HD MA")
			conditions.filter { it.property == ProfileConditionValue.AUDIO_PROFILE }.all {
				it.condition == ProfileConditionType.NOT_EQUALS
			} shouldBe true
			applyConditions.isEmpty() shouldBe true
		}
	}

	test("DTS-only surround conversion prefers fMP4 and keeps the MPEG-TS fallback") {
		val profile = deviceProfile(
			transcodeToPassthrough = true,
			passthroughAudioCodecs = setOf(Codec.Audio.DCA, Codec.Audio.DTS),
		)

		profile.transcodingProfiles
			.filter { it.type == DlnaProfileType.VIDEO }
			.map { it.container } shouldBe listOf(Codec.Container.MP4, Codec.Container.MP4, Codec.Container.TS)
		profile.videoTranscodeProfiles(Codec.Container.MP4).first().run {
			audioCodec.declarations().first() shouldBe Codec.Audio.DTS
			maxAudioChannels shouldBe null
		}
		profile.videoTranscodeProfile(Codec.Container.TS).audioCodec.declarations().first() shouldBe Codec.Audio.AAC
	}

	test("surround conversion leaves supported DTS-HD and EAC3 7.1 unrestricted") {
		val profile = deviceProfile(
			transcodeToPassthrough = true,
			passthroughAudioCodecs = setOf(Codec.Audio.AC3, Codec.Audio.EAC3, Codec.Audio.DCA, Codec.Audio.DTS),
		)
		profile.transcodingProfiles.filter { it.type == DlnaProfileType.VIDEO }.all { it.maxAudioChannels == null } shouldBe true
		profile.videoTranscodeProfiles(Codec.Container.MP4).last().audioCodec.declarations().contains(Codec.Audio.EAC3) shouldBe true
		profile.codecProfiles.single {
			it.type == CodecType.VIDEO_AUDIO && it.codec.declarations().toSet() == setOf(Codec.Audio.DCA, Codec.Audio.DTS)
		}.run {
			conditions.single().value shouldBe "6"
			applyConditions.map { it.value }.toSet() shouldBe setOf("DTS-HD HRA", "DTS-HD MA")
			applyConditions.all { it.condition == ProfileConditionType.NOT_EQUALS } shouldBe true
		}
		profile.codecProfiles.single { it.type == CodecType.VIDEO_AUDIO && it.codec == Codec.Audio.AC3 }
			.conditions.single().value shouldBe "6"
	}

	test("surround conversion keeps the normal profile without an encodable route codec") {
		val profile = deviceProfile(
			transcodeToPassthrough = true,
			passthroughAudioCodecs = setOf(Codec.Audio.AC4),
		)

		profile.videoTranscodeProfile(Codec.Container.TS).run {
			audioCodec.declarations().first() shouldBe Codec.Audio.AAC
			maxAudioChannels shouldBe null
		}
		profile.codecProfiles.any { codecProfile ->
			codecProfile.type == CodecType.VIDEO_AUDIO && codecProfile.codec.isNullOrBlank().not() &&
				codecProfile.conditions.any { condition ->
					condition.property == ProfileConditionValue.AUDIO_CHANNELS && condition.value == "2"
				}
		} shouldBe false
	}

	test("fMP4 audio codecs have individual remux profiles") {
		val profile = deviceProfile()

		profile.directPlayProfiles
			.filter { it.type == DlnaProfileType.AUDIO && it.container == Codec.Container.MP4 }
			.mapNotNull { it.audioCodec }
			.filterNot { ',' in it }
			.shouldContainExactlyInAnyOrder(
				Codec.Audio.AAC,
				Codec.Audio.AC3,
				Codec.Audio.EAC3,
				Codec.Audio.MP3,
				Codec.Audio.ALAC,
				Codec.Audio.FLAC,
				Codec.Audio.OPUS,
				Codec.Audio.DTS,
			)
	}

	test("audio transcoding uses fMP4 HLS") {
		val audioTranscode = deviceProfile().transcodingProfiles.single { it.type == DlnaProfileType.AUDIO }

		audioTranscode.container shouldBe Codec.Container.MP4
		audioTranscode.protocol shouldBe MediaStreamProtocol.HLS
		audioTranscode.audioCodec shouldBe Codec.Audio.AAC
	}

	test("video streaming prefers fMP4 and keeps MPEG-TS fallback") {
		deviceProfile().transcodingProfiles
			.filter { it.type == DlnaProfileType.VIDEO }
			.map { it.container } shouldBe listOf(Codec.Container.MP4, Codec.Container.TS)
	}

	test("video streaming prefers MPEG-TS when fMP4 preference is disabled") {
		deviceProfile(preferFmp4HlsContainer = false).transcodingProfiles
			.filter { it.type == DlnaProfileType.VIDEO }
			.map { it.container } shouldBe listOf(Codec.Container.TS, Codec.Container.MP4)
	}

	test("MPEG-TS video profile only advertises practical encoder codecs") {
		val supportedProfile = deviceProfile(
			supportsAv1 = true,
			supportedVideoMimes = setOf(MimeTypes.VIDEO_VP9),
		)

		supportedProfile.videoTranscodeProfile(Codec.Container.TS).videoCodec.declarations() shouldBe listOf("h264")
	}

	test("fMP4 video profile advertises decoder-supported AV1 and VP9 for stream copy") {
		val supportedProfile = deviceProfile(
			supportsAv1 = true,
			supportedVideoMimes = setOf(MimeTypes.VIDEO_VP9),
		)

		supportedProfile.videoTranscodeProfile(Codec.Container.MP4).videoCodec.declarations() shouldBe listOf(
			"h264",
			"av1",
			"vp9",
		)
	}

	test("fMP4 video profile omits AV1 and VP9 without device decoders") {
		deviceProfile().videoTranscodeProfile(Codec.Container.MP4).videoCodec.declarations() shouldBe listOf("h264")
	}

	test("AV1 uses the Server 12 Main profile name and decoder bit depth") {
		val main8Conditions = deviceProfile(supportsAv1 = true).videoCodecConditions(Codec.Video.AV1)
		val main10Conditions = deviceProfile(
			supportsAv1 = true,
			supportsAv1Main10 = true,
		).videoCodecConditions(Codec.Video.AV1)

		main8Conditions.single { it.property == ProfileConditionValue.VIDEO_PROFILE }.apply {
			condition shouldBe ProfileConditionType.EQUALS
			value shouldBe "main"
		}
		main8Conditions.single { it.property == ProfileConditionValue.VIDEO_BIT_DEPTH }.apply {
			condition shouldBe ProfileConditionType.LESS_THAN_EQUAL
			value shouldBe "8"
		}
		main10Conditions.single { it.property == ProfileConditionValue.VIDEO_BIT_DEPTH }.value shouldBe "10"
	}

	test("AV1 HDR10 and HDR10 Plus range claims are independent") {
		val hdr10PlusOnly = deviceProfile(
			supportsAv1 = true,
			supportsAv1Main10 = true,
			supportsAv1Hdr10Plus = true,
		)
		val unsupportedRanges = hdr10PlusOnly.unsupportedRanges(Codec.Video.AV1)

		unsupportedRanges.contains(VideoRangeType.HDR10.serialName) shouldBe true
		unsupportedRanges.contains(VideoRangeType.HDR10_PLUS.serialName) shouldBe false
		hdr10PlusOnly.acceptsRange(Codec.Video.AV1, VideoRangeType.HDR10_PLUS) shouldBe true
		hdr10PlusOnly.acceptsRange(Codec.Video.AV1, VideoRangeType.HDR10) shouldBe false
	}

	test("Server 12 rejects a singleton unsupported HDR10 Plus range") {
		val profile = deviceProfile(
			supportsVp9Main10 = true,
			supportsVp9Hdr = true,
			forceDisabledHdr = setOf(VideoRangeType.HDR10_PLUS),
		)
		profile.acceptsRange(Codec.Video.VP9, VideoRangeType.HDR10_PLUS) shouldBe false
		profile.acceptsRange(Codec.Video.VP9, VideoRangeType.HDR10) shouldBe true
		profile.acceptsRange(Codec.Video.VP9, VideoRangeType.SDR) shouldBe true
	}

	test("HDR10 decoders keep HDR10 Plus base-layer playback without native dynamic metadata") {
		val profile = deviceProfile(supportsAv1Hdr10 = true, supportsVp9Hdr = true, supportsHevcHdr10 = true)
		for (codec in listOf(Codec.Video.AV1, Codec.Video.VP9, Codec.Video.HEVC)) withClue(codec) {
			profile.acceptsRange(codec, VideoRangeType.HDR10_PLUS) shouldBe true
		}
	}

	test("Dolby Vision fallback does not offer an unsupported HDR10 transcode output") {
		val profile = deviceProfile(supportsAv1 = true, supportsAv1Main10 = true, supportsAv1Hdr10Plus = true)
		val failedConditions = profile.codecProfiles
			.filter { it.codec == Codec.Video.AV1 && it.applyConditions.isNotEmpty() }
			.filter { it.applyConditions.all { condition -> condition.matchesServer12Range(VideoRangeType.DOVI_WITH_HDR10) } }
			.flatMap { it.conditions }
			.filter { it.property == ProfileConditionValue.VIDEO_RANGE_TYPE }
			.filterNot { it.matchesServer12Range(VideoRangeType.DOVI_WITH_HDR10) }
		// StreamBuilder uses NotEquals values as the exclusions for the encoder's rangetype option.
		val excludedOutputs = failedConditions.last().value.orEmpty().split('|').filter(String::isNotEmpty)
		(VideoRangeType.HDR10.serialName in excludedOutputs) shouldBe true
		(VideoRangeType.HDR10_PLUS.serialName in excludedOutputs) shouldBe false
	}

	test("Server 12 HDR exclusions honor both overrides independently for every video codec") {
		val hdrRanges = setOf(VideoRangeType.HDR10, VideoRangeType.HDR10_PLUS)
		val cases = listOf(
			Triple(emptySet(), true, true),
			Triple(setOf(VideoRangeType.HDR10), false, true),
			Triple(setOf(VideoRangeType.HDR10_PLUS), true, false),
			Triple(hdrRanges, false, false),
		)
		for ((disabled, acceptsHdr10, acceptsHdr10Plus) in cases) {
			val profile = deviceProfile(
				forceEnabledHdr = hdrRanges - disabled,
				forceDisabledHdr = disabled + VideoRangeType.DOVI_INVALID,
			)
			for (codec in listOf(Codec.Video.AV1, Codec.Video.VP9, Codec.Video.HEVC)) withClue("$codec disabled=$disabled") {
				profile.acceptsRange(codec, VideoRangeType.HDR10) shouldBe acceptsHdr10
				profile.acceptsRange(codec, VideoRangeType.HDR10_PLUS) shouldBe acceptsHdr10Plus
				profile.acceptsRange(codec, VideoRangeType.SDR) shouldBe true
				profile.acceptsRange(codec, VideoRangeType.DOVI_INVALID) shouldBe false
			}
		}
	}

	test("VP9 advertises only decoder-supported profiles and limits") {
		val main8Conditions = deviceProfile(
			supportedVideoMimes = setOf(MimeTypes.VIDEO_VP9),
			maxVideoWidth = 1920,
			maxVideoHeight = 1080,
		).videoCodecConditions(Codec.Video.VP9)
		val main10Conditions = deviceProfile(
			supportedVideoMimes = setOf(MimeTypes.VIDEO_VP9),
			supportsVp9Main10 = true,
		).videoCodecConditions(Codec.Video.VP9)

		main8Conditions.single { it.property == ProfileConditionValue.VIDEO_PROFILE }.apply {
			condition shouldBe ProfileConditionType.EQUALS
			value shouldBe "profile 0"
		}
		main8Conditions.single { it.property == ProfileConditionValue.VIDEO_BIT_DEPTH }.value shouldBe "8"
		main8Conditions.single { it.property == ProfileConditionValue.WIDTH }.value shouldBe "1920"
		main8Conditions.single { it.property == ProfileConditionValue.HEIGHT }.value shouldBe "1080"
		main10Conditions.single { it.property == ProfileConditionValue.VIDEO_PROFILE }
			.value.orEmpty().split('|') shouldBe listOf("profile 0", "profile 2")
		main10Conditions.single { it.property == ProfileConditionValue.VIDEO_BIT_DEPTH }.value shouldBe "10"
	}

	test("VP9 Profile 2 alone does not advertise Profile 0") {
		val conditions = deviceProfile(supportsVp9Main10 = true).videoCodecConditions(Codec.Video.VP9)
		conditions.single { it.property == ProfileConditionValue.VIDEO_PROFILE }.value shouldBe "profile 2"
	}

	test("MPEG4 Simple decoder permits Simple but not Advanced Simple content") {
		val conditions = deviceProfile(mpeg4SimpleSupported = true).videoCodecConditions(Codec.Video.MPEG4)
		conditions.single { it.property == ProfileConditionValue.VIDEO_PROFILE }.value shouldBe "Simple Profile"
	}

	test("MPEG4 Advanced Simple decoder does not advertise unrelated profiles") {
		val conditions = deviceProfile(mpeg4AspSupported = true).videoCodecConditions(Codec.Video.MPEG4)
		conditions.single { it.property == ProfileConditionValue.VIDEO_PROFILE }.value shouldBe "Advanced Simple Profile"
	}

	test("VP9 rejects HDR ranges not exposed by the decoder") {
		val plainMain10 = deviceProfile(
			supportedVideoMimes = setOf(MimeTypes.VIDEO_VP9),
			supportsVp9Main10 = true,
		)
		val hdr = deviceProfile(
			supportedVideoMimes = setOf(MimeTypes.VIDEO_VP9),
			supportsVp9Main10 = true,
			supportsVp9Hdr = true,
		)
		val hdr10Plus = deviceProfile(
			supportedVideoMimes = setOf(MimeTypes.VIDEO_VP9),
			supportsVp9Main10 = true,
			supportsVp9Hdr = true,
			supportsVp9Hdr10Plus = true,
		)
		val hdr10PlusOnly = deviceProfile(
			supportedVideoMimes = setOf(MimeTypes.VIDEO_VP9),
			supportsVp9Main10 = true,
			supportsVp9Hdr10Plus = true,
		)

		plainMain10.unsupportedRanges(Codec.Video.VP9) shouldBe setOf(
			VideoRangeType.HDR10.serialName,
			VideoRangeType.HDR10_PLUS.serialName,
		)
		hdr.unsupportedRanges(Codec.Video.VP9) shouldBe emptySet()
		hdr10Plus.unsupportedRanges(Codec.Video.VP9) shouldBe emptySet()
		hdr10PlusOnly.unsupportedRanges(Codec.Video.VP9) shouldBe setOf(VideoRangeType.HDR10.serialName)
	}

	test("disabled passthrough codecs remain available when locally decodable") {
		val profile = deviceProfile(
			ac3 = false,
			eac3 = false,
			dts = false,
			truehd = false,
			supportedAudioMimes = setOf(
				MimeTypes.AUDIO_AC3,
				MimeTypes.AUDIO_E_AC3,
				MimeTypes.AUDIO_DTS,
				MimeTypes.AUDIO_TRUEHD,
			),
		)
		val announcedAudioCodecs = profile.announcedAudioCodecs()

		announcedAudioCodecs.filter { it in setOf(
			Codec.Audio.AC3,
			Codec.Audio.EAC3,
			Codec.Audio.DCA,
			Codec.Audio.DTS,
			Codec.Audio.MLP,
			Codec.Audio.TRUEHD,
		) }.toSet() shouldBe setOf(
			Codec.Audio.AC3,
			Codec.Audio.EAC3,
			Codec.Audio.DCA,
			Codec.Audio.DTS,
			Codec.Audio.MLP,
			Codec.Audio.TRUEHD,
		)
	}

	test("unavailable passthrough codec remains available when locally decodable") {
		val profile = deviceProfile(
			supportedAudioMimes = setOf(MimeTypes.AUDIO_AC3),
			passthroughAudioCodecs = emptySet(),
		)

		(Codec.Audio.AC3 in profile.announcedAudioCodecs()) shouldBe true
	}

	test("EAC3 JOC decoder keeps the Server 12 EAC3 family available") {
		val profile = deviceProfile(
			eac3 = false,
			supportedAudioMimes = setOf(MimeTypes.AUDIO_E_AC3_JOC),
			passthroughAudioCodecs = emptySet(),
		)

		(Codec.Audio.EAC3 in profile.announcedAudioCodecs()) shouldBe true
	}

	test("DTS Express decoder keeps the Server 12 DTS family available") {
		val profile = deviceProfile(
			dts = false,
			supportedAudioMimes = setOf(MimeTypes.AUDIO_DTS_EXPRESS),
			passthroughAudioCodecs = emptySet(),
		)
		val announcedAudioCodecs = profile.announcedAudioCodecs()

		(Codec.Audio.DCA in announcedAudioCodecs) shouldBe true
		(Codec.Audio.DTS in announcedAudioCodecs) shouldBe true
	}

	test("DTS HD decoder keeps the Server 12 DTS family available") {
		val profile = deviceProfile(
			dts = false,
			supportedAudioMimes = setOf(MimeTypes.AUDIO_DTS_HD),
			passthroughAudioCodecs = emptySet(),
		)
		val announcedAudioCodecs = profile.announcedAudioCodecs()

		(Codec.Audio.DCA in announcedAudioCodecs) shouldBe true
		(Codec.Audio.DTS in announcedAudioCodecs) shouldBe true
	}

	test("DTS UHD decoder alone does not advertise the broader Server 12 DTS family") {
		val profile = deviceProfile(
			dts = false,
			supportedAudioMimes = setOf(MimeTypes.AUDIO_DTS_UHD_P2),
			passthroughAudioCodecs = emptySet(),
		)
		val announcedAudioCodecs = profile.announcedAudioCodecs()

		(Codec.Audio.DCA in announcedAudioCodecs) shouldBe false
		(Codec.Audio.DTS in announcedAudioCodecs) shouldBe false
	}

	test("unavailable and undecodable passthrough codecs are omitted") {
		val profile = deviceProfile(passthroughAudioCodecs = setOf(Codec.Audio.AC3))
		val announcedAudioCodecs = profile.announcedAudioCodecs()

		(Codec.Audio.AAC in announcedAudioCodecs) shouldBe true
		(Codec.Audio.AC3 in announcedAudioCodecs) shouldBe true
		announcedAudioCodecs.any { it in setOf(
			Codec.Audio.AC4,
			Codec.Audio.EAC3,
			Codec.Audio.DCA,
			Codec.Audio.DTS,
			Codec.Audio.MLP,
			Codec.Audio.TRUEHD,
		) } shouldBe false
	}

	test("video direct play uses demuxable containers and server codec names") {
		val profile = deviceProfile()
		val video = profile.directPlayProfiles.single { it.type == DlnaProfileType.VIDEO }

		video.container.declarations() shouldContainExactlyInAnyOrder listOf(
			"avi",
			"flv",
			"hls",
			"m4v",
			"mkv",
			"mov",
			"mp4",
			"mpeg",
			"ts",
			"webm",
		)
		video.videoCodec.declarations() shouldContainExactlyInAnyOrder listOf(
			"av1",
			"h264",
			"hevc",
			"mpeg1video",
			"mpeg2video",
			"mpeg4",
			"vc1",
			"vp8",
			"vp9",
		)
	}

	test("optional video codecs are rejected when the device has no decoder") {
		val profile = deviceProfile()

		listOf("mpeg1video", "mpeg2video", "mpeg4", "vp8", "vp9").forEach { codec ->
			profile.codecProfiles
				.filter { it.codec == codec }
				.flatMap { it.conditions }
				.any {
					it.property == ProfileConditionValue.VIDEO_PROFILE &&
						it.condition == ProfileConditionType.EQUALS &&
						it.value == "none"
				} shouldBe true
		}
	}

	test("optional video codecs remain available when the device has a decoder") {
		val profile = deviceProfile(
			mpeg4AspSupported = true,
			supportedVideoMimes = setOf(
				MimeTypes.VIDEO_MPEG2,
				MimeTypes.VIDEO_VP8,
				MimeTypes.VIDEO_VP9,
			),
		)

		listOf("mpeg1video", "mpeg2video", "mpeg4", "vp8", "vp9").forEach { codec ->
			withClue(codec) {
				profile.codecProfiles
					.filter { it.codec == codec }
					.flatMap { it.conditions }
					.none {
						it.property == ProfileConditionValue.VIDEO_PROFILE &&
							it.condition == ProfileConditionType.EQUALS &&
							it.value == "none"
					} shouldBe true
			}
		}
	}
})

private fun deviceProfile(
	enableFfmpegAudio: Boolean = true,
	enableMpvAudio: Boolean = false,
	enableFfmpegVideo: Boolean = false,
	preferFmp4HlsContainer: Boolean = true,
	transcodeToPassthrough: Boolean = false,
	supportsDtsHdPassthrough: Boolean = true,
	maxResolution: PlaybackResolution = PlaybackResolution.NATIVE,
	downMixAudio: Boolean = false,
	ac3: Boolean = true,
	eac3: Boolean = true,
	dts: Boolean = true,
	truehd: Boolean = true,
	supportsAv1: Boolean = false,
	supportsOpus: Boolean = true,
	supportsAv1Main10: Boolean = false,
	supportsAv1Hdr10: Boolean = false,
	supportsAv1Hdr10Plus: Boolean = false,
	supportsVp9Main10: Boolean = false,
	supportsVp9Hdr: Boolean = false,
	supportsVp9Hdr10Plus: Boolean = false,
	supportsHevcHdr10: Boolean = false,
	mpeg4AspSupported: Boolean = false,
	mpeg4SimpleSupported: Boolean = false,
	maxVideoWidth: Int = 3840,
	maxVideoHeight: Int = 2160,
	supportedAudioMimes: Set<String> = emptySet(),
	supportedVideoMimes: Set<String> = emptySet(),
	forceEnabledHdr: Set<VideoRangeType> = emptySet(),
	forceDisabledHdr: Set<VideoRangeType> = emptySet(),
	passthroughAudioCodecs: Set<String> = setOf(
		Codec.Audio.AC3,
		Codec.Audio.AC4,
		Codec.Audio.DCA,
		Codec.Audio.DTS,
		Codec.Audio.EAC3,
		Codec.Audio.MLP,
		Codec.Audio.TRUEHD,
	),
): DeviceProfile {
	mockkConstructor(Size::class)
	every { anyConstructed<Size>().width } returns maxVideoWidth
	every { anyConstructed<Size>().height } returns maxVideoHeight
	val size = mockk<Size> {
		every { width } returns maxVideoWidth
		every { height } returns maxVideoHeight
	}
	val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true) {
		every { getMaxResolution(any()) } returns size
		every { supportsAV1() } returns supportsAv1
		every { supportsAV1Main10() } returns supportsAv1Main10
		every { supportsAV1HDR10() } returns supportsAv1Hdr10
		every { supportsAV1HDR10Plus() } returns supportsAv1Hdr10Plus
		every { supportsMpeg2() } returns (MimeTypes.VIDEO_MPEG2 in supportedVideoMimes)
		every { supportsMpeg4Asp() } returns mpeg4AspSupported
		every { supportsMpeg4Simple() } returns mpeg4SimpleSupported
		every { supportsOpus() } returns supportsOpus
		every { supportsVp8() } returns (MimeTypes.VIDEO_VP8 in supportedVideoMimes)
		every { supportsVp9() } returns (MimeTypes.VIDEO_VP9 in supportedVideoMimes || supportsVp9Main10)
		every { supportsVp9Main8() } returns (MimeTypes.VIDEO_VP9 in supportedVideoMimes)
		every { supportsVp9Main10() } returns supportsVp9Main10
		every { supportsVp9HDR() } returns supportsVp9Hdr
		every { supportsVp9HDR10Plus() } returns supportsVp9Hdr10Plus
		every { supportsHevcHDR10() } returns supportsHevcHdr10
		every { supportsMimeType(any()) } answers {
			val mime = firstArg<String>()
			mime in supportedAudioMimes || mime in supportedVideoMimes
		}
	}
	return createDeviceProfile(
		mediaTest = mediaTest,
		maxBitrate = 100_000_000,
		maxResolution = maxResolution,
		isAC3PrefEnabled = ac3,
		isEAC3PrefEnabled = eac3,
		isDTSPrefEnabled = dts,
		isTrueHDPrefEnabled = truehd,
		downMixAudio = downMixAudio,
		assDirectPlay = true,
		pgsDirectPlay = true,
		userAVCLevel = null,
		userHEVCLevel = null,
		forceEnabledHdr = forceEnabledHdr,
		forceDisabledHdr = forceDisabledHdr,
		passthroughAudioCodecs = passthroughAudioCodecs,
		transcodeToPassthrough = transcodeToPassthrough,
		supportsDtsHdPassthrough = supportsDtsHdPassthrough,
		enableFfmpegAudio = enableFfmpegAudio,
		enableMpvAudio = enableMpvAudio,
		enableFfmpegVideo = enableFfmpegVideo,
		preferFmp4HlsContainer = preferFmp4HlsContainer,
	)
}

private fun DeviceProfile.generalAudioProfile() = directPlayProfiles.single { profile ->
	profile.type == DlnaProfileType.AUDIO && ',' in profile.audioCodec.orEmpty()
}

private fun DeviceProfile.videoTranscodeProfile(container: String) = transcodingProfiles.single { profile ->
	profile.type == DlnaProfileType.VIDEO && profile.container == container
}

private fun DeviceProfile.videoTranscodeProfiles(container: String) = transcodingProfiles.filter { profile ->
	profile.type == DlnaProfileType.VIDEO && profile.container == container
}

private fun DeviceProfile.announcedAudioCodecs() = directPlayProfiles.flatMap { profile ->
	profile.audioCodec.declarations()
}

private fun DeviceProfile.videoCodecConditions(codec: String) = codecProfiles
	.filter { it.codec == codec }
	.flatMap { it.conditions }

private fun DeviceProfile.unsupportedRanges(codec: String) = codecProfiles
	.asSequence()
	.filter { it.codec == codec }
	.flatMap { it.applyConditions.asSequence() }
	.filter { it.property == ProfileConditionValue.VIDEO_RANGE_TYPE }
	.flatMap { it.value.orEmpty().split('|').asSequence() }
	.filter(String::isNotEmpty)
	.toSet()

private fun String?.declarations() = orEmpty().split(',').filter(String::isNotBlank)

private fun DeviceProfile.acceptsRange(codec: String, range: VideoRangeType) = codecProfiles
	.filter { it.container == null && it.codec == codec && it.conditions.any { condition -> condition.property == ProfileConditionValue.VIDEO_RANGE_TYPE } }
	.filter { it.applyConditions.all { condition -> condition.matchesServer12Range(range) } }
	.all { it.conditions.filter { condition -> condition.property == ProfileConditionValue.VIDEO_RANGE_TYPE }.all { condition -> condition.matchesServer12Range(range) } }

// Characterizes Server 12 ConditionProcessor's HDR10Plus fallback, including NotEquals.
// https://github.com/jellyfin/jellyfin/blob/v12.0/MediaBrowser.Model/Dlna/ConditionProcessor.cs
private fun ProfileCondition.matchesServer12Range(range: VideoRangeType): Boolean {
	if (range == VideoRangeType.HDR10_PLUS && matchesServer12Range(VideoRangeType.HDR10)) return true
	if (condition == ProfileConditionType.EQUALS_ANY) return range.serialName in value.orEmpty().split('|')
	val expected = VideoRangeType.entries.find { it.serialName == value } ?: return false
	return when (condition) {
		ProfileConditionType.EQUALS -> range == expected
		ProfileConditionType.NOT_EQUALS -> range != expected
		else -> error("Unexpected range condition: $condition")
	}
}
