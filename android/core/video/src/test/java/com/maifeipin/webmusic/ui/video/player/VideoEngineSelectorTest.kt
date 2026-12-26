package com.maifeipin.webmusic.ui.video.player

import com.maifeipin.webmusic.core.network.MediaFileDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoEngineSelectorTest {

    private val phoneLikeCaps = DeviceVideoCapabilities.fromCodecDescriptors(
        descriptors = listOf(
            CodecDescriptor("c2.qti.avc.decoder", isEncoder = false, isHardwareAccelerated = true, supportedTypes = listOf("video/avc"), avcProfiles = setOf(1, 2, 8)),
            CodecDescriptor("c2.qti.hevc.decoder", isEncoder = false, isHardwareAccelerated = true, supportedTypes = listOf("video/hevc"), hevcProfiles = setOf(1, DeviceVideoCapabilities.HEVC_PROFILE_MAIN_10)),
            CodecDescriptor("c2.android.mpeg4.decoder", isEncoder = false, isHardwareAccelerated = false, supportedTypes = listOf("video/mp4v-es"))
        ),
        isTelevision = false,
        deviceFingerprint = "OnePlus|PJZ110|sdk37"
    )

    private val tvLikeCaps = DeviceVideoCapabilities.fromCodecDescriptors(
        descriptors = listOf(
            CodecDescriptor("OMX.realtek.video.decoder", isEncoder = false, isHardwareAccelerated = true, supportedTypes = listOf("video/avc", "video/hevc", "video/mp4v-es", "video/mpeg2"), hevcProfiles = setOf(1, DeviceVideoCapabilities.HEVC_PROFILE_MAIN_10))
        ),
        isTelevision = true,
        deviceFingerprint = "Skyworth|7R301_A5P|sdk29"
    )

    @Test
    fun capabilitiesDistinguishMpeg2AndHardwareMpeg4WithoutHardcodingDeviceModels() {
        assertFalse(phoneLikeCaps.hasMpeg2Decoder)
        assertFalse(phoneLikeCaps.hasHardwareMpeg4Decoder)
        assertTrue(phoneLikeCaps.hasSoftwareMpeg4Decoder)
        assertTrue(phoneLikeCaps.hasHevc10BitDecoder)
        assertFalse(phoneLikeCaps.hasH26410BitDecoder)

        assertTrue(tvLikeCaps.hasMpeg2Decoder)
        assertTrue(tvLikeCaps.hasHardwareMpeg4Decoder)
        assertTrue(tvLikeCaps.hasHevc10BitDecoder)
        assertFalse(tvLikeCaps.hasH26410BitDecoder)
    }

    @Test
    fun flvAndStandardFormatsRouteToExoFirstOnBothPhoneAndTv() {
        for (caps in listOf(phoneLikeCaps, tvLikeCaps)) {
            val flv = VideoEngineSelector.selectInitialEngine(
                hints = VideoMediaHints(extension = "flv", videoCodec = "h264", audioCodec = "aac"),
                capabilities = caps,
                supportsVlcFallback = true
            )
            assertEquals(VideoEngineType.EXO, flv.engine)
            assertEquals(EngineSelectionReason.DEFAULT_EXO_FIRST, flv.reason)

            val mp4 = VideoEngineSelector.selectInitialEngine(
                hints = VideoMediaHints(extension = "mp4", videoCodec = "h264"),
                capabilities = caps,
                supportsVlcFallback = true
            )
            assertEquals(VideoEngineType.EXO, mp4.engine)

            val mkv = VideoEngineSelector.selectInitialEngine(
                hints = VideoMediaHints(extension = "mkv", videoCodec = "hevc", pixelFormat = "yuv420p10le"),
                capabilities = caps,
                supportsVlcFallback = true
            )
            assertEquals(VideoEngineType.EXO, mkv.engine)
        }
    }

    @Test
    fun mpeg2AndH26410BitAndAviFourCcFollowCapabilityAwareRules() {
        // TS MPEG-2: Phone -> VLC, TV (has HW MPEG-2) -> EXO
        val mpeg2Hints = VideoMediaHints(extension = "ts", videoCodec = "mpeg2video")
        assertEquals(
            VideoEngineType.LIBVLC,
            VideoEngineSelector.selectInitialEngine(mpeg2Hints, phoneLikeCaps, supportsVlcFallback = true).engine
        )
        assertEquals(
            VideoEngineType.EXO,
            VideoEngineSelector.selectInitialEngine(mpeg2Hints, tvLikeCaps, supportsVlcFallback = true).engine
        )

        // H.264 10-bit: Both lack AVC High10 -> VLC
        val avc10Hints = VideoMediaHints(extension = "mkv", videoCodec = "h264", pixelFormat = "yuv420p10le")
        assertEquals(
            VideoEngineType.LIBVLC,
            VideoEngineSelector.selectInitialEngine(avc10Hints, phoneLikeCaps, supportsVlcFallback = true).engine
        )
        assertEquals(
            VideoEngineType.LIBVLC,
            VideoEngineSelector.selectInitialEngine(avc10Hints, tvLikeCaps, supportsVlcFallback = true).engine
        )

        // AVI DX50: Phone (SW MPEG-4 only) -> VLC; TV (HW MPEG-4) -> EXO
        val dx50Hints = VideoMediaHints(extension = "avi", videoCodec = "mpeg4", videoTag = "DX50")
        assertEquals(
            VideoEngineType.LIBVLC,
            VideoEngineSelector.selectInitialEngine(dx50Hints, phoneLikeCaps, supportsVlcFallback = true).engine
        )
        assertEquals(
            VideoEngineType.EXO,
            VideoEngineSelector.selectInitialEngine(dx50Hints, tvLikeCaps, supportsVlcFallback = true).engine
        )

        // AVI XVID or untagged AVI: Phone -> EXO first; TV -> VLC first (avoids Media3 AviExtractor silent MP3 audio)
        val xvidHints = VideoMediaHints(extension = "avi", videoCodec = "mpeg4", videoTag = "XVID")
        assertEquals(
            VideoEngineType.EXO,
            VideoEngineSelector.selectInitialEngine(xvidHints, phoneLikeCaps, supportsVlcFallback = true).engine
        )
        assertEquals(
            VideoEngineType.LIBVLC,
            VideoEngineSelector.selectInitialEngine(xvidHints, tvLikeCaps, supportsVlcFallback = true).engine
        )
        val untaggedAviHints = VideoMediaHints(extension = "avi")
        assertEquals(
            VideoEngineType.LIBVLC,
            VideoEngineSelector.selectInitialEngine(untaggedAviHints, tvLikeCaps, supportsVlcFallback = true).engine
        )
    }

    @Test
    fun rememberedRoutePreservesVlcSoftwareStrategyAndRespectsPriorityAndLiteBoundary() {
        val hints = VideoMediaHints(extension = "mkv")
        val rememberedSw = VideoEngineSelector.selectInitialEngine(
            hints = hints,
            capabilities = tvLikeCaps,
            supportsVlcFallback = true,
            mode = VideoEngineMode.AUTO,
            rememberedRoute = SuccessfulPlaybackRoute.VLC_SOFTWARE
        )
        assertEquals(VideoEngineType.LIBVLC, rememberedSw.engine)
        assertEquals(SuccessfulPlaybackRoute.VLC_SOFTWARE, rememberedSw.route)
        assertTrue(rememberedSw.preferSoftwareVideoDecode)
        assertEquals(EngineSelectionReason.REMEMBERED_SUCCESS, rememberedSw.reason)

        val rememberedAuto = VideoEngineSelector.selectInitialEngine(
            hints = VideoMediaHints(extension = "avi"),
            capabilities = tvLikeCaps,
            supportsVlcFallback = true,
            mode = VideoEngineMode.AUTO,
            rememberedRoute = SuccessfulPlaybackRoute.VLC_AUTO
        )
        assertEquals(VideoEngineType.LIBVLC, rememberedAuto.engine)
        assertEquals(SuccessfulPlaybackRoute.VLC_AUTO, rememberedAuto.route)
        assertFalse(rememberedAuto.preferSoftwareVideoDecode)

        // Manual EXO overrides remembered VLC_SOFTWARE
        val manualExo = VideoEngineSelector.selectInitialEngine(
            hints = hints,
            capabilities = tvLikeCaps,
            supportsVlcFallback = true,
            mode = VideoEngineMode.FORCE_EXO,
            rememberedRoute = SuccessfulPlaybackRoute.VLC_SOFTWARE
        )
        assertEquals(VideoEngineType.EXO, manualExo.engine)
        assertEquals(SuccessfulPlaybackRoute.EXO_DEFAULT, manualExo.route)
        assertFalse(manualExo.preferSoftwareVideoDecode)
        assertEquals(EngineSelectionReason.MANUAL_OVERRIDE, manualExo.reason)

        // Lite NEVER selects LIBVLC even with manual FORCE_VLC or remembered VLC_SOFTWARE
        val liteDecision = VideoEngineSelector.selectInitialEngine(
            hints = VideoMediaHints(extension = "rmvb"),
            capabilities = phoneLikeCaps,
            supportsVlcFallback = false,
            mode = VideoEngineMode.FORCE_VLC,
            rememberedRoute = SuccessfulPlaybackRoute.VLC_SOFTWARE
        )
        assertEquals(VideoEngineType.EXO, liteDecision.engine)
        assertEquals(SuccessfulPlaybackRoute.EXO_DEFAULT, liteDecision.route)
        assertEquals(EngineSelectionReason.LITE_SINGLE_ENGINE, liteDecision.reason)
    }

    @Test
    fun unsupportedOnlyVideoTrackDetectedWithoutAudioOnlyFalsePositives() {
        // Audio-only file (empty video groups) -> false
        assertFalse(VideoEngineSelector.hasUnsupportedOnlyVideoTrack(emptyList()))
        // Supported H.264 track -> false
        assertFalse(
            VideoEngineSelector.hasUnsupportedOnlyVideoTrack(
                listOf(VideoTrackGroupSummary(hasTracks = true, hasAnySupportedTrack = true, sampleMimeTypes = listOf("video/avc")))
            )
        )
        // MPEG-2 track on OnePlus (0 supported video tracks) -> true!
        assertTrue(
            VideoEngineSelector.hasUnsupportedOnlyVideoTrack(
                listOf(VideoTrackGroupSummary(hasTracks = true, hasAnySupportedTrack = false, sampleMimeTypes = listOf("video/mpeg2")))
            )
        )
    }

    @Test
    fun runtimeFallbackRejectsNetworkErrorsManualPinAndInfiniteLoops() {
        // Network failure MUST NOT trigger LibVLC fallback
        assertNull(
            VideoEngineSelector.decideRuntimeFallback(
                currentEngine = VideoEngineType.EXO,
                attemptedEngines = setOf(VideoEngineType.EXO),
                mode = VideoEngineMode.AUTO,
                supportsVlcFallback = true,
                failureKind = RuntimeFailureKind.NETWORK_OR_SOURCE
            )
        )

        // Unsupported video track / decode error / demux error / stall DO trigger fallback once
        for (kind in listOf(
            RuntimeFailureKind.VIDEO_TRACK_UNSUPPORTED,
            RuntimeFailureKind.VIDEO_DECODE_ERROR,
            RuntimeFailureKind.AUDIO_DECODE_ERROR,
            RuntimeFailureKind.CONTAINER_DEMUX_ERROR,
            RuntimeFailureKind.STALLED_BUFFERING
        )) {
            val fb = VideoEngineSelector.decideRuntimeFallback(
                currentEngine = VideoEngineType.EXO,
                attemptedEngines = setOf(VideoEngineType.EXO),
                mode = VideoEngineMode.AUTO,
                supportsVlcFallback = true,
                failureKind = kind
            )
            assertNotNull("Expected fallback for $kind", fb)
            assertEquals(VideoEngineType.LIBVLC, fb!!.engine)
        }

        // Forward fallback: VIDEO_DECODE_ERROR / VIDEO_TRACK_UNSUPPORTED select VLC_SOFTWARE; STALL selects VLC_AUTO
        val decodeFb = VideoEngineSelector.decideRuntimeFallback(
            currentEngine = VideoEngineType.EXO,
            attemptedEngines = setOf(VideoEngineType.EXO),
            mode = VideoEngineMode.AUTO,
            supportsVlcFallback = true,
            failureKind = RuntimeFailureKind.VIDEO_DECODE_ERROR
        )
        assertNotNull(decodeFb)
        assertEquals(SuccessfulPlaybackRoute.VLC_SOFTWARE, decodeFb!!.route)
        assertTrue(decodeFb.preferSoftwareVideoDecode)

        val stallFb = VideoEngineSelector.decideRuntimeFallback(
            currentEngine = VideoEngineType.EXO,
            attemptedEngines = setOf(VideoEngineType.EXO),
            mode = VideoEngineMode.AUTO,
            supportsVlcFallback = true,
            failureKind = RuntimeFailureKind.STALLED_BUFFERING
        )
        assertNotNull(stallFb)
        assertEquals(SuccessfulPlaybackRoute.VLC_AUTO, stallFb!!.route)
        assertFalse(stallFb.preferSoftwareVideoDecode)

        // Reverse fallback: remembered LIBVLC fails (non-network) when EXO not yet attempted -> try EXO once!
        val reverseFb = VideoEngineSelector.decideRuntimeFallback(
            currentEngine = VideoEngineType.LIBVLC,
            attemptedEngines = setOf(VideoEngineType.LIBVLC),
            mode = VideoEngineMode.AUTO,
            supportsVlcFallback = true,
            failureKind = RuntimeFailureKind.VIDEO_DECODE_ERROR
        )
        assertNotNull(reverseFb)
        assertEquals(VideoEngineType.EXO, reverseFb!!.engine)
        assertEquals(SuccessfulPlaybackRoute.EXO_DEFAULT, reverseFb.route)
        assertEquals(EngineSelectionReason.FALLBACK_VLC_FAILED_TO_EXO, reverseFb.reason)

        // Reverse fallback MUST NOT trigger on network error or manual FORCE_VLC
        assertNull(
            VideoEngineSelector.decideRuntimeFallback(
                currentEngine = VideoEngineType.LIBVLC,
                attemptedEngines = setOf(VideoEngineType.LIBVLC),
                mode = VideoEngineMode.AUTO,
                supportsVlcFallback = true,
                failureKind = RuntimeFailureKind.NETWORK_OR_SOURCE
            )
        )
        assertNull(
            VideoEngineSelector.decideRuntimeFallback(
                currentEngine = VideoEngineType.LIBVLC,
                attemptedEngines = setOf(VideoEngineType.LIBVLC),
                mode = VideoEngineMode.FORCE_VLC,
                supportsVlcFallback = true,
                failureKind = RuntimeFailureKind.VIDEO_DECODE_ERROR
            )
        )

        // Anti-loop: once both EXO and LIBVLC have been attempted, NEVER loop in either direction
        assertNull(
            VideoEngineSelector.decideRuntimeFallback(
                currentEngine = VideoEngineType.EXO,
                attemptedEngines = setOf(VideoEngineType.EXO, VideoEngineType.LIBVLC),
                mode = VideoEngineMode.AUTO,
                supportsVlcFallback = true,
                failureKind = RuntimeFailureKind.VIDEO_DECODE_ERROR
            )
        )
        assertNull(
            VideoEngineSelector.decideRuntimeFallback(
                currentEngine = VideoEngineType.LIBVLC,
                attemptedEngines = setOf(VideoEngineType.EXO, VideoEngineType.LIBVLC),
                mode = VideoEngineMode.AUTO,
                supportsVlcFallback = true,
                failureKind = RuntimeFailureKind.VIDEO_DECODE_ERROR
            )
        )

        // Manual FORCE_EXO disables auto fallback
        assertNull(
            VideoEngineSelector.decideRuntimeFallback(
                currentEngine = VideoEngineType.EXO,
                attemptedEngines = setOf(VideoEngineType.EXO),
                mode = VideoEngineMode.FORCE_EXO,
                supportsVlcFallback = true,
                failureKind = RuntimeFailureKind.VIDEO_DECODE_ERROR
            )
        )
    }

    @Test
    fun stallFallbackDistinguishesDemuxHangFromNetworkErrorOrHealthyBuffering() {
        // Real TV AVI XVID hang (case A: buffer stuck at 0 after decoders ready) -> trigger!
        assertTrue(
            VideoEngineSelector.shouldTriggerStallFallback(
                extension = "avi",
                elapsedSinceOpenMs = 9_000L,
                playbackConfirmed = false,
                isBuffering = true,
                hasNetworkLoadError = false,
                hasStreamMetadataOrDecoder = true,
                bufferAdvanceLastWindowMs = 0L,
                bufferedPositionMs = 0L
            )
        )
        // Real TV AVI XVID hang (case B: fast LAN keeps buffering past 4s, preview frame drawn, still stuck in STATE_BUFFERING) -> trigger!
        assertTrue(
            VideoEngineSelector.shouldTriggerStallFallback(
                extension = "avi",
                elapsedSinceOpenMs = 9_000L,
                playbackConfirmed = false,
                isBuffering = true,
                hasNetworkLoadError = false,
                hasStreamMetadataOrDecoder = true,
                bufferAdvanceLastWindowMs = 4_000L,
                bufferedPositionMs = 18_000L
            )
        )
        // Already confirmed playing (mid-playback rebuffer) -> NEVER trigger
        assertFalse(
            VideoEngineSelector.shouldTriggerStallFallback(
                extension = "avi",
                elapsedSinceOpenMs = 20_000L,
                playbackConfirmed = true,
                isBuffering = true,
                hasNetworkLoadError = false,
                hasStreamMetadataOrDecoder = true,
                bufferAdvanceLastWindowMs = 0L,
                bufferedPositionMs = 12_000L
            )
        )
        // Network load error active -> NEVER trigger
        assertFalse(
            VideoEngineSelector.shouldTriggerStallFallback(
                extension = "avi",
                elapsedSinceOpenMs = 15_000L,
                playbackConfirmed = false,
                isBuffering = true,
                hasNetworkLoadError = true,
                hasStreamMetadataOrDecoder = true,
                bufferAdvanceLastWindowMs = 0L,
                bufferedPositionMs = 0L
            )
        )
        // No headers/decoder received yet (slow connect / dead server) -> NEVER trigger
        assertFalse(
            VideoEngineSelector.shouldTriggerStallFallback(
                extension = "avi",
                elapsedSinceOpenMs = 15_000L,
                playbackConfirmed = false,
                isBuffering = true,
                hasNetworkLoadError = false,
                hasStreamMetadataOrDecoder = false,
                bufferAdvanceLastWindowMs = 0L,
                bufferedPositionMs = 0L
            )
        )
        // Buffer < 4s ahead and actively advancing on slow Wi-Fi -> NEVER trigger
        assertFalse(
            VideoEngineSelector.shouldTriggerStallFallback(
                extension = "mkv",
                elapsedSinceOpenMs = 16_000L,
                playbackConfirmed = false,
                isBuffering = true,
                hasNetworkLoadError = false,
                hasStreamMetadataOrDecoder = true,
                bufferAdvanceLastWindowMs = 1_500L,
                currentPositionMs = 0L,
                bufferedPositionMs = 2_500L
            )
        )
        // Resuming at 30:00 (1,800,000ms) on slow Wi-Fi with only 500ms ahead -> MUST NOT mis-trigger despite absolute buffered > 4s!
        assertFalse(
            VideoEngineSelector.shouldTriggerStallFallback(
                extension = "mkv",
                elapsedSinceOpenMs = 16_000L,
                playbackConfirmed = false,
                isBuffering = true,
                hasNetworkLoadError = false,
                hasStreamMetadataOrDecoder = true,
                bufferAdvanceLastWindowMs = 600L,
                currentPositionMs = 1_800_000L,
                bufferedPositionMs = 1_800_500L
            )
        )
        // Resuming at 30:00 with >= 4s buffered AHEAD yet still stuck in STATE_BUFFERING -> trigger!
        assertTrue(
            VideoEngineSelector.shouldTriggerStallFallback(
                extension = "avi",
                elapsedSinceOpenMs = 9_000L,
                playbackConfirmed = false,
                isBuffering = true,
                hasNetworkLoadError = false,
                hasStreamMetadataOrDecoder = true,
                bufferAdvanceLastWindowMs = 2_000L,
                currentPositionMs = 1_800_000L,
                bufferedPositionMs = 1_805_000L
            )
        )
    }

    @Test
    fun vlcPlaybackConfirmationRequiresEffectiveVideoOutputAndSustainedAdvance() {
        val tracker = VlcPlaybackConfirmationTracker(
            minStableDurationMs = 3_500L,
            minPositionAdvanceMs = 1_500L,
            noPtsFallbackStableMs = 5_000L
        )

        // 1. Audio-only / no video output (vout=0, size=0x0) -> NEVER confirms even after 10s
        assertFalse(tracker.onPlaying(positionMs = 0L, nowWallMs = 1_000L))
        assertFalse(tracker.onProgressTick(positionMs = 8_000L, nowWallMs = 11_000L))
        assertFalse(tracker.isConfirmed)

        // 2. Brief flash + decode error before 3.5s stability window -> NEVER confirms
        tracker.reset()
        tracker.onVideoOutputChanged(voutCount = 1, videoWidth = 1920, videoHeight = 1080)
        assertFalse(tracker.onPlaying(positionMs = 0L, nowWallMs = 1_000L))
        assertFalse(tracker.onProgressTick(positionMs = 2_000L, nowWallMs = 3_000L))
        tracker.onError()
        assertFalse(tracker.onProgressTick(positionMs = 5_000L, nowWallMs = 8_000L))
        assertFalse(tracker.isConfirmed)

        // 3. Frozen single frame while stuck buffering -> NEVER confirms
        tracker.reset()
        tracker.onVideoOutputChanged(voutCount = 1, videoWidth = 720, videoHeight = 576)
        assertFalse(tracker.onPlaying(positionMs = 0L, nowWallMs = 1_000L))
        tracker.onBufferingChanged(buffering = true, nowWallMs = 1_500L)
        assertFalse(tracker.onProgressTick(positionMs = 0L, nowWallMs = 10_000L))
        assertFalse(tracker.isConfirmed)

        // 4. Normal playback: vout>0, playing stably >= 3.5s and position advanced >= 1.5s -> confirms ONCE!
        tracker.reset()
        tracker.onVideoOutputChanged(voutCount = 1, videoWidth = 1920, videoHeight = 1080)
        assertFalse(tracker.onPlaying(positionMs = 10_000L, nowWallMs = 1_000L))
        assertFalse(tracker.onProgressTick(positionMs = 12_000L, nowWallMs = 3_500L)) // only 2.5s stable
        assertTrue(tracker.onProgressTick(positionMs = 13_600L, nowWallMs = 4_600L))  // 3.6s stable & +3.6s pos!
        assertTrue(tracker.isConfirmed)
        assertFalse(tracker.onProgressTick(positionMs = 15_000L, nowWallMs = 6_000L)) // only fires once

        // 5. Raw MPEG-TS with no PTS time (pos stays 0) but vout>0 and unbuffered stable >= 5.0s -> confirms!
        tracker.reset()
        tracker.onVideoOutputChanged(voutCount = 1, videoWidth = 1440, videoHeight = 1080)
        assertFalse(tracker.onPlaying(positionMs = 0L, nowWallMs = 1_000L))
        assertFalse(tracker.onProgressTick(positionMs = 0L, nowWallMs = 5_000L)) // 4s < 5s
        assertTrue(tracker.onProgressTick(positionMs = 0L, nowWallMs = 6_200L))  // 5.2s stable!
    }

    @Test
    fun engineMemoryStoreRemembersInvalidatesOnVersionOrDeviceChangeAndBoundsSize() {
        val backing = mutableMapOf<String, String>()
        var now = 1_000L
        val store = VideoEngineMemoryStore(
            storage = object : KeyValueStorage {
                override fun getString(key: String): String? = backing[key]
                override fun putString(key: String, value: String) { backing[key] = value }
                override fun remove(key: String) { backing.remove(key) }
            },
            maxEntries = 3,
            clockMs = { now }
        )

        val songV1 = MediaFileDto(
            id = 271969,
            filePath = "sharedata/mickey01.avi",
            title = "Mickey 01",
            artist = null, album = null, genre = null, year = null, duration = null,
            sizeBytes = 149_000_000L,
            fileHash = "hash_v1",
            contentVersion = "v1"
        )
        val fpV1 = VideoEngineMemoryStore.buildVersionFingerprint(songV1)
        store.recordSuccess("https://music.maifeipin.com/", 271969, fpV1, tvLikeCaps.deviceFingerprint, SuccessfulPlaybackRoute.VLC_SOFTWARE, "VIDEO_DECODE_ERROR")

        // Exact hit (trailing slash normalized) preserves VLC_SOFTWARE decoding strategy!
        val hit = store.getRemembered("https://music.maifeipin.com", 271969, fpV1, tvLikeCaps.deviceFingerprint)
        assertNotNull(hit)
        assertEquals(VideoEngineType.LIBVLC, hit!!.engineTypeOrNull())
        assertEquals(SuccessfulPlaybackRoute.VLC_SOFTWARE, hit.routeOrNull())
        assertTrue(hit.routeOrNull()!!.preferSoftwareVideoDecode)

        // Different device fingerprint -> invalidated
        assertNull(store.getRemembered("https://music.maifeipin.com", 271969, fpV1, phoneLikeCaps.deviceFingerprint))

        // Re-record and change file version (e.g. remuxed NAS file) -> invalidated
        store.recordSuccess("https://music.maifeipin.com", 271969, fpV1, tvLikeCaps.deviceFingerprint, VideoEngineType.LIBVLC, "STALL")
        val songV2 = songV1.copy(contentVersion = "v2", sizeBytes = 142_000_000L)
        val fpV2 = VideoEngineMemoryStore.buildVersionFingerprint(songV2)
        assertNull(store.getRemembered("https://music.maifeipin.com", 271969, fpV2, tvLikeCaps.deviceFingerprint))

        // Bounded eviction (maxEntries = 3)
        for (id in 1..4) {
            now += 100L
            store.recordSuccess("https://music.maifeipin.com", id, "v1", tvLikeCaps.deviceFingerprint, VideoEngineType.EXO, "OK")
        }
        assertNull(store.getRemembered("https://music.maifeipin.com", 1, "v1", tvLikeCaps.deviceFingerprint))
        assertNotNull(store.getRemembered("https://music.maifeipin.com", 4, "v1", tvLikeCaps.deviceFingerprint))

        // Manual clear
        store.clearForMedia("https://music.maifeipin.com", 4)
        assertNull(store.getRemembered("https://music.maifeipin.com", 4, "v1", tvLikeCaps.deviceFingerprint))
    }

    @Test
    fun capabilitiesEnforceHonestLibVlcBufferingSemantics() {
        assertTrue(VideoEngineCapabilities.EXO_DEFAULT.hasBufferedPosition)
        assertFalse(VideoEngineCapabilities.LIBVLC_DEFAULT.hasBufferedPosition)
    }
}
