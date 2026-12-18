using System.Runtime.InteropServices;
using FFmpeg.AutoGen;

namespace LanMirrorClient.Core;

/// <summary>
/// AAC (ADTS-free, raw access units + AudioSpecificConfig extradata) decoder that
/// always outputs interleaved S16 stereo at 48 kHz, ready for SDL audio queues.
/// </summary>
public sealed unsafe class AudioDecoder : IDisposable
{
    public const int OutRate = 48000;
    public const int OutChannels = 2;
    public const int OutBytesPerSample = 2;

    private AVCodecContext* _ctx;
    private AVPacket* _pkt;
    private AVFrame* _frame;
    private SwrContext* _swr;
    private int _swrRate;
    private AVSampleFormat _swrFmt = AVSampleFormat.AV_SAMPLE_FMT_NONE;
    private int _swrChannels;
    private byte* _pcm;
    private int _pcmCapacity;
    private bool _disposed;

    public bool IsConfigured => _ctx != null;
    public string LastError { get; private set; } = "";
    public int SampleRate => _ctx != null ? _ctx->sample_rate : 0;

    public AudioDecoder()
    {
        VideoDecoder.InitLibrary();
        _pkt = ffmpeg.av_packet_alloc();
        _frame = ffmpeg.av_frame_alloc();
    }

    /// <summary>Open (or reopen) the decoder using the phone's AudioSpecificConfig.</summary>
    public bool Configure(byte[]? csd)
    {
        LastError = "";
        CloseContext();
        AVCodec* codec = ffmpeg.avcodec_find_decoder(AVCodecID.AV_CODEC_ID_AAC);
        if (codec == null)
        {
            LastError = "FFmpeg 缺少 AAC 解码器";
            return false;
        }
        AVCodecContext* ctx = ffmpeg.avcodec_alloc_context3(codec);
        if (ctx == null)
        {
            LastError = "avcodec_alloc_context3(audio) 失败";
            return false;
        }
        if (csd != null && csd.Length > 0 && csd.Length <= 256)
        {
            ctx->extradata = (byte*)ffmpeg.av_mallocz((ulong)(csd.Length + ffmpeg.AV_INPUT_BUFFER_PADDING_SIZE));
            if (ctx->extradata == null)
            {
                ffmpeg.avcodec_free_context(&ctx);
                LastError = "音频 extradata 分配失败";
                return false;
            }
            Marshal.Copy(csd, 0, (IntPtr)ctx->extradata, csd.Length);
            ctx->extradata_size = csd.Length;
        }
        ctx->thread_count = 1;
        ctx->pkt_timebase = new AVRational { num = 1, den = 1_000_000 };
        int ret = ffmpeg.avcodec_open2(ctx, codec, null);
        if (ret < 0)
        {
            ffmpeg.avcodec_free_context(&ctx);
            LastError = "avcodec_open2(audio) 失败 (" + ret + ")";
            return false;
        }
        _ctx = ctx;
        return true;
    }

    /// <summary>
    /// Decode one raw AAC access unit. The decoded PCM is valid until the next call.
    /// Returns false when nothing could be decoded.
    /// </summary>
    public bool Decode(byte[] data, int offset, int count, out IntPtr pcm, out int pcmBytes)
    {
        pcm = IntPtr.Zero;
        pcmBytes = 0;
        if (_ctx == null || data == null || count <= 0) return false;
        if (ffmpeg.av_new_packet(_pkt, count) < 0) return false;
        fixed (byte* src = &data[offset])
        {
            Buffer.MemoryCopy(src, _pkt->data, count, count);
        }
        _pkt->pts = _pkt->dts = ffmpeg.AV_NOPTS_VALUE;

        int sendRet = ffmpeg.avcodec_send_packet(_ctx, _pkt);
        ffmpeg.av_packet_unref(_pkt);
        if (sendRet < 0 && sendRet != ffmpeg.AVERROR(ffmpeg.EAGAIN)) return false;

        int total = 0;
        while (true)
        {
            int rr = ffmpeg.avcodec_receive_frame(_ctx, _frame);
            if (rr < 0) break;
            total += ConvertFrame(total);
            ffmpeg.av_frame_unref(_frame);
        }
        if (total <= 0) return false;
        pcm = (IntPtr)_pcm;
        pcmBytes = total;
        return true;
    }

