using System.Runtime.InteropServices;

namespace LanMirrorClient.Core;

/// <summary>Fixed pool of unmanaged YUV frames shared by decode and UI threads.</summary>
public sealed class FramePool : IDisposable
{
    public const int SlotCount = 4;
    private const int SlotBytes = 16 * 1024 * 1024;
    private readonly IntPtr[] _buffers = new IntPtr[SlotCount];
    private readonly bool[] _inUse = new bool[SlotCount];
    private bool _disposed;

    public int Capacity => SlotBytes;

    public IntPtr Ptr(int slot) => _buffers[slot];

    public int Rent()
    {
        lock (_buffers)
        {
            if (_disposed) return -1;
            for (int i = 0; i < SlotCount; i++)
            {
                if (_inUse[i]) continue;
                if (_buffers[i] == IntPtr.Zero)
                {
                    _buffers[i] = Marshal.AllocHGlobal(SlotBytes);
                }
                _inUse[i] = true;
                return i;
            }
            return -1;
        }
    }

    public void Return(int slot)
    {
        if (slot < 0 || slot >= SlotCount) return;
        lock (_buffers)
        {
            if (!_disposed) _inUse[slot] = false;
        }
    }

    public void Dispose()
    {
        lock (_buffers)
        {
            if (_disposed) return;
            _disposed = true;
            for (int i = 0; i < SlotCount; i++)
            {
                if (_buffers[i] != IntPtr.Zero)
                {
                    Marshal.FreeHGlobal(_buffers[i]);
                    _buffers[i] = IntPtr.Zero;
                }
                _inUse[i] = false;
            }
        }
    }
}

public sealed class YuvFrame
{
    public int Slot;
    public int Width;
    public int Height;
    public long Seq;
    /// <summary>Stopwatch.GetTimestamp() when the WebSocket binary packet arrived.</summary>
    public long RecvTicks;
    /// <summary>Stopwatch.GetTimestamp() when the decoded frame was ready.</summary>
    public long ReadyTicks;
    public double DecodeMs;
}
