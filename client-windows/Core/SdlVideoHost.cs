using System.Diagnostics;
using System.Runtime.InteropServices;
using System.Text;
using System.Windows.Forms;
using LanMirrorClient.Native;

namespace LanMirrorClient.Core;

/// <summary>
/// Owns the SDL2 renderer embedded in the WinForms video panel. Rendering and
/// SDL input polling both run on the WinForms UI thread; video packets are
/// decoded on the network thread and only the newest frame is presented.
/// </summary>
public sealed unsafe class SdlVideoHost : IDisposable
{
    private readonly VideoPanel _panel;
    private readonly FramePool _pool;
    private readonly object _frameLock = new();
    private YuvFrame? _latest;
    private bool _presentScheduled;
    private bool _presenting;

    private IntPtr _window;
    private IntPtr _renderer;
    private IntPtr _texture;
    private int _texW, _texH;
    private int _videoW, _videoH;
    private Sdl2.SDL_Rect _dst; // video destination rect in physical panel pixels
    private bool _rectDirty = true;
    private bool _initialized;
    private bool _disposed;

    private System.Windows.Forms.Timer? _pollTimer;
    private bool _polling;
    private bool _touchActive;
    private double _lastNx, _lastNy;
    private long _lastKeyEventTicks;
    private long _suppressUntilTicks;

    /// <summary>True when SDL just handled a key/text event, so WinForms fallbacks stay quiet.</summary>
    public bool RecentlyHandledKey =>
        (Stopwatch.GetTimestamp() - Interlocked.Read(ref _lastKeyEventTicks)) * 1000.0 / Stopwatch.Frequency < 120;

    // Stats for the status bar
    private long _presentedFrames;
    private long _overwritten;
    private long _lastPresentTicks;
    private double _presentMs;
    private double _recvToPresentMs;
    private double _decodeAvgMs;
    private double _recvAvgMs;
    public long PresentedFrames => Interlocked.Read(ref _presentedFrames);
    public long OverwrittenFrames => Interlocked.Read(ref _overwritten);
    public double LastPresentMs => _presentMs;
    public double LastRecvToPresentMs => _recvToPresentMs;
    public double DecodeAvgMs => _decodeAvgMs;
    public double RecvToPresentAvgMs => _recvAvgMs;
    public int VideoWidth => _videoW;
    public int VideoHeight => _videoH;
    public bool HasVideo => _texture != IntPtr.Zero && _videoW > 0;

    // Input callbacks (invoked on UI thread)
    public Action<string, double, double>? OnTouch;
    public Action<string>? OnKeyAction; // back/home/recents/screen_off
    public Action<double, double, double, double, int>? OnSwipe;
    public Action<int>? OnKeycode;
    public Action<string>? OnText;
    public Action? OnToggleFullscreen;
    public Action? OnPaste;

    public SdlVideoHost(VideoPanel panel, FramePool pool)
    {
        _panel = panel;
        _pool = pool;
        _panel.PresentRequested += PresentPending;
    }

    public void Initialize()
    {
        if (_initialized) return;
        if (Sdl2.SDL_Init(Sdl2.SDL_INIT_VIDEO) != 0)
        {
            throw new InvalidOperationException("SDL_Init 失败: " + SdlError());
        }
        CreateWindowAndRenderer();
        Sdl2.SDL_StartTextInput();

        _rectDirty = true;
        _pollTimer = new System.Windows.Forms.Timer { Interval = 8 };
        _pollTimer.Tick += (_, _) => PollEvents();
        _pollTimer.Start();
        _initialized = true;
    }

    private void CreateWindowAndRenderer()
    {
        _window = Sdl2.SDL_CreateWindowFrom(_panel.Handle);
        if (_window == IntPtr.Zero)
        {
            throw new InvalidOperationException("SDL_CreateWindowFrom 失败: " + SdlError());
        }
        // Prefer Direct3D 11 (Windows default accelerated backend, supports
        // the DXGI flip path), linear scaling for crisp phone text, and no
        // vsync blocking. Fall back to SDL's automatic renderer choice.
        Sdl2.SDL_SetHint("SDL_RENDER_VSYNC", "0");
        Sdl2.SDL_SetHint("SDL_RENDER_SCALE_QUALITY", "1");
        Sdl2.SDL_SetHint("SDL_RENDER_DRIVER", "direct3d11");
        _renderer = Sdl2.SDL_CreateRenderer(_window, -1, Sdl2.SDL_RENDERER_ACCELERATED);
        if (_renderer == IntPtr.Zero)
        {
            Sdl2.SDL_SetHint("SDL_RENDER_DRIVER", "");
            _renderer = Sdl2.SDL_CreateRenderer(_window, -1, Sdl2.SDL_RENDERER_ACCELERATED);
        }
        if (_renderer == IntPtr.Zero)
        {
            _renderer = Sdl2.SDL_CreateRenderer(_window, -1, 0);
        }
        if (_renderer == IntPtr.Zero)
        {
            throw new InvalidOperationException("SDL_CreateRenderer 失败: " + SdlError());
        }
        Sdl2.SDL_RenderSetVSync(_renderer, 0);
        Sdl2.SDL_RenderClear(_renderer);
        Sdl2.SDL_RenderPresent(_renderer);
        _texture = IntPtr.Zero;
        _texW = 0;
        _texH = 0;
        _rectDirty = true;
    }

    /// <summary>
    /// Recreate the SDL window/renderer after the host panel got a new native
    /// handle (DPI change, parent style change). Keeps decoding, drops only the
    /// last texture, which the next frame restores.
    /// </summary>
    public void Rebind()
    {
        if (!_initialized || _disposed || !_panel.IsHandleCreated) return;
        try
        {
            ClearPending();
            if (_texture != IntPtr.Zero) { Sdl2.SDL_DestroyTexture(_texture); _texture = IntPtr.Zero; }
            if (_renderer != IntPtr.Zero) { Sdl2.SDL_DestroyRenderer(_renderer); _renderer = IntPtr.Zero; }
            if (_window != IntPtr.Zero) { Sdl2.SDL_DestroyWindow(_window); _window = IntPtr.Zero; }
            CreateWindowAndRenderer();
            NotifyViewportChanged();
        }
        catch
        {
            // Rendering will recover on the next frame / resize.
        }
    }

    private static string SdlError()
    {
        try { return Marshal.PtrToStringUTF8(Sdl2.SDL_GetError()) ?? ""; } catch { return ""; }
    }

    // ------------------------------------------------------------------
    // Frame handoff (thread-safe SubmitFrame; UI-thread present)
    // ------------------------------------------------------------------

    public void SubmitFrame(YuvFrame frame)
    {
        int oldSlot = -1;
        bool schedule = false;
        lock (_frameLock)
        {
            if (_disposed) { oldSlot = frame.Slot; }
            else
            {
                if (_latest != null)
                {
                    oldSlot = _latest.Slot;
                    Interlocked.Increment(ref _overwritten);
                }
                _latest = frame;
                if (!_presentScheduled && !_presenting)
                {
                    _presentScheduled = true;
                    schedule = true;
                }
            }
        }
        if (oldSlot >= 0) _pool.Return(oldSlot);
        if (!schedule) return;
        if (!_panel.RequestPresent())
        {
            // Window handle is gone (closing) or message queue unavailable.
            bool retry = false;
            lock (_frameLock)
            {
                if (_latest == frame)
                {
                    _latest = null;
                    retry = true;
                }
                _presentScheduled = false;
            }
            if (retry) _pool.Return(frame.Slot);
        }
    }

    public void ClearPending()
    {
        int slot = -1;
        lock (_frameLock)
        {
            if (_latest != null)
            {
                slot = _latest.Slot;
                _latest = null;
            }
        }
        if (slot >= 0) _pool.Return(slot);
    }

    /// <summary>
    /// Drop the last texture when a session ends so a new connection shows the
    /// overlay instead of a stale frozen frame. Must be called on the UI thread.
    /// </summary>
    public void ClearVideo()
    {
        ClearPending();
        if (_texture != IntPtr.Zero)
        {
            try { Sdl2.SDL_DestroyTexture(_texture); } catch { }
            _texture = IntPtr.Zero;
        }
        _texW = 0; _texH = 0;
        _videoW = 0; _videoH = 0;
        _rectDirty = true;
        _presentedFrames = 0;
        Interlocked.Exchange(ref _overwritten, 0);
        _presentMs = 0; _recvToPresentMs = 0; _decodeAvgMs = 0; _recvAvgMs = 0;
        if (_initialized && !_disposed && _renderer != IntPtr.Zero)
        {
            try
            {
                Sdl2.SDL_RenderClear(_renderer);
                Sdl2.SDL_RenderPresent(_renderer);
            }
            catch { }
        }
    }

    public void PresentPending()
    {
        if (!_initialized || _disposed) return;
        YuvFrame? frame;
        lock (_frameLock)
        {
            _presentScheduled = false;
            frame = _latest;
            _latest = null;
            if (frame != null) _presenting = true;
        }
        if (frame == null) return;
        try
        {
            PresentFrame(frame);
        }
        finally
        {
            _pool.Return(frame.Slot);
            bool again = false;
            lock (_frameLock)
            {
                _presenting = false;
                if (_latest != null && !_presentScheduled)
                {
                    _presentScheduled = true;
                    again = true;
                }
            }
            if (again) _panel.RequestPresent();
        }
    }

    private void PresentFrame(YuvFrame frame)
    {
        if (!_initialized || _disposed || _renderer == IntPtr.Zero) return;
        if (frame.Width <= 0 || frame.Height <= 0) return;
        if (_texture == IntPtr.Zero || _texW != frame.Width || _texH != frame.Height)
        {
            if (_texture != IntPtr.Zero) Sdl2.SDL_DestroyTexture(_texture);
            _texture = Sdl2.SDL_CreateTexture(_renderer, Sdl2.SDL_PIXELFORMAT_IYUV,
                Sdl2.SDL_TEXTUREACCESS_STREAMING, frame.Width, frame.Height);
            _texW = frame.Width;
            _texH = frame.Height;
            if (_texture == IntPtr.Zero)
            {
                _texW = 0; _texH = 0;
                return;
            }
        }
        int newW = frame.Width, newH = frame.Height;
        bool sizeChanged = newW != _videoW || newH != _videoH;
        _videoW = newW;
        _videoH = newH;

        IntPtr ptr = _pool.Ptr(frame.Slot);
        long ySize = (long)newW * newH;
        long cSize = (long)(newW / 2) * (newH / 2);
        IntPtr yPlane = ptr;
        IntPtr uPlane = IntPtr.Add(ptr, (int)ySize);
        IntPtr vPlane = IntPtr.Add(uPlane, (int)cSize);

        if (_rectDirty || sizeChanged) UpdateDstRect();
        long t0 = Stopwatch.GetTimestamp();
        Sdl2.SDL_UpdateYUVTexture(_texture, IntPtr.Zero, yPlane, newW, uPlane, newW / 2, vPlane, newW / 2);
        Sdl2.SDL_RenderClear(_renderer);
        var dst = _dst;
        Sdl2.SDL_RenderCopy(_renderer, _texture, IntPtr.Zero, ref dst);
        Sdl2.SDL_RenderPresent(_renderer);
        long t1 = Stopwatch.GetTimestamp();
        _presentMs = (t1 - t0) * 1000.0 / Stopwatch.Frequency;
        _recvToPresentMs = (t1 - frame.RecvTicks) * 1000.0 / Stopwatch.Frequency;
        _decodeAvgMs = _decodeAvgMs <= 0 ? frame.DecodeMs : _decodeAvgMs * 0.85 + frame.DecodeMs * 0.15;
        _recvAvgMs = _recvAvgMs <= 0 ? _recvToPresentMs : _recvAvgMs * 0.85 + _recvToPresentMs * 0.15;
        _lastPresentTicks = t1;
        Interlocked.Increment(ref _presentedFrames);

        if (sizeChanged)
        {
            try { OnVideoSizeChanged?.Invoke(newW, newH); } catch { }
        }
    }

