#if WINDOWS
using System.Diagnostics.CodeAnalysis;
using System.Globalization;
using FFmpeg.AutoGen;
using Silk.NET.Core.Native;
using Silk.NET.Direct3D11;
using WindowStream.Core.Capture.Windows;
using ID3D11Device = FFmpeg.AutoGen.ID3D11Device;
using ID3D11DeviceContext = FFmpeg.AutoGen.ID3D11DeviceContext;

namespace WindowStream.Core.Encode;

/// <summary>
/// Builds the native FFmpeg pieces behind <see cref="FFmpegNvencEncoder"/>: codec settings, the
/// D3D11VA hardware device context, the NV12 hardware frames pool, and the final codec open.
/// The native allocation and initialization failures handled below release their own allocations
/// before throwing; the caller releases the references of the steps that already succeeded.
/// </summary>
[ExcludeFromCodeCoverage(Justification = "Native FFmpeg calls; exercised by Phase 12 integration tests.")]
static unsafe class NvencCodecContextBuilder
{
    public static void ApplyCodecSettings(AVCodecContext* context, EncoderOptions options)
    {
        context->width = options.WidthPixels;
        context->height = options.HeightPixels;
        // Microsecond-granularity time_base lets us pass the capture's wall-relative ptsUs
        // straight through as packet->pts, so the [FRAMECOUNT] join key is identical at
        // stage=convert (server), stage=enc (server), and stage=dec/present (viewer).
        context->time_base = new AVRational { num = 1, den = 1_000_000 };
        context->framerate = new AVRational { num = options.FramesPerSecond, den = 1 };
        context->pix_fmt = AVPixelFormat.AV_PIX_FMT_D3D11;
        context->sw_pix_fmt = AVPixelFormat.AV_PIX_FMT_NV12;
        context->bit_rate = options.BitrateBitsPerSecond;
        context->gop_size = options.GroupOfPicturesLength;
        context->max_b_frames = 0;

        ffmpeg.av_opt_set(context->priv_data, "preset", "p1", 0);
        var environmentSettings = EncoderEnvironmentSettings.Load(
            Environment.GetEnvironmentVariable);
        // Tune is read from env so the operator can A/B test ll vs ull without rebuilding.
        // Default = ull (ultra-low-latency). Measured improvement vs ll on Unity 4K → GXR:
        // server cap stdev 101ms → 9ms, viewer reasm p99 577ms → 40ms, cap→dec max 185ms → 96ms.
        // Mechanism: ull disables enough prediction/rate-control machinery that every frame
        // encodes in a similar fixed time, so NVENC stops back-pressuring the WGC capture
        // pump and the entire pipeline runs at smooth ~28ms intervals. Set
        // WINDOWSTREAM_NVENC_TUNE=ll to fall back if visual quality regresses on a source.
        ffmpeg.av_opt_set(context->priv_data, "tune", environmentSettings.Tune, 0);
        ffmpeg.av_opt_set(context->priv_data, "zerolatency", "1", 0);
        ffmpeg.av_opt_set(context->priv_data, "rc", "cbr", 0);
        // Cap NVENC's input surface queue to its minimum. With the default
        // (~4 surfaces), discrete-event capture (typing) shows 3 frames
        // permanently buffered inside the encoder — measured 751ms cap->enc
        // median lag at 250ms event spacing, perfectly matching the user-felt
        // "4-5 keypresses behind" symptom. Set WINDOWSTREAM_NVENC_SURFACES to
        // compare a deeper queue without rebuilding the server.
        ffmpeg.av_opt_set(
            context->priv_data,
            "surfaces",
            environmentSettings.SurfaceCount.ToString(CultureInfo.InvariantCulture),
            0);
        Console.Error.WriteLine(
            $"[FFmpegNvencEncoder] tune={environmentSettings.Tune} surfaces={environmentSettings.SurfaceCount} " +
            $"gop={options.GroupOfPicturesLength} fps={options.FramesPerSecond}");
    }

