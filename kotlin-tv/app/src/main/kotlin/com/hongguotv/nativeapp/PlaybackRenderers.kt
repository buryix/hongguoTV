// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.os.Build
import android.os.Handler
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DecoderReuseEvaluation
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.DefaultAudioTrackBufferSizeProvider
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.mediacodec.MediaCodecInfo
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.video.MediaCodecVideoRenderer
import androidx.media3.exoplayer.video.VideoRendererEventListener

internal fun isMstarVideoDecoderName(name: String): Boolean =
    name.startsWith("OMX.MS.", ignoreCase = true)

internal fun useMstarAsyncQueueing(sdk: Int, mstarDecoderPresent: Boolean): Boolean = false

internal fun useLateDecoderInputDrop(mstarDecoderPresent: Boolean): Boolean =
    !mstarDecoderPresent

internal fun useExtendedAudioBuffer(sdk: Int, mstarDecoderPresent: Boolean): Boolean =
    sdk <= 22

internal fun useMstarHoldTransition(sdk: Int, mstarDecoderPresent: Boolean): Boolean =
    sdk >= 24 && mstarDecoderPresent

@UnstableApi
internal fun mstarCodecReuseDecision(
    codecName: String,
    evalResult: Int,
    discardReasons: Int,
    canUseDecoder: Boolean,
    sameMimeAndSize: Boolean,
): Pair<Int, Int>? {
    if (!isMstarVideoDecoderName(codecName) || !canUseDecoder) return null
    return when {
        evalResult == DecoderReuseEvaluation.REUSE_RESULT_YES_WITHOUT_RECONFIGURATION ->
            DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_FLUSH to 0
        evalResult == DecoderReuseEvaluation.REUSE_RESULT_NO &&
            discardReasons == DecoderReuseEvaluation.DISCARD_REASON_INITIALIZATION_DATA_CHANGED &&
            sameMimeAndSize ->
            DecoderReuseEvaluation.REUSE_RESULT_YES_WITH_RECONFIGURATION to 0
        else -> null
    }
}

@Volatile
private var cachedMstarVideoDecoder: Boolean? = null

@UnstableApi
internal fun hasMstarVideoDecoder(): Boolean =
    cachedMstarVideoDecoder ?: runCatching {
        MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_H265, false, false).any {
            isMstarVideoDecoderName(it.name)
        } || MediaCodecSelector.DEFAULT.getDecoderInfos(MimeTypes.VIDEO_H264, false, false).any {
            isMstarVideoDecoderName(it.name)
        }
    }.getOrDefault(false).also { cachedMstarVideoDecoder = it }

@UnstableApi
internal fun playbackRenderers(
    context: Context,
    diagnostics: PlaybackDiagnostics? = null,
    videoDecoderMode: () -> VideoDecoderMode,
): DefaultRenderersFactory =
    PlaybackRenderers(context, diagnostics, videoDecoderMode)
        .setEnableDecoderFallback(true)
        .setExtensionRendererMode(
            audioExtensionRendererMode(Build.VERSION.SDK_INT, BuildConfig.LEGACY_AUDIO)
        )
        .apply {
            if (useMstarAsyncQueueing(Build.VERSION.SDK_INT, hasMstarVideoDecoder())) {
                forceEnableMediaCodecAsynchronousQueueing()
            }
        }

internal fun <T> orderVideoDecoders(
    candidates: List<T>,
    softwareOnly: (T) -> Boolean,
    hardwareAccelerated: (T) -> Boolean,
    supportsFormat: (T) -> Boolean,
    supportsCompatibleHardware: (T) -> Boolean = { false },
): List<T> {
    val (software, others) = candidates.partition(softwareOnly)
    val (supported, unsupported) = others.partition(supportsFormat)
    val preferred = supported.sortedByDescending(hardwareAccelerated)
    // Lack of a software decoder is not permission to feed an unsupported format to a driver.
    return preferred + unsupported.filter(supportsCompatibleHardware) + software
}

// Some HEVC streams declare a higher level than their coded dimensions and frame rate need.
@UnstableApi
internal fun supportsHevcWithoutLevel(codec: MediaCodecInfo, format: Format): Boolean =
    codec.hardwareAccelerated && format.sampleMimeType == MimeTypes.VIDEO_H265 &&
        format.width > 0 && format.height > 0 && codec.isFormatFunctionallySupported(format) &&
        codec.isVideoSizeAndRateSupportedV21(format.width, format.height, format.frameRate.toDouble())

