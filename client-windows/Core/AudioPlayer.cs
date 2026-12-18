using LanMirrorClient.Native;

namespace LanMirrorClient.Core;

/// <summary>
/// Low-latency SDL2 audio output running in queue mode. The decoder pushes
/// interleaved S16 48 kHz stereo PCM straight into the device; if the queue
/// grows past ~260 ms (lagging behind video after a hiccup) it is flushed so
/// playback always restarts near "now" instead of drifting behind.
/// </summary>
public sealed class AudioPlayer : IDisposable
{
    private const int BytesPerSecond = AudioDecoder.OutRate * AudioDecoder.OutChannels * AudioDecoder.OutBytesPerSample;
    private const int MaxQueuedBytes = BytesPerSecond * 260 / 1000;   // resync above 260 ms

    private uint _device;
    private bool _muted;
    private bool _disposed;
    private long _bytesQueued;
    private long _underruns;

    public bool IsOpen => _device != 0;
    public bool Muted
    {
        get => _muted;
        set
        {
            if (_muted == value) return;
            _muted = value;
            if (_device != 0)
            {
                try
                {
                    Sdl2.SDL_PauseAudioDevice(_device, value ? 1 : 0);
                    if (value) Sdl2.SDL_ClearQueuedAudio(_device);
                }
                catch { }
            }
        }
    }

    public string LastError { get; private set; } = "";
    public long BytesQueued => Interlocked.Read(ref _bytesQueued);
    public long ResyncCount => Interlocked.Read(ref _underruns);

    public void Open()
    {
        if (_device != 0 || _disposed) return;
        try
        {
            if (Sdl2.SDL_Init(Sdl2.SDL_INIT_AUDIO) != 0)
            {
                LastError = "SDL 音频子系统初始化失败";
                return;
            }
            var want = new Sdl2.SDL_AudioSpec
            {
                freq = AudioDecoder.OutRate,
                format = Sdl2.AUDIO_S16LSB,
                channels = (byte)AudioDecoder.OutChannels,
                samples = 1024, // ~21 ms hardware buffer
                callback = IntPtr.Zero,
                userdata = IntPtr.Zero
            };
            _device = Sdl2.SDL_OpenAudioDevice(IntPtr.Zero, 0, ref want, out _, 0);
            if (_device == 0)
            {
                LastError = "无法打开音频输出设备";
                return;
            }
            Sdl2.SDL_PauseAudioDevice(_device, _muted ? 1 : 0);
        }
        catch (Exception ex)
        {
            LastError = ex.Message;
        }
    }

    /// <summary>Queue PCM produced by <see cref="AudioDecoder"/> (thread-safe).</summary>
    public void Enqueue(IntPtr pcm, int bytes)
    {
        if (_device == 0 || _muted || bytes <= 0 || pcm == IntPtr.Zero) return;
        try
        {
            uint deviceQueued = Sdl2.SDL_GetQueuedAudioSize(_device);
            if (deviceQueued > MaxQueuedBytes)
            {
                // Playback fell too far behind: drop the backlog and jump to live audio.
                Sdl2.SDL_ClearQueuedAudio(_device);
                Interlocked.Increment(ref _underruns);
            }
            int ret = Sdl2.SDL_QueueAudio(_device, pcm, (uint)bytes);
            if (ret == 0)
                Interlocked.Add(ref _bytesQueued, bytes);
        }
        catch { }
    }

    public void Clear()
    {
        if (_device == 0) return;
        try { Sdl2.SDL_ClearQueuedAudio(_device); } catch { }
        Interlocked.Exchange(ref _bytesQueued, 0);
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        if (_device != 0)
        {
            try
            {
                Sdl2.SDL_ClearQueuedAudio(_device);
                Sdl2.SDL_CloseAudioDevice(_device);
            }
            catch { }
            _device = 0;
        }
    }
}