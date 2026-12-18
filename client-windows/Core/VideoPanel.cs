using LanMirrorClient.Native;

namespace LanMirrorClient.Core;

/// <summary>
/// Win32 window hosted by SDL. Frames decoded on the network thread wake the
/// UI thread with a single lightweight PostMessage (no BeginInvoke delegate /
/// async callback allocation per frame), so the newest frame is always the one
/// presented next. GDI painting is suppressed because SDL owns every pixel.
/// </summary>
public sealed class VideoPanel : Panel
{
    private const int WM_PRESENT = 0x8000 + 0x221; // WM_APP private message
    private const int WM_ERASEBKGND = 0x0014;
    public event Action? PresentRequested;

    public VideoPanel()
    {
        SetStyle(ControlStyles.Opaque | ControlStyles.UserPaint |
                 ControlStyles.AllPaintingInWmPaint, true);
        TabStop = false;
    }

    public bool RequestPresent()
    {
        if (!IsHandleCreated || IsDisposed) return false;
        return User32.PostMessage(Handle, WM_PRESENT, IntPtr.Zero, IntPtr.Zero);
    }

    protected override void OnPaintBackground(PaintEventArgs e)
    {
        // SDL/D3D owns the surface; never let WinForms erase it with GDI.
    }

    protected override void OnPaint(PaintEventArgs e)
    {
    }

    protected override void WndProc(ref Message m)
    {
        if (m.Msg == WM_PRESENT)
        {
            PresentRequested?.Invoke();
            return;
        }
        if (m.Msg == WM_ERASEBKGND)
        {
            m.Result = (IntPtr)1;
            return;
        }
        base.WndProc(ref m);
    }
}