@UnstableApi
private class PlaybackVideoRenderer(
    builder: MediaCodecVideoRenderer.Builder,
    private val diagnostics: PlaybackDiagnostics?,
    private val videoDecoderMode: () -> VideoDecoderMode,
) : MediaCodecVideoRenderer(builder) {
    private var initializedMode: VideoDecoderMode? = null
    override fun getDecoderInfos(
        mediaCodecSelector: MediaCodecSelector,
        format: Format,
        requiresSecureDecoder: Boolean,
    ): List<MediaCodecInfo> {
        val candidates = videoDecoderCandidates(
            super.getDecoderInfos(mediaCodecSelector, format, requiresSecureDecoder),
            format, videoDecoderMode(),
        )
        android.util.Log.i("HGPlayback", "videoCandidates mode=${videoDecoderMode()} mime=${format.sampleMimeType} " +
            "codecs=${format.codecs} size=${format.width}x${format.height} decoders=${candidates.joinToString { it.name }}")
        return candidates
    }

    override fun canReuseCodec(
        codecInfo: MediaCodecInfo,
        oldFormat: Format,
        newFormat: Format,
    ): DecoderReuseEvaluation {
        val mode = videoDecoderMode()
        val canUseDecoder = supportsSoftwareFormat(codecInfo, newFormat) ||
            (mode != VideoDecoderMode.SOFTWARE_ONLY && (codecInfo.isFormatSupported(newFormat) ||
                (mode == VideoDecoderMode.COMPATIBLE_HARDWARE && supportsHevcWithoutLevel(codecInfo, newFormat))))
        if (!canUseDecoder || initializedMode != null && initializedMode != mode) {
            return DecoderReuseEvaluation(
                codecInfo.name,
                oldFormat,
                newFormat,
                DecoderReuseEvaluation.REUSE_RESULT_NO,
                DecoderReuseEvaluation.DISCARD_REASON_APP_OVERRIDE,
            )
        }
        val eval = super.canReuseCodec(codecInfo, oldFormat, newFormat)
        val sameMimeAndSize = oldFormat.sampleMimeType == newFormat.sampleMimeType &&
            oldFormat.width == newFormat.width &&
            oldFormat.height == newFormat.height
        mstarCodecReuseDecision(
            codecInfo.name,
            eval.result,
            eval.discardReasons,
            canUseDecoder,
            sameMimeAndSize,
        )?.let { (result, discardReasons) ->
            return DecoderReuseEvaluation(
                codecInfo.name,
                oldFormat,
                newFormat,
                result,
                discardReasons,
            )
        }
        return eval
    }

    override fun onCodecInitialized(
        name: String,
        configuration: MediaCodecAdapter.Configuration,
        initializedTimestampMs: Long,
        initializationDurationMs: Long,
    ) {
        super.onCodecInitialized(name, configuration, initializedTimestampMs, initializationDurationMs)
        initializedMode = videoDecoderMode()
        diagnostics?.videoDecoder = configuration.codecInfo.let {
            ActiveVideoDecoder(name, it.hardwareAccelerated, it.softwareOnly)
        }
    }

    override fun onCodecReleased(name: String) {
        initializedMode = null
        diagnostics?.videoDecoder = null
        super.onCodecReleased(name)
    }
}

@UnstableApi
internal fun audioExtensionRendererMode(sdk: Int, legacyAudio: Boolean): Int =
    if (legacyAudio && sdk <= 22) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER
    else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF

@UnstableApi
private class PlaybackRenderers(
    context: Context,
    private val diagnostics: PlaybackDiagnostics?,
    private val videoDecoderMode: () -> VideoDecoderMode,
) : DefaultRenderersFactory(context) {
    override fun buildVideoRenderers(
        context: Context,
        extensionRendererMode: Int,
        mediaCodecSelector: MediaCodecSelector,
        enableDecoderFallback: Boolean,
        eventHandler: Handler,
        eventListener: VideoRendererEventListener,
        allowedVideoJoiningTimeMs: Long,
        out: ArrayList<Renderer>,
    ) {
        // Media3 uses this selector for both track capabilities and codec initialization.
        val videoSelector = MediaCodecSelector { mimeType, secure, tunneling ->
            val candidates = mediaCodecSelector.getDecoderInfos(mimeType, secure, tunneling)
            if (videoDecoderMode() == VideoDecoderMode.SOFTWARE_ONLY) candidates.filter { it.softwareOnly } else candidates
        }
        // The only bundled extension is the Android 5 audio renderer.
        val builder = MediaCodecVideoRenderer.Builder(context)
            .setCodecAdapterFactory(codecAdapterFactory)
            .setMediaCodecSelector(videoSelector)
            .setEnableDecoderFallback(enableDecoderFallback)
            .setAllowedJoiningTimeMs(allowedVideoJoiningTimeMs)
            .setEventHandler(eventHandler)
            .setEventListener(eventListener)
            .setMaxDroppedFramesToNotify(MAX_DROPPED_VIDEO_FRAME_COUNT_TO_NOTIFY)
        if (useLateDecoderInputDrop(hasMstarVideoDecoder())) {
            // Shed disposable frames before codec work when video falls behind audio.
            builder.experimentalSetLateThresholdToDropDecoderInputUs(50_000)
        }
        out += PlaybackVideoRenderer(
            builder,
            diagnostics,
            videoDecoderMode,
        )
    }

    /** Keep PCM available to AudioFlinger through brief playback-thread stalls on Android 5 and MStar TVs. */
    override fun buildAudioSink(
        context: Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink? {
        if (!useExtendedAudioBuffer(Build.VERSION.SDK_INT, hasMstarVideoDecoder())) {
            return super.buildAudioSink(context, enableFloatOutput, enableAudioTrackPlaybackParams)
        }
        return DefaultAudioSink.Builder(context)
            .setEnableFloatOutput(enableFloatOutput)
            .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
            .setAudioTrackBufferSizeProvider(
                DefaultAudioTrackBufferSizeProvider.Builder().setMinPcmBufferDurationUs(650_000).build()
            )
            .build()
    }
}