    /// <summary>Raised on the UI thread after a frame with new dimensions is first presented.</summary>
    public Action<int, int>? OnVideoSizeChanged;

    private void UpdateDstRect()
    {
        int cw = _panel.ClientSize.Width;
        int ch = _panel.ClientSize.Height;
        if (User32.GetClientRect(_panel.Handle, out var rc) && rc.Right > rc.Left && rc.Bottom > rc.Top)
        {
            cw = rc.Right - rc.Left;
            ch = rc.Bottom - rc.Top;
        }
        _dst = FitRect(cw, ch, _videoW, _videoH);
        _rectDirty = false;
    }

    /// <summary>
    /// Recompute the letterboxed destination and repaint the last decoded
    /// texture without waiting for a new frame. Called from panel resize /
    /// DPI changes and fullscreen transitions.
    /// </summary>
    public void NotifyViewportChanged()
    {
        if (!_initialized || _disposed) return;
        _rectDirty = true;
        if (_texture == IntPtr.Zero || _videoW <= 0 || _videoH <= 0) return;
        UpdateDstRect();
        Sdl2.SDL_RenderClear(_renderer);
        var dst = _dst;
        Sdl2.SDL_RenderCopy(_renderer, _texture, IntPtr.Zero, ref dst);
        Sdl2.SDL_RenderPresent(_renderer);
    }

    private static Sdl2.SDL_Rect FitRect(int cw, int ch, int vw, int vh)
    {
        if (cw <= 0 || ch <= 0 || vw <= 0 || vh <= 0)
            return new Sdl2.SDL_Rect { x = 0, y = 0, w = 0, h = 0 };
        double s = Math.Min(cw / (double)vw, ch / (double)vh);
        int dw = Math.Max(1, (int)Math.Round(vw * s));
        int dh = Math.Max(1, (int)Math.Round(vh * s));
        return new Sdl2.SDL_Rect { x = (cw - dw) / 2, y = (ch - dh) / 2, w = dw, h = dh };
    }

    // ------------------------------------------------------------------
    // SDL input pump (UI thread)
    // ------------------------------------------------------------------

    public void PollEvents()
    {
        if (!_initialized || _disposed || _polling) return;
        _polling = true;
        try
        {
            byte* ev = stackalloc byte[56];
            while (Sdl2.SDL_PollEventPtr((IntPtr)ev) != 0)
            {
                uint type = *(uint*)ev;
                switch (type)
                {
                    case Sdl2.SDL_MOUSEBUTTONDOWN:
                        HandleButtonDown(ev[16], *(int*)(ev + 20), *(int*)(ev + 24));
                        break;
                    case Sdl2.SDL_MOUSEBUTTONUP:
                        HandleButtonUp(ev[16], *(int*)(ev + 20), *(int*)(ev + 24));
                        break;
                    case Sdl2.SDL_MOUSEMOTION:
                        if (_touchActive) SendMove(*(int*)(ev + 20), *(int*)(ev + 24));
                        break;
                    case Sdl2.SDL_MOUSEWHEEL:
                    {
                        int wy = *(int*)(ev + 20);
                        uint direction = *(uint*)(ev + 24);
                        if (direction == 1) wy = -wy; // SDL_MOUSEWHEEL_FLIPPED
                        HandleWheel(wy);
                        break;
                    }
                    case Sdl2.SDL_WINDOWEVENT:
                        if (ev[12] == Sdl2.SDL_WINDOWEVENT_FOCUS_LOST && _touchActive)
                        {
                            FinishTouch(_lastNx, _lastNy);
                        }
                        break;
                    case Sdl2.SDL_KEYDOWN:
                        HandleKeyDown(ev);
                        break;
                    case Sdl2.SDL_TEXTINPUT:
                        HandleTextInput(ev);
                        break;
                }
            }
            if (_touchActive)
            {
                // Safety: if the button was released somewhere we never saw an up event,
                // finish the gesture instead of leaving the phone finger stuck down.
                bool released = (Sdl2.SDL_GetMouseState(IntPtr.Zero, IntPtr.Zero) & 1u) == 0;
                if (!released)
                {
                    try { released = (User32.GetAsyncKeyState(0x01) & 0x8000) == 0; } catch { }
                }
                if (released) FinishTouch(_lastNx, _lastNy);
            }
        }
        finally
        {
            _polling = false;
        }
    }