    private int ConvertFrame(int writeOffset)
    {
        if (_frame->extended_data == null) return 0;
        int inRate = _frame->sample_rate > 0 ? _frame->sample_rate : OutRate;
        var inFmt = (AVSampleFormat)_frame->format;
        int inChannels = _frame->ch_layout.nb_channels > 0 ? _frame->ch_layout.nb_channels : 2;

        if (_swr == null || _swrRate != inRate || _swrFmt != inFmt || _swrChannels != inChannels)
        {
            if (_swr != null)
            {
                SwrContext* old = _swr;
                ffmpeg.swr_free(&old);
                _swr = null;
            }
            AVChannelLayout outLayout;
            ffmpeg.av_channel_layout_default(&outLayout, OutChannels);
            AVChannelLayout inLayout;
            ffmpeg.av_channel_layout_default(&inLayout, inChannels);
            SwrContext* swr = null;
            int ret = ffmpeg.swr_alloc_set_opts2(&swr, &outLayout, AVSampleFormat.AV_SAMPLE_FMT_S16, OutRate,
                &inLayout, inFmt, inRate, 0, null);
            if (ret < 0 || swr == null)
            {
                LastError = "swr_alloc_set_opts2 失败 (" + ret + ")";
                return 0;
            }
            if (ffmpeg.swr_init(swr) < 0)
            {
                ffmpeg.swr_free(&swr);
                LastError = "swr_init 失败";
                return 0;
            }
            _swr = swr;
            _swrRate = inRate;
            _swrFmt = inFmt;
            _swrChannels = inChannels;
        }

        int outSamples = ffmpeg.swr_get_out_samples(_swr, _frame->nb_samples);
        if (outSamples <= 0) return 0;
        int needBytes = outSamples * OutChannels * OutBytesPerSample;
        EnsureCapacity(writeOffset + needBytes);
        if (_pcm == null) return 0;

        byte* dst = _pcm + writeOffset;
        int got = ffmpeg.swr_convert(_swr, &dst, outSamples, _frame->extended_data, _frame->nb_samples);
        if (got <= 0) return 0;
        return got * OutChannels * OutBytesPerSample;
    }

    private void EnsureCapacity(int bytes)
    {
        if (_pcm != null && _pcmCapacity >= bytes) return;
        int size = Math.Max(bytes, 32 * 1024);
        byte* fresh = (byte*)ffmpeg.av_mallocz((ulong)(size + 64));
        if (fresh == null) return;
        if (_pcm != null) ffmpeg.av_free(_pcm);
        _pcm = fresh;
        _pcmCapacity = size;
    }

    /// <summary>Drop decoder state but keep the current config for the next frame.</summary>
    public void FlushBuffers()
    {
        if (_ctx != null)
        {
            try { ffmpeg.avcodec_flush_buffers(_ctx); } catch { }
        }
    }

    private void CloseContext()
    {
        if (_swr != null)
        {
            SwrContext* s = _swr;
            ffmpeg.swr_free(&s);
            _swr = null;
        }
        _swrRate = 0;
        _swrFmt = AVSampleFormat.AV_SAMPLE_FMT_NONE;
        _swrChannels = 0;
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
        if (_pcm != null)
        {
            ffmpeg.av_free(_pcm);
            _pcm = null;
            _pcmCapacity = 0;
        }
        if (_pkt != null) { AVPacket* p = _pkt; ffmpeg.av_packet_free(&p); _pkt = null; }
        if (_frame != null) { AVFrame* f = _frame; ffmpeg.av_frame_free(&f); _frame = null; }
    }
}