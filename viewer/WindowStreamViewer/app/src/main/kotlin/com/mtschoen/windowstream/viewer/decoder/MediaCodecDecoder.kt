package com.mtschoen.windowstream.viewer.decoder

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Choreographer
import android.view.Surface
import com.mtschoen.windowstream.viewer.BuildConfig
import com.mtschoen.windowstream.viewer.observability.Diagnostics
import com.mtschoen.windowstream.viewer.observability.PipelineEvent
import com.mtschoen.windowstream.viewer.transport.EncodedFrame
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

class MediaCodecDecoder(
    private val frameSink: FrameSink,
    private val onKeyframeRequested: suspend () -> Unit,
    private val streamId: Int = 0,
    private val codecName: String? = null,
    private val outputToSurface: Boolean = true,
) {
    @Volatile
    private var codec: MediaCodec? = null
    @Volatile
    private var decodeJob: Job? = null
    @Volatile
    private var stallJob: Job? = null
    private val inputBufferIndexChannel: Channel<Int> = Channel(Channel.UNLIMITED)
    // For stage=present logging - Choreographer.postFrameCallback must run on
    // the main Looper to latch vsync timestamps accurately.
    private val mainHandler: Handler = Handler(Looper.getMainLooper())
    @Volatile
    private var cachedParameterSets: ParameterSets? = null
    @Volatile
    private var width: Int = 0
    @Volatile
    private var height: Int = 0
    @Volatile
    private var isCodecAlive: Boolean = false
    private val hasReportedFailure: AtomicBoolean = AtomicBoolean(false)

    /**
     * True from a successful [start] until [stop] or a fatal codec failure. Callers use it
     * to choose between re-pointing this decoder at a new surface and replacing it.
     */
    val isAlive: Boolean
        get() = isCodecAlive

    fun start(scope: CoroutineScope, frameFlow: Flow<EncodedFrame>, expectedWidth: Int, expectedHeight: Int) {
        width = expectedWidth
        height = expectedHeight
        hasReportedFailure.set(false)
        val surface = if (outputToSurface) frameSink.acquireSurface(expectedWidth, expectedHeight) else null

        val mediaFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, expectedWidth, expectedHeight)
        // Request low-latency decoding and maximum operating rate on Android 11+ (API 30+)
        // so the platform MediaCodec wrapper does not buffer frames internally and cores stay
        // at their maximum clock - the moonlight-android low-latency recipe. KEY_LOW_LATENCY
        // itself is an API 30+ constant, so applyLowLatencyKeyIfSupported skips it below that
        // level rather than tripping Lint's NewApi check now that the portable flavor's
        // minSdk is 29.
        val environmentSettings = DecoderEnvironmentSettings.load(BuildConfig.MEDIACODEC_LOW_LATENCY)
        applyLowLatencyKeyIfSupported(mediaFormat, environmentSettings.lowLatencyMode, Build.VERSION.SDK_INT)
        Log.i("MediaCodecDecoder", "lowLatencyMode=${environmentSettings.lowLatencyMode}")
        // Schedule the decoder as realtime and ask Qualcomm decoders to run
        // at their maximum clock - the moonlight-android low-latency recipe.
        // Short.MAX_VALUE is the documented sentinel for "as fast as possible".
        mediaFormat.setInteger(MediaFormat.KEY_PRIORITY, 0)
        mediaFormat.setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        var selectedCodecName = codecName
        if (selectedCodecName == null) {
            val codecList = android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS)
            for (codecInfo in codecList.codecInfos) {
                if (codecInfo.isEncoder) continue
                if (!codecInfo.supportedTypes.contains(MediaFormat.MIMETYPE_VIDEO_AVC)) continue
                if (codecInfo.name.contains(".low_latency")) {
                    selectedCodecName = codecInfo.name
                    Log.i("MediaCodecDecoder", "Found explicit low_latency codec variant: $selectedCodecName")
                    break
                }
            }
            if (selectedCodecName == null) {
                selectedCodecName = android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS).findDecoderForFormat(mediaFormat)
                if (selectedCodecName != null) {
                    Log.i("MediaCodecDecoder", "findDecoderForFormat selected: $selectedCodecName")
                }
            }
        }

        val newCodec = if (selectedCodecName != null) {
            MediaCodec.createByCodecName(selectedCodecName)
        } else {
            Log.w("MediaCodecDecoder", "Falling back to default AVC decoder")
            MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }
        codec = newCodec
        newCodec.setCallback(object : MediaCodec.Callback() {
            override fun onInputBufferAvailable(mediaCodec: MediaCodec, inputBufferIndex: Int) {
                inputBufferIndexChannel.trySend(inputBufferIndex)
            }
            override fun onOutputBufferAvailable(
                mediaCodec: MediaCodec, outputBufferIndex: Int, bufferInformation: MediaCodec.BufferInfo
            ) {
                // Callbacks arrive on the main looper, where an escaping exception kills the
                // process, so every codec call below is guarded.
                if (!isCodecAlive) return
                val capturedPtsUs: Long = bufferInformation.presentationTimeUs
                if (isFrameCountLogEnabled) {
                    Log.d(
                        "FRAMECOUNT",
                        "stage=dec ptsUs=$capturedPtsUs wallMs=${System.currentTimeMillis()}"
                    )
                }
                val wasReleased: Boolean = runCodecOperation("releaseOutputBuffer") {
                    if (surface != null) {
                        mediaCodec.releaseOutputBuffer(outputBufferIndex, System.nanoTime())
                    } else {
                        mediaCodec.releaseOutputBuffer(outputBufferIndex, false)
                    }
                }
                if (!wasReleased) return
                // Approximate the on-screen present time by hopping to the main looper and
                // posting a Choreographer frame callback; it fires at the next vsync, which
                // is when SurfaceFlinger typically latches our just-queued buffer. Wall ms
                // at fire is a lower-bound estimate of when the frame hit the panel.
                if (isFrameCountLogEnabled) {
                    mainHandler.post {
                        Choreographer.getInstance().postFrameCallback {
                            Log.d(
                                "FRAMECOUNT",
                                "stage=present ptsUs=$capturedPtsUs wallMs=${System.currentTimeMillis()}"
                            )
                        }
                    }
                }
                frameSink.onFrameRendered(capturedPtsUs)
            }
            override fun onError(mediaCodec: MediaCodec, exception: MediaCodec.CodecException) {
                Log.e("MediaCodecDecoder", "onError: ${exception.diagnosticInfo} errorCode=${exception.errorCode} isRecoverable=${exception.isRecoverable} isTransient=${exception.isTransient}")
                isCodecAlive = false
                // Asynchronous codec failures cannot cross the synchronous DecoderStartAttempt
                // boundary, so report them here as defense in depth.
                reportFailureOnce(exception)
            }
            override fun onOutputFormatChanged(mediaCodec: MediaCodec, newFormat: MediaFormat) {
                Log.d("MediaCodecDecoder", "onOutputFormatChanged: $newFormat")
            }
        })
        newCodec.configure(mediaFormat, surface, null, 0)
        newCodec.start()
        isCodecAlive = true

        val stallMonitor = StallMonitor(
            stallThreshold = kotlin.time.Duration.parse("2s"),
            currentTimeMilliseconds = { System.currentTimeMillis() }
        )
        stallJob = scope.launch(Dispatchers.IO) {
            stallMonitor.run { onKeyframeRequested() }
        }

        decodeJob = scope.launch(Dispatchers.IO) {
            frameFlow.collect { encodedFrame ->
                if (isFrameCountLogEnabled) {
                    Log.d(
                        "FRAMECOUNT",
                        "stage=reasm ptsUs=${encodedFrame.presentationTimestampMicroseconds} wallMs=${System.currentTimeMillis()}"
                    )
                }
                val parsedParameterSets: ParameterSets = ParameterSetParser.extract(encodedFrame.payload)
                if (parsedParameterSets.sequenceParameterSet != null && parsedParameterSets.pictureParameterSet != null) {
                    cachedParameterSets = parsedParameterSets
                }
                val bufferIndex: Int = inputBufferIndexChannel.receive()
                if (!isCodecAlive) return@collect
                var acquiredBuffer: ByteBuffer? = null
                val wasAcquired: Boolean = runCodecOperation("getInputBuffer") {
                    acquiredBuffer = newCodec.getInputBuffer(bufferIndex)
                }
                if (!wasAcquired) return@collect
                val inputBuffer: ByteBuffer = acquiredBuffer ?: return@collect
                inputBuffer.clear()
                inputBuffer.put(encodedFrame.payload)
                val wasQueued: Boolean = runCodecOperation("queueInputBuffer") {
                    newCodec.queueInputBuffer(
                        bufferIndex, 0, encodedFrame.payload.size,
                        encodedFrame.presentationTimestampMicroseconds,
                        if (encodedFrame.isIdrFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    )
                }
                if (!wasQueued) return@collect
                stallMonitor.recordFrameRendered()
            }
        }
    }

    fun setOutputSurface(newSurface: Surface) {
        if (!newSurface.isValid) return
        if (!isCodecAlive) return
        codec?.let { liveCodec ->
            try {
                liveCodec.setOutputSurface(newSurface)
            } catch (throwable: Throwable) {
                reportFatalCodecFailure("setOutputSurface", throwable)
            }
        }
    }

    fun stop() {
        isCodecAlive = false
        decodeJob?.cancel()
        decodeJob = null
        stallJob?.cancel()
        stallJob = null
        val dyingCodec: MediaCodec? = codec
        codec = null
        dyingCodec?.let {
            runCatching { it.stop() }
            runCatching { it.release() }
        }
        if (outputToSurface) frameSink.releaseSurface()
    }

    /**
     * Runs one MediaCodec call, turning a dead-codec failure into a false result.
     * MediaCodec.CodecException extends IllegalStateException, so it is caught first.
     */
    private fun runCodecOperation(operation: String, codecCall: () -> Unit): Boolean =
        try {
            codecCall()
            true
        } catch (exception: MediaCodec.CodecException) {
            reportFatalCodecFailure(operation, exception)
            false
        } catch (exception: IllegalStateException) {
            reportFatalCodecFailure(operation, exception)
            false
        }

    private fun reportFatalCodecFailure(operation: String, throwable: Throwable) {
        isCodecAlive = false
        Log.e("MediaCodecDecoder", "codec failure during $operation on stream $streamId", throwable)
        reportFailureOnce(throwable)
    }

    /** One DecoderFailed per decoder: a dead codec fails every pending buffer at once. */
    private fun reportFailureOnce(throwable: Throwable) {
        if (!hasReportedFailure.compareAndSet(false, true)) return
        Diagnostics.report(PipelineEvent.DecoderFailed(sid = streamId, cause = throwable))
    }

    companion object {
        private val isFrameCountLogEnabled = Log.isLoggable("FRAMECOUNT", Log.DEBUG)
    }
}
