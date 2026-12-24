package org.jellyfin.androidtv.util.profile

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.jellyfin.androidtv.constant.Codec
import org.jellyfin.sdk.model.api.CodecProfile
import org.jellyfin.sdk.model.api.CodecType
import org.jellyfin.sdk.model.api.DeviceProfile
import org.jellyfin.sdk.model.api.ProfileConditionType
import org.jellyfin.sdk.model.api.ProfileConditionValue
import org.jellyfin.sdk.model.api.VideoRangeType

class DeviceProfileRangeTypeTests : FunSpec({
	beforeEach {
		mockkObject(KnownDefects)
		every { KnownDefects.unreportedDoviProfile7Support } returns false
	}

	afterEach {
		unmockkObject(KnownDefects)
	}

	fun createProfile(
		hevcDolbyVision: Boolean,
		forceEnabledHdr: Set<VideoRangeType> = emptySet(),
		forceDisabledHdr: Set<VideoRangeType> = emptySet(),
	): DeviceProfile {
		val mediaTest = mockk<MediaCodecCapabilitiesTest>(relaxed = true) {
			every { supportsHevc() } returns true
			every { supportsHevcMain10() } returns true
			every { supportsHevcHDR10() } returns true
			every { supportsHevcHDR10Plus() } returns true
			every { supportsHevcDolbyVision() } returns hevcDolbyVision
			every { supportsHevcDolbyVisionProfile5() } returns hevcDolbyVision
			every { supportsHevcDolbyVisionProfile8() } returns hevcDolbyVision
			every { supportsHevcDolbyVisionEL() } returns false
			every { supportsAV1() } returns false
		}

		return createDeviceProfile(
			mediaTest = mediaTest,
			maxBitrate = 100_000_000,
			isAC3PrefEnabled = true,
			isEAC3PrefEnabled = true,
			isDTSPrefEnabled = false,
			isTrueHDPrefEnabled = false,
			downMixAudio = false,
			assDirectPlay = false,
			pgsDirectPlay = false,
			userAVCLevel = null,
			userHEVCLevel = null,
			forceEnabledHdr = forceEnabledHdr,
			forceDisabledHdr = forceDisabledHdr,
		)
	}

	fun DeviceProfile.rangeTypeProfiles(codec: String, container: String?): List<CodecProfile> = codecProfiles.filter { profile ->
		profile.type == CodecType.VIDEO &&
			profile.codec == codec &&
			profile.container == container &&
			profile.conditions.any { it.property == ProfileConditionValue.VIDEO_RANGE_TYPE }
	}

	fun CodecProfile.rangeTypes(): List<String> {
		if (container == null) {
			val excluded = applyConditions.single { it.property == ProfileConditionValue.VIDEO_RANGE_TYPE }
			excluded.condition shouldBe ProfileConditionType.EQUALS_ANY
			return VideoRangeType.entries.filter { it != VideoRangeType.UNKNOWN }
				.map { it.serialName } - excluded.value!!.split('|').toSet()
		}
		val condition = conditions.single { it.property == ProfileConditionValue.VIDEO_RANGE_TYPE }
		condition.condition shouldBe ProfileConditionType.EQUALS_ANY
		return condition.value!!.split('|')
	}

	test("HEVC profile declares supported range types including Dolby Vision") {
		val profile = createProfile(hevcDolbyVision = true)

		val hevc = profile.rangeTypeProfiles(Codec.Video.HEVC, container = null)
		hevc shouldHaveSize 1
		hevc.single().conditions.single().condition shouldBe ProfileConditionType.NOT_EQUALS

		val rangeTypes = hevc.single().rangeTypes()
		rangeTypes shouldContainAll listOf(
			VideoRangeType.SDR.serialName,
			VideoRangeType.HDR10.serialName,
			VideoRangeType.HDR10_PLUS.serialName,
			VideoRangeType.DOVI.serialName,
			VideoRangeType.DOVI_WITH_HDR10.serialName,
		)
		rangeTypes shouldNotContain VideoRangeType.DOVI_INVALID.serialName
		rangeTypes shouldNotContain VideoRangeType.DOVI_WITH_EL.serialName
		rangeTypes shouldNotContain VideoRangeType.UNKNOWN.serialName
	}

	test("HEVC MPEG-TS profile excludes Dolby Vision when the device supports it") {
		val profile = createProfile(hevcDolbyVision = true)

		val hevcTs = profile.rangeTypeProfiles(Codec.Video.HEVC, container = Codec.Container.TS)
		hevcTs shouldHaveSize 1

		val rangeTypes = hevcTs.single().rangeTypes()
		rangeTypes shouldContain VideoRangeType.HDR10.serialName
		rangeTypes shouldContain VideoRangeType.HDR10_PLUS.serialName
		rangeTypes.filter { it.startsWith("DOVI") }.shouldBeEmpty()
	}

	test("HEVC range types exclude Dolby Vision without device support") {
		val profile = createProfile(hevcDolbyVision = false)

		val rangeTypes = profile.rangeTypeProfiles(Codec.Video.HEVC, container = null).single().rangeTypes()
		rangeTypes shouldNotContain VideoRangeType.DOVI.serialName
		rangeTypes shouldNotContain VideoRangeType.DOVI_WITH_HDR10.serialName

		// Dolby Vision is already excluded for all containers.
		profile.rangeTypeProfiles(Codec.Video.HEVC, container = Codec.Container.TS).shouldBeEmpty()
	}

	test("HDR overrides are reflected in the declared range types") {
		val profile = createProfile(
			hevcDolbyVision = false,
			forceEnabledHdr = setOf(VideoRangeType.DOVI),
			forceDisabledHdr = setOf(VideoRangeType.HDR10_PLUS),
		)

		val rangeTypes = profile.rangeTypeProfiles(Codec.Video.HEVC, container = null).single().rangeTypes()
		rangeTypes shouldContain VideoRangeType.DOVI.serialName
		rangeTypes shouldNotContain VideoRangeType.HDR10_PLUS.serialName
	}
})