    // SDL key symbols (SDL_Keycode)
    private const int SDLK_F11 = 1073741892;
    private const int SDLK_UP = 1073741906;
    private const int SDLK_DOWN = 1073741905;
    private const int SDLK_RIGHT = 1073741903;
    private const int SDLK_LEFT = 1073741904;
    private const int SDLK_HOME = 1073741898;
    private const int SDLK_END = 1073741901;
    private const int SDLK_PAGEUP = 1073741899;
    private const int SDLK_PAGEDOWN = 1073741902;
    private const int SDLK_INSERT = 1073741897;

    private static int MapSdlKey(int sym)
    {
        switch (sym)
        {
            case 13: return 66;   // Enter
            case 8: return 67;    // Backspace
            case 127: return 112; // Delete
            case 9: return 61;    // Tab
            case 27: return 111;  // Escape
            case SDLK_UP: return 19;
            case SDLK_DOWN: return 20;
            case SDLK_LEFT: return 21;
            case SDLK_RIGHT: return 22;
            case SDLK_HOME: return 122;
            case SDLK_END: return 123;
            case SDLK_PAGEUP: return 92;
            case SDLK_PAGEDOWN: return 93;
            case SDLK_INSERT: return 124;
            default: return -1;
        }
    }

    private void HandleKeyDown(byte* ev)
    {
        byte repeat = ev[13];
        int sym = *(int*)(ev + 20);
        ushort mod = *(ushort*)(ev + 24);
        Interlocked.Exchange(ref _lastKeyEventTicks, Stopwatch.GetTimestamp());
        if (sym == SDLK_F11)
        {
            if (repeat == 0) OnToggleFullscreen?.Invoke();
            return;
        }
        if ((mod & 0x00C0) != 0 && (sym == 'v' || sym == 'V'))
        {
            if (repeat == 0) OnPaste?.Invoke();
            return;
        }
        int kc = MapSdlKey(sym);
        if (kc >= 0) OnKeycode?.Invoke(kc);
    }

    private void HandleTextInput(byte* ev)
    {
        Interlocked.Exchange(ref _lastKeyEventTicks, Stopwatch.GetTimestamp());
        int len = 0;
        while (len < 32 && ev[12 + len] != 0) len++;
        if (len == 0) return;
        string text = Encoding.UTF8.GetString(ev + 12, len);
        bool hasPrintable = false;
        foreach (char ch in text)
        {
            if (ch >= 0x20 && ch != 0x7f) { hasPrintable = true; break; }
        }
        if (hasPrintable) OnText?.Invoke(text);
    }

    /// <summary>
    /// Ignore SDL mouse events for a short window after a WinForms button was
    /// clicked, so dock clicks never leak into a phone tap.
    /// </summary>
    public void SuppressInput(int ms)
    {
        long until = Stopwatch.GetTimestamp() + (long)(Stopwatch.Frequency * (ms / 1000.0));
        Interlocked.Exchange(ref _suppressUntilTicks, until);
    }

    private bool InputSuppressed => Stopwatch.GetTimestamp() < Interlocked.Read(ref _suppressUntilTicks);

    /// <summary>True when the OS cursor is physically inside this panel's client area.</summary>
    private bool PointerOverPanel()
    {
        try
        {
            if (!User32.GetCursorPos(out var pt)) return true;
            if (!User32.ScreenToClient(_panel.Handle, ref pt)) return true;
            return pt.X >= 0 && pt.Y >= 0 && pt.X < _panel.ClientSize.Width && pt.Y < _panel.ClientSize.Height;
        }
        catch
        {
            return true;
        }
    }

