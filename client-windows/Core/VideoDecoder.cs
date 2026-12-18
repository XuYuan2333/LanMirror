using System.Runtime.InteropServices;
using FFmpeg.AutoGen;

namespace LanMirrorClient.Core;

/// <summary>
/// Thin FFmpeg software decoder for Annex-B H.264/H.265 frames from the phone.
/// Single-threaded decode keeps frame delay at zero; output is always planar I420.
/// </summary>
public sealed unsafe class VideoDecoder : IDisposable
{
    private AVCodecContext* _ctx;
    private AVPacket* _pkt;
    private AVFrame* _frame;
    private SwsContext* _sws;
    private AVPixelFormat _swsSrcFmt = AVPixelFormat.AV_PIX_FMT_NONE;
    private int _swsW, _swsH;
    private bool _disposed;
    private static bool _ffmpegInit;

    public string CodecName { get; private set; } = "";
    public int Width { get; private set; }
    public int Height { get; private set; }
    public string LastError { get; private set; } = "";
    public bool IsConfigured => _ctx != null;

    public static void InitLibrary()
    {
        if (_ffmpegInit) return;
        _ffmpegInit = true;
        ffmpeg.RootPath = AppContext.BaseDirectory;
        ffmpeg.av_log_set_level(-8); // AV_LOG_QUIET: keep console/log clean
    }

    public VideoDecoder()
    {
        InitLibrary();
        _pkt = ffmpeg.av_packet_alloc();
        _frame = ffmpeg.av_frame_alloc();
    }

    public bool Configure(string codecName, int widthHint, int heightHint)
    {
        LastError = "";
        AVCodecID id;
        string lower = (codecName ?? "").ToLowerInvariant();
        if (lower == "hevc" || lower == "h265") id = AVCodecID.AV_CODEC_ID_HEVC;
        else if (lower == "av1") id = AVCodecID.AV_CODEC_ID_AV1;
        else id = AVCodecID.AV_CODEC_ID_H264;

        AVCodec* codec = ffmpeg.avcodec_find_decoder(id);
        if (codec == null)
        {
            LastError = "FFmpeg 缺少 " + lower + " 解码器";
            return false;
        }
        CloseContext();
        AVCodecContext* ctx = ffmpeg.avcodec_alloc_context3(codec);
        if (ctx == null)
        {
            LastError = "avcodec_alloc_context3 失败";
            return false;
        }
        ctx->thread_count = 1; // no frame-threading latency
        ctx->thread_type = 0;
        ctx->flags |= ffmpeg.AV_CODEC_FLAG_LOW_DELAY;
        ctx->pkt_timebase = new AVRational { num = 1, den = 1_000_000 };
        int ret = ffmpeg.avcodec_open2(ctx, codec, null);
        if (ret < 0)
        {
            ffmpeg.avcodec_free_context(&ctx);
            LastError = "avcodec_open2 失败 (" + ret + ")";
            return false;
        }
        _ctx = ctx;
        CodecName = lower;
        Width = 0;
        Height = 0;
        return true;
    }

    /// <summary>
    /// Decode one Annex-B access unit. Returns true when at least one frame was
    /// written to dstBuffer (planar YUV420P, tightly packed: Y then U then V).
    /// </summary>
    public bool Decode(byte[] data, int offset, int count, long ptsUs, bool keyframe,
        IntPtr dstBuffer, int dstCapacity, out int outW, out int outH)
    {
        outW = 0;
        outH = 0;
        if (_ctx == null || data == null || count <= 0) return false;
        if (ffmpeg.av_new_packet(_pkt, count) < 0)
        {
            LastError = "av_new_packet 失败";
            return false;
        }
        fixed (byte* src = &data[offset])
        {
            Buffer.MemoryCopy(src, _pkt->data, count, count);
        }
        _pkt->pts = ptsUs;
        _pkt->dts = ptsUs;
        _pkt->flags = keyframe ? ffmpeg.AV_PKT_FLAG_KEY : 0;

        int sendRet = ffmpeg.avcodec_send_packet(_ctx, _pkt);
        ffmpeg.av_packet_unref(_pkt);
        if (sendRet < 0 && sendRet != ffmpeg.AVERROR(ffmpeg.EAGAIN))
        {
            // Corrupt or undecodable packet: keep going, next keyframe recovers.
            return false;
        }

        bool got = false;
        while (true)
        {
            int rr = ffmpeg.avcodec_receive_frame(_ctx, _frame);
            if (rr < 0) break;
            int w = _frame->width;
            int h = _frame->height;
            if (w > 0 && h > 0 && (w & 1) == 0 && (h & 1) == 0)
            {
                long need = (long)w * h * 3 / 2;
                if (need <= dstCapacity)
                {
                    if (CopyPlanar(dstBuffer, w, h)) { got = true; outW = w; outH = h; }
                }
                else
                {
                    LastError = "帧尺寸超出缓冲区: " + w + "x" + h;
                }
            }
            ffmpeg.av_frame_unref(_frame);
        }
        if (got)
        {
            Width = outW;
            Height = outH;
        }
        return got;
    }