    /// <summary>
    /// Build the AVHWDeviceContext (D3D11VA) wrapping the shared D3D11 device.
    /// </summary>
    public static AVBufferRef* CreateHardwareDeviceContext(Direct3D11DeviceManager sharedDeviceManager)
    {
        var nativeDevicePointer = sharedDeviceManager.NativeDevicePointer;
        var nativeContextPointer = sharedDeviceManager.NativeContextPointer;
        var deviceContextReference = ffmpeg.av_hwdevice_ctx_alloc(AVHWDeviceType.AV_HWDEVICE_TYPE_D3D11VA);
        if (deviceContextReference == null)
        {
            throw new EncoderException("av_hwdevice_ctx_alloc(D3D11VA) returned null.");
        }
        var deviceContext = (AVHWDeviceContext*)deviceContextReference->data;
        // d3d11* keeps the Direct3D 11 domain spelling; ReSharper's digit rule would force d3D11.
        // ReSharper disable once InconsistentNaming
        var d3d11DeviceContext = (AVD3D11VADeviceContext*)deviceContext->hwctx;
        d3d11DeviceContext->device = (ID3D11Device*)(void*)nativeDevicePointer;
        d3d11DeviceContext->device_context = (ID3D11DeviceContext*)(void*)nativeContextPointer;
        // Increment refcount on the device + context so FFmpeg's eventual release doesn't underflow our ownership.
        // FFmpeg calls Release() on these in av_hwdevice_ctx_free; we want our Direct3D11DeviceManager to retain the
        // canonical reference, so we AddRef here.
        ((IUnknown*)d3d11DeviceContext->device)->AddRef();
        ((IUnknown*)d3d11DeviceContext->device_context)->AddRef();

        var hwDeviceInitResult = ffmpeg.av_hwdevice_ctx_init(deviceContextReference);
        if (hwDeviceInitResult < 0)
        {
            ffmpeg.av_buffer_unref(&deviceContextReference);
            throw new EncoderException("av_hwdevice_ctx_init failed.", hwDeviceInitResult);
        }
        return deviceContextReference;
    }

    /// <summary>
    /// Build the AVHWFramesContext holding the NV12 texture pool the capture converter draws from.
    /// </summary>
    public static AVBufferRef* CreateHardwareFramesContext(
        AVBufferRef* deviceContextReference,
        EncoderOptions options)
    {
        var framesContextReference = ffmpeg.av_hwframe_ctx_alloc(deviceContextReference);
        if (framesContextReference == null)
        {
            throw new EncoderException("av_hwframe_ctx_alloc returned null.");
        }
        var framesContext = (AVHWFramesContext*)framesContextReference->data;
        framesContext->format = AVPixelFormat.AV_PIX_FMT_D3D11;
        framesContext->sw_format = AVPixelFormat.AV_PIX_FMT_NV12;
        framesContext->width = options.WidthPixels;
        framesContext->height = options.HeightPixels;
        framesContext->initial_pool_size = 4;

        // For NVENC encoding the pool textures must carry D3D11_BIND_RENDER_TARGET (0x20).
        // The default D3D11VA BindFlags (D3D11_BIND_DECODER | D3D11_BIND_SHADER_RESOURCE)
        // cause E_INVALIDARG on av_hwframe_ctx_init because NVENC's driver rejects decode-only
        // bind flags for encode surfaces. D3D11_BIND_SHADER_RESOURCE is included so the same
        // texture can also be used as an input view in the video-processor path if needed.
        // ReSharper disable once InconsistentNaming
        var d3d11FramesContext = (AVD3D11VAFramesContext*)framesContext->hwctx;
        d3d11FramesContext->BindFlags = (uint)(BindFlag.RenderTarget | BindFlag.ShaderResource);

        var hwFramesInitResult = ffmpeg.av_hwframe_ctx_init(framesContextReference);
        if (hwFramesInitResult < 0)
        {
            ffmpeg.av_buffer_unref(&framesContextReference);
            throw new EncoderException("av_hwframe_ctx_init failed.", hwFramesInitResult);
        }
        return framesContextReference;
    }

    public static void AttachFramesContextAndOpen(
        AVCodecContext* context,
        AVCodec* codec,
        AVBufferRef* framesContextReference)
    {
        context->hw_frames_ctx = ffmpeg.av_buffer_ref(framesContextReference);
        if (context->hw_frames_ctx == null)
        {
            throw new EncoderException("av_buffer_ref(hw_frames_ctx) returned null.");
        }

        var openResult = ffmpeg.avcodec_open2(context, codec, null);
        if (openResult < 0)
        {
            throw new EncoderException("avcodec_open2 failed.", openResult);
        }
    }
}
#endif