    private bool InsideVideo(int x, int y)
    {
        return _dst.w > 0 && _dst.h > 0 && x >= _dst.x && x < _dst.x + _dst.w && y >= _dst.y && y < _dst.y + _dst.h;
    }

    private void RawNorm(int x, int y, out double nx, out double ny)
    {
        nx = (x - _dst.x) / (double)_dst.w;
        ny = (y - _dst.y) / (double)_dst.h;
        if (nx < -8) nx = -8; else if (nx > 8) nx = 8;
        if (ny < -8) ny = -8; else if (ny > 8) ny = 8;
    }

    private void HandleButtonDown(byte button, int x, int y)
    {
        if (InputSuppressed) return;
        if (!PointerOverPanel()) return;
        if (!HasVideo) return;
        try { User32.SetFocus(_panel.Handle); } catch { }
        if (!_touchActive)
        {
            if (button == 1) // left: touch
            {
                if (_touchActive) FinishTouch(_lastNx, _lastNy);
                if (!InsideVideo(x, y) || _dst.w <= 0) return;
                double nx = (x - _dst.x) / (double)_dst.w;
                double ny = (y - _dst.y) / (double)_dst.h;
                _touchActive = true;
                _lastNx = nx; _lastNy = ny;
                Sdl2.SDL_CaptureMouse(1);
                try { User32.SetCapture(_panel.Handle); } catch { }
                OnTouch?.Invoke("down", nx, ny);
            }
            else if (button == 3 && InsideVideo(x, y)) // right: back
            {
                OnKeyAction?.Invoke("back");
            }
            else if (button == 2 && InsideVideo(x, y)) // middle: home
            {
                OnKeyAction?.Invoke("home");
            }
        }
    }

    private void HandleButtonUp(byte button, int x, int y)
    {
        if (button == 1 && _touchActive)
        {
            RawNorm(x, y, out double nx, out double ny);
            FinishTouch(nx, ny);
        }
    }

    private void SendMove(int x, int y)
    {
        RawNorm(x, y, out double nx, out double ny);
        if (Math.Abs(nx - _lastNx) < 0.0001 && Math.Abs(ny - _lastNy) < 0.0001) return;
        _lastNx = nx; _lastNy = ny;
        OnTouch?.Invoke("move", nx, ny);
    }

    private void FinishTouch(double nx, double ny)
    {
        _touchActive = false;
        Sdl2.SDL_CaptureMouse(0);
        try { User32.ReleaseCapture(); } catch { }
        _lastNx = nx; _lastNy = ny;
        OnTouch?.Invoke("up", nx, ny);
    }

    private void HandleWheel(int dir)
    {
        if (dir == 0 || !HasVideo) return;
        int steps = Math.Min(Math.Abs(dir), 3);
        double span = 0.10 * steps;
        if (dir > 0)
        {
            // Wheel up -> finger swipes down -> content scrolls up.
            OnSwipe?.Invoke(0.5, 0.42, 0.5, 0.42 + span, 90);
        }
        else
        {
            OnSwipe?.Invoke(0.5, 0.58, 0.5, 0.58 - span, 90);
        }
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try { _panel.PresentRequested -= PresentPending; } catch { }
        try { _pollTimer?.Stop(); _pollTimer?.Dispose(); } catch { }
        ClearPending();
        try { Sdl2.SDL_CaptureMouse(0); Sdl2.SDL_StopTextInput(); } catch { }
        if (_texture != IntPtr.Zero) { Sdl2.SDL_DestroyTexture(_texture); _texture = IntPtr.Zero; }
        if (_renderer != IntPtr.Zero) { Sdl2.SDL_DestroyRenderer(_renderer); _renderer = IntPtr.Zero; }
        if (_window != IntPtr.Zero) { Sdl2.SDL_DestroyWindow(_window); _window = IntPtr.Zero; }
    }
}