    private bool CopyPlanar(IntPtr dst, int w, int h)
    {
        int fmtInt = _frame->format;
        AVPixelFormat fmt = (AVPixelFormat)fmtInt;
        int ySize = w * h;
        int cSize = (w / 2) * (h / 2);
        byte* d = (byte*)dst;

        if (fmt == AVPixelFormat.AV_PIX_FMT_YUV420P || fmt == AVPixelFormat.AV_PIX_FMT_YUVJ420P)
        {
            byte* ySrc = _frame->data[0];
            byte* uSrc = _frame->data[1];
            byte* vSrc = _frame->data[2];
            int yPitch = _frame->linesize[0];
            int uPitch = _frame->linesize[1];
            int vPitch = _frame->linesize[2];
            int rowY = w;
            int rowC = w / 2;
            if (yPitch == rowY && uPitch == rowC && vPitch == rowC)
            {
                Buffer.MemoryCopy(ySrc, d, ySize, ySize);
                Buffer.MemoryCopy(uSrc, d + ySize, cSize, cSize);
                Buffer.MemoryCopy(vSrc, d + ySize + cSize, cSize, cSize);
            }
            else
            {
                for (int y = 0; y < h; y++)
                    Buffer.MemoryCopy(ySrc + (long)y * yPitch, d + (long)y * rowY, rowY, rowY);
                int cw = w / 2, ch = h / 2;
                for (int y = 0; y < ch; y++)
                {
                    Buffer.MemoryCopy(uSrc + (long)y * uPitch, d + ySize + (long)y * cw, cw, cw);
                    Buffer.MemoryCopy(vSrc + (long)y * vPitch, d + ySize + cSize + (long)y * cw, cw, cw);
                }
            }
            return true;
        }

        if (_sws == null || _swsSrcFmt != fmt || _swsW != w || _swsH != h)
        {
            if (_sws != null) { SwsContext* old = _sws; ffmpeg.sws_freeContext(old); _sws = null; }
            _sws = ffmpeg.sws_getContext(w, h, fmt, w, h, AVPixelFormat.AV_PIX_FMT_YUV420P,
                2 /* SWS_BILINEAR */, null, null, null);
            _swsSrcFmt = fmt; _swsW = w; _swsH = h;
        }
        if (_sws == null) return false;

        byte*[] srcData = new byte*[4];
        int[] srcStride = new int[4];
        for (int i = 0; i < 4; i++)
        {
            srcData[i] = _frame->data[(uint)i];
            srcStride[i] = unchecked((int)_frame->linesize[(uint)i]);
        }
        byte*[] dstData = new byte*[4];
        int[] dstStride = new int[4];
        dstData[0] = d;
        dstData[1] = d + ySize;
        dstData[2] = d + ySize + cSize;
        dstData[3] = null;
        dstStride[0] = w;
        dstStride[1] = w / 2;
        dstStride[2] = w / 2;
        dstStride[3] = 0;
        ffmpeg.sws_scale(_sws, srcData, srcStride, 0, h, dstData, dstStride);
        return true;
    }

    private void CloseContext()
    {
        if (_ctx != null)
        {
            AVCodecContext* c = _ctx;
            ffmpeg.avcodec_free_context(&c);
            _ctx = null;
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        CloseContext();
        if (_sws != null)
        {
            SwsContext* s = _sws;
            ffmpeg.sws_freeContext(s);
            _sws = null;
        }
        if (_pkt != null) { AVPacket* p = _pkt; ffmpeg.av_packet_free(&p); _pkt = null; }
        if (_frame != null) { AVFrame* f = _frame; ffmpeg.av_frame_free(&f); _frame = null; }
    }
}
