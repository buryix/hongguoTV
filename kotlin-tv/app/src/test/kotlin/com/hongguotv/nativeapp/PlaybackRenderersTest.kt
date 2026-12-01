package com.hongguotv.nativeapp

import androidx.media3.exoplayer.DefaultRenderersFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@androidx.media3.common.util.UnstableApi
class PlaybackRenderersTest {
    private data class Decoder(
        val name: String,
        val software: Boolean,
        val supported: Boolean,
        val levelMismatchOnly: Boolean = false,
        val hardwareAccelerated: Boolean = !software,
    )

    private val supportedHardware = Decoder("supported hardware", software = false, supported = true)
    private val unsupportedHardware = Decoder("unsupported hardware", software = false, supported = false)
    private val levelMismatch = unsupportedHardware.copy(name = "HEVC level mismatch", levelMismatchOnly = true)
    private val software = Decoder("software", software = true, supported = false)
    private val unclassified = supportedHardware.copy(name = "unclassified", hardwareAccelerated = false)

    private fun order(vararg candidates: Decoder, tryCompatibleHardware: Boolean = false) =
        orderVideoDecoders(candidates.toList(), Decoder::software, Decoder::hardwareAccelerated, Decoder::supported) {
            tryCompatibleHardware && it.levelMismatchOnly
        }

    @Test fun supportedHardwareRunsFirstWithSoftwareAsInitializationFallback() {
        assertEquals(
            listOf(supportedHardware, unclassified, software),
            order(software, unsupportedHardware, unclassified, supportedHardware),
        )
    }

    @Test fun softwareReplacesUnsupportedHardwareEvenWhenSoftwareReportsALowerLevel() {
        assertEquals(listOf(software), order(unsupportedHardware, levelMismatch, software))
    }

    @Test fun compatibilityModeTriesHardwareForLevelMismatchAndKeepsSoftwareFallback() {
        assertEquals(
            listOf(supportedHardware, levelMismatch, software),
            order(unsupportedHardware, software, levelMismatch, supportedHardware, tryCompatibleHardware = true),
        )
        assertEquals(listOf(software), order(unsupportedHardware, software, tryCompatibleHardware = true))
    }

    @Test fun automaticModeNeverForcesAnUnsupportedHardwareDecoder() {
        assertEquals(emptyList<Decoder>(), order(unsupportedHardware))
        assertEquals(listOf(supportedHardware), order(unsupportedHardware, supportedHardware))
        assertEquals(listOf(levelMismatch), order(levelMismatch, tryCompatibleHardware = true))
    }

    @Test fun noCandidatesRemainEmpty() {
        assertEquals(emptyList<Decoder>(), order())
    }

    @Test fun platformBuildNeverEnablesExtensions() {
        for (sdk in listOf(21, 22, 23, 30, 36)) {
            assertEquals(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF,
                audioExtensionRendererMode(sdk, false))
        }
    }
    @Test fun compatibilityBuildOnlyUsesExtensionsOnAndroid5() {
        for (sdk in listOf(21, 22, 23, 30, 36)) {
            val expected = if (sdk <= 22) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
                else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
            assertEquals(expected, audioExtensionRendererMode(sdk, true))
        }
    }

    @Test fun mstarCompatibilityAppliesOnlyToMstarDecoders() {
        assertTrue(isMstarVideoDecoderName("OMX.MS.HEVC.Decoder"))
        assertTrue(isMstarVideoDecoderName("omx.ms.avc.decoder"))
        assertFalse(isMstarVideoDecoderName("OMX.amlogic.hevc.decoder.awesome2"))
        assertFalse(isMstarVideoDecoderName("OMX.google.hevc.decoder"))

        assertFalse(useMstarAsyncQueueing(26, mstarDecoderPresent = true))
        assertFalse(useMstarAsyncQueueing(26, mstarDecoderPresent = false))
        assertFalse(useMstarAsyncQueueing(22, mstarDecoderPresent = true))

        assertFalse(useLateDecoderInputDrop(mstarDecoderPresent = true))
        assertTrue(useLateDecoderInputDrop(mstarDecoderPresent = false))

        assertFalse(useExtendedAudioBuffer(26, mstarDecoderPresent = true))
        assertFalse(useExtendedAudioBuffer(26, mstarDecoderPresent = false))
        assertTrue(useExtendedAudioBuffer(22, mstarDecoderPresent = false))

        assertTrue(useMstarHoldTransition(26, mstarDecoderPresent = true))
        assertFalse(useMstarHoldTransition(26, mstarDecoderPresent = false))
        assertFalse(useMstarHoldTransition(22, mstarDecoderPresent = true))

        assertEquals(
            androidx.media3.exoplayer.DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_FLUSH to 0,
            mstarCodecReuseDecision(
                "OMX.MS.HEVC.Decoder",
                androidx.media3.exoplayer.DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION,
                0,
                canUseDecoder = true,
                sameMimeAndSize = true,
            ),
        )
        assertEquals(
            androidx.media3.exoplayer.DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION to 0,
            mstarCodecReuseDecision(
                "OMX.MS.HEVC.Decoder",
                androidx.media3.exoplayer.DecoderReuseEvaluation.REUSE_RESULT_NO,
                androidx.media3.exoplayer.DecoderReuseEvaluation.DISCARD_REASON_INITIALIZATION_DATA_CHANGED,
                canUseDecoder = true,
                sameMimeAndSize = true,
            ),
        )
        assertEquals(
            null,
            mstarCodecReuseDecision(
                "OMX.MS.HEVC.Decoder",
                androidx.media3.exoplayer.DecoderReuseEvaluation.REUSE_RESULT_NO,
                androidx.media3.exoplayer.DecoderReuseEvaluation.DISCARD_REASON_VIDEO_RESOLUTION_CHANGED,
                canUseDecoder = true,
                sameMimeAndSize = false,
            ),
        )
        assertEquals(
            null,
            mstarCodecReuseDecision(
                "OMX.amlogic.hevc.decoder.awesome2",
                androidx.media3.exoplayer.DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION,
                0,
                canUseDecoder = true,
                sameMimeAndSize = true,
            ),
        )
    }
}
