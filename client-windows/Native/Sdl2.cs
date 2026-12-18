using System;
using System.Runtime.InteropServices;

namespace LanMirrorClient.Native;

/// <summary>Minimal SDL2 bindings needed for zero-vsync YUV presentation and input.</summary>
internal static unsafe class Sdl2
{
    public const uint SDL_INIT_VIDEO = 0x00000020;
    public const uint SDL_INIT_AUDIO = 0x00000010;
    public const ushort AUDIO_S16LSB = 0x8010;
    public const uint SDL_RENDERER_ACCELERATED = 0x00000002;
    public const int SDL_TEXTUREACCESS_STREAMING = 1;
    public const uint SDL_PIXELFORMAT_IYUV = 0x56555949; // 'IYUV'

    public const uint SDL_QUIT = 0x100;
    public const uint SDL_WINDOWEVENT = 0x200;
    public const uint SDL_MOUSEMOTION = 0x400;
    public const uint SDL_MOUSEBUTTONDOWN = 0x401;
    public const uint SDL_MOUSEBUTTONUP = 0x402;
    public const uint SDL_MOUSEWHEEL = 0x403;
    public const uint SDL_KEYDOWN = 0x300;
    public const uint SDL_KEYUP = 0x301;
    public const uint SDL_TEXTINPUT = 0x303;

    public const byte SDL_WINDOWEVENT_FOCUS_LOST = 13;

    [StructLayout(LayoutKind.Sequential)]
    public struct SDL_Rect
    {
        public int x, y, w, h;
    }

    // SDL_Event is a 56-byte union on 64-bit platforms. We read only the
    // fields we need at their fixed offsets.
    [StructLayout(LayoutKind.Explicit, Size = 56)]
    public struct SDL_Event
    {
        [FieldOffset(0)] public uint type;
        [FieldOffset(12)] public byte windowEvent;
        [FieldOffset(16)] public byte button;
        [FieldOffset(17)] public byte state;
        [FieldOffset(20)] public int x;
        [FieldOffset(24)] public int y;
    }

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int SDL_Init(uint flags);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern IntPtr SDL_CreateWindowFrom(IntPtr data);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern IntPtr SDL_CreateRenderer(IntPtr window, int index, uint flags);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int SDL_RenderSetVSync(IntPtr renderer, int vsync);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern IntPtr SDL_CreateTexture(IntPtr renderer, uint format, int access, int w, int h);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int SDL_UpdateYUVTexture(IntPtr texture, IntPtr rect,
        IntPtr yplane, int ypitch, IntPtr uplane, int upitch, IntPtr vplane, int vpitch);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int SDL_RenderClear(IntPtr renderer);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int SDL_RenderCopy(IntPtr renderer, IntPtr texture, IntPtr srcrect, ref SDL_Rect dstrect);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void SDL_RenderPresent(IntPtr renderer);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void SDL_DestroyTexture(IntPtr texture);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void SDL_DestroyRenderer(IntPtr renderer);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void SDL_DestroyWindow(IntPtr window);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl, EntryPoint = "SDL_PollEvent")]
    public static extern int SDL_PollEventPtr(IntPtr ev);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void SDL_StartTextInput();

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void SDL_StopTextInput();

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int SDL_CaptureMouse(int enabled);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern uint SDL_GetMouseState(IntPtr x, IntPtr y);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int SDL_SetHint(
        [MarshalAs(UnmanagedType.LPUTF8Str)] string name,
        [MarshalAs(UnmanagedType.LPUTF8Str)] string value);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern IntPtr SDL_GetError();

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int SDL_InitSubSystem(uint flags);

    [StructLayout(LayoutKind.Sequential)]
    public struct SDL_AudioSpec
    {
        public int freq;
        public ushort format;
        public byte channels;
        public byte silence;
        public ushort samples;
        public ushort padding;
        public uint size;
        public IntPtr callback;
        public IntPtr userdata;
    }

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern uint SDL_OpenAudioDevice(IntPtr device, int iscapture,
        ref SDL_AudioSpec desired, out SDL_AudioSpec obtained, int allowed_changes);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void SDL_PauseAudioDevice(uint dev, int pause_on);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern int SDL_QueueAudio(uint dev, IntPtr data, uint len);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern uint SDL_GetQueuedAudioSize(uint dev);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void SDL_ClearQueuedAudio(uint dev);

    [DllImport("SDL2.dll", CallingConvention = CallingConvention.Cdecl)]
    public static extern void SDL_CloseAudioDevice(uint dev);
}

internal static class User32
{
    [StructLayout(LayoutKind.Sequential)]
    public struct RECT { public int Left, Top, Right, Bottom; }

    [DllImport("user32.dll")]
    public static extern bool GetClientRect(IntPtr hWnd, out RECT rect);

    [DllImport("user32.dll")]
    public static extern IntPtr SetFocus(IntPtr hWnd);

    [DllImport("user32.dll")]
    public static extern IntPtr SetCapture(IntPtr hWnd);

    [DllImport("user32.dll")]
    public static extern bool ReleaseCapture();

    [DllImport("user32.dll")]
    public static extern short GetAsyncKeyState(int vKey);

    [DllImport("user32.dll")]
    public static extern bool PostMessage(IntPtr hWnd, int msg, IntPtr wParam, IntPtr lParam);

    [DllImport("user32.dll")]
    public static extern bool ShowCursor(bool show);

    [StructLayout(LayoutKind.Sequential)]
    public struct POINT { public int X, Y; }

    [DllImport("user32.dll")]
    public static extern IntPtr GetForegroundWindow();

    [DllImport("user32.dll")]
    public static extern bool GetCursorPos(out POINT p);

    [DllImport("user32.dll")]
    public static extern IntPtr WindowFromPoint(POINT p);

    [DllImport("user32.dll")]
    public static extern bool ScreenToClient(IntPtr hWnd, ref POINT p);

    [DllImport("user32.dll", EntryPoint = "GetWindowLongPtrW")]
    public static extern IntPtr GetWindowLongPtr(IntPtr hWnd, int nIndex);

    [DllImport("user32.dll", EntryPoint = "SetWindowLongPtrW")]
    public static extern IntPtr SetWindowLongPtr(IntPtr hWnd, int nIndex, IntPtr dwNewLong);

    [DllImport("user32.dll")]
    public static extern bool SetWindowPos(IntPtr hWnd, IntPtr hWndInsertAfter,
        int x, int y, int cx, int cy, uint flags);
}
