using System.Drawing.Drawing2D;
using System.Drawing.Text;
using System.Windows.Forms;

namespace LanMirrorClient.UI;

internal class RoundedPanel : Panel
{
    private int _radius = 14;
    private Color _fillColor = Theme.Panel;
    private Color _borderColor = Theme.Border;
    private int _borderWidth = 1;

    public int CornerRadius
    {
        get => _radius;
        set { if (_radius != value) { _radius = value; UpdateRegion(); Invalidate(); } }
    }

    public Color FillColor
    {
        get => _fillColor;
        set { if (_fillColor != value) { _fillColor = value; BackColor = value; Invalidate(); } }
    }

    public Color BorderColor
    {
        get => _borderColor;
        set { if (_borderColor != value) { _borderColor = value; Invalidate(); } }
    }

    public int BorderWidth
    {
        get => _borderWidth;
        set { if (_borderWidth != value) { _borderWidth = value; Invalidate(); } }
    }

    public RoundedPanel()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                 ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = _fillColor;
    }

    protected override void OnResize(EventArgs eventargs)
    {
        base.OnResize(eventargs);
        UpdateRegion();
    }

    private void UpdateRegion()
    {
        Region? old = Region;
        if (_radius <= 0 || Width <= 0 || Height <= 0)
        {
            Region = null;
        }
        else
        {
            using var path = Theme.RoundRect(new RectangleF(0, 0, Width, Height), _radius);
            Region = new Region(path);
        }
        old?.Dispose();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        Graphics g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        var full = new RectangleF(0, 0, Width, Height);
        using (var path = Theme.RoundRect(full, _radius))
        using (var brush = new SolidBrush(_fillColor))
            g.FillPath(brush, path);

        if (_borderWidth > 0)
        {
            float bw = _borderWidth;
            var borderRect = new RectangleF(bw / 2f, bw / 2f, Math.Max(1, Width - bw), Math.Max(1, Height - bw));
            using var path = Theme.RoundRect(borderRect, Math.Max(0, _radius - bw / 2f));
            using var pen = new Pen(_borderColor, bw);
            g.DrawPath(pen, path);
        }
        base.OnPaint(e);
    }
}

internal enum PillButtonVariant
{
    Primary,
    Secondary,
    Danger
}

internal sealed class PillButton : Control
{
    private readonly Font _font = Theme.MakeFont(9f, FontStyle.Bold);
    private bool _hover;
    private bool _pressed;
    private PillButtonVariant _variant = PillButtonVariant.Secondary;

    public PillButtonVariant Variant
    {
        get => _variant;
        set { if (_variant != value) { _variant = value; Invalidate(); } }
    }

    public Color SurfaceColor { get; set; } = Theme.Bg;

    public PillButton()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                 ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = SurfaceColor;
        TabStop = false;
        Cursor = Cursors.Hand;
        Height = 38;
    }

    protected override void OnMouseEnter(EventArgs e)
    {
        base.OnMouseEnter(e);
        _hover = true;
        Invalidate();
    }

    protected override void OnMouseLeave(EventArgs e)
    {
        base.OnMouseLeave(e);
        _hover = false;
        _pressed = false;
        Invalidate();
    }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        base.OnMouseDown(e);
        if (e.Button == MouseButtons.Left)
        {
            _pressed = true;
            Invalidate();
        }
    }

    protected override void OnMouseUp(MouseEventArgs e)
    {
        base.OnMouseUp(e);
        bool click = _pressed && e.Button == MouseButtons.Left && ClientRectangle.Contains(e.Location);
        _pressed = false;
        Invalidate();
        if (click && Enabled) OnClick(EventArgs.Empty);
    }

    protected override void OnEnabledChanged(EventArgs e)
    {
        base.OnEnabledChanged(e);
        Invalidate();
    }

    protected override void OnTextChanged(EventArgs e)
    {
        base.OnTextChanged(e);
        Invalidate();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        Graphics g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        BackColor = SurfaceColor;
        var rect = new RectangleF(0.5f, 0.5f, Width - 1f, Height - 1f);
        Color fill, fg, border = Color.Transparent;
        switch (_variant)
        {
            case PillButtonVariant.Primary:
                fill = _pressed ? Theme.AccentPressed : (_hover ? Theme.AccentHover : Theme.Accent);
                fg = Theme.AccentInk;
                break;
            case PillButtonVariant.Danger:
                fill = _pressed ? Theme.DangerPressed : (_hover ? Theme.DangerHover : Theme.DangerPanel);
                fg = Theme.Danger;
                border = Theme.DangerBorder;
                break;
            default:
                fill = _pressed ? Theme.PanelPressed : (_hover ? Theme.PanelHover : Theme.Panel);
                fg = Theme.Text;
                border = Theme.Border;
                break;
        }
        if (!Enabled)
        {
            fill = Color.FromArgb(45, fill);
            fg = Theme.Muted;
        }
        using (var path = Theme.RoundRect(rect, 10f))
        using (var brush = new SolidBrush(fill))
            g.FillPath(brush, path);
        if (border != Color.Transparent)
        {
            using var path = Theme.RoundRect(rect, 10f);
            using var pen = new Pen(border, 1f);
            g.DrawPath(pen, path);
        }
        TextRenderer.DrawText(g, Text, _font, ClientRectangle, fg,
            TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter |
            TextFormatFlags.SingleLine | TextFormatFlags.NoPadding | TextFormatFlags.EndEllipsis);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _font.Dispose();
        base.Dispose(disposing);
    }
}

internal sealed class PickerButton : Control
{
    private readonly Font _font = Theme.MakeFont(8.8f, FontStyle.Bold);
    private bool _hover;
    private bool _pressed;
    private string _displayText = "H.264";

    public string DisplayText
    {
        get => _displayText;
        set { if (_displayText != value) { _displayText = value; Invalidate(); } }
    }

    public Color SurfaceColor { get; set; } = Theme.Bg;

    public PickerButton()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                 ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = SurfaceColor;
        TabStop = false;
        Cursor = Cursors.Hand;
    }

    protected override void OnMouseEnter(EventArgs e) { base.OnMouseEnter(e); _hover = true; Invalidate(); }
    protected override void OnMouseLeave(EventArgs e) { base.OnMouseLeave(e); _hover = false; _pressed = false; Invalidate(); }
    protected override void OnMouseDown(MouseEventArgs e) { base.OnMouseDown(e); if (e.Button == MouseButtons.Left) { _pressed = true; Invalidate(); } }
    protected override void OnMouseUp(MouseEventArgs e)
    {
        base.OnMouseUp(e);
        bool click = _pressed && e.Button == MouseButtons.Left && ClientRectangle.Contains(e.Location);
        _pressed = false;
        Invalidate();
        if (click) OnClick(EventArgs.Empty);
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        Graphics g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        BackColor = SurfaceColor;
        var rect = new RectangleF(0.5f, 0.5f, Width - 1f, Height - 1f);
        Color fill = _pressed ? Theme.PanelPressed : (_hover ? Theme.PanelHover : Theme.Panel);
        using (var path = Theme.RoundRect(rect, 10f))
        using (var brush = new SolidBrush(fill))
            g.FillPath(brush, path);
        using (var path = Theme.RoundRect(rect, 10f))
        using (var pen = new Pen(Theme.Border, 1f))
            g.DrawPath(pen, path);
        var textRect = new Rectangle(12, 0, Width - 30, Height);
        TextRenderer.DrawText(g, _displayText, _font, textRect, Theme.Text,
            TextFormatFlags.Left | TextFormatFlags.VerticalCenter |
            TextFormatFlags.SingleLine | TextFormatFlags.NoPadding | TextFormatFlags.EndEllipsis);
        Theme.DrawChevron(g, Width - 14f, Height / 2f - 0.5f, Theme.Sub, 3.6f, 2f);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _font.Dispose();
        base.Dispose(disposing);
    }
}

internal sealed class AddressField : RoundedPanel
{
    private readonly Font _inputFont = Theme.MakeFont(9.5f);
    public TextBox Input { get; }

    public AddressField()
    {
        CornerRadius = 11;
        FillColor = Color.FromArgb(11, 19, 33);
        BorderColor = Theme.Border;
        BorderWidth = 1;
        Cursor = Cursors.IBeam;
        Input = new TextBox
        {
            BorderStyle = BorderStyle.None,
            BackColor = FillColor,
            ForeColor = Theme.Text,
            Font = _inputFont,
            PlaceholderText = "手机地址，如 192.168.1.23:8080",
            TabIndex = 0
        };
        Input.Enter += (_, _) => BorderColor = Theme.Accent;
        Input.Leave += (_, _) => BorderColor = Theme.Border;
        Controls.Add(Input);
    }

    protected override void OnLayout(LayoutEventArgs levent)
    {
        base.OnLayout(levent);
        if (Input == null || Width <= 0 || Height <= 0) return;
        int pad = 13;
        int w = Math.Max(20, ClientSize.Width - pad * 2);
        int h = Input.PreferredHeight;
        int y = Math.Max(0, (ClientSize.Height - h) / 2);
        if (Input.Left != pad || Input.Top != y || Input.Width != w)
            Input.SetBounds(pad, y, w, h);
    }

    protected override void OnMouseDown(MouseEventArgs e)
    {
        base.OnMouseDown(e);
        Input.Focus();
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _inputFont.Dispose();
        base.Dispose(disposing);
    }
}

internal enum StatusPillKind
{
    Idle,
    Busy,
    Online
}

internal sealed class StatusPill : Control
{
    private readonly Font _font = Theme.MakeFont(8.2f, FontStyle.Bold);
    private string _label = "未连接";
    private StatusPillKind _kind = StatusPillKind.Idle;

    public StatusPill()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                 ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = Theme.Bg;
        Height = 28;
        Width = 88;
        TabStop = false;
        SetState("未连接", StatusPillKind.Idle);
    }

    public void SetState(string text, StatusPillKind kind)
    {
        bool changed = _label != text || _kind != kind;
        _label = text;
        _kind = kind;
        int desired = Math.Max(82, TextRenderer.MeasureText(_label, _font).Width + 34);
        if (Width != desired) Width = desired;
        if (changed) Invalidate();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        Graphics g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        var rect = new RectangleF(0.5f, 0.5f, Width - 1f, Height - 1f);
        using (var path = Theme.RoundRect(rect, Height / 2f))
        using (var brush = new SolidBrush(Theme.Panel))
            g.FillPath(brush, path);
        using (var path = Theme.RoundRect(rect, Height / 2f))
        using (var pen = new Pen(Theme.Border, 1f))
            g.DrawPath(pen, path);

        Color dot = _kind == StatusPillKind.Online ? Theme.Accent
            : _kind == StatusPillKind.Busy ? Theme.Warn : Theme.Muted;
        using (var b = new SolidBrush(dot))
            g.FillEllipse(b, 11f, Height / 2f - 3.5f, 7f, 7f);
        if (_kind == StatusPillKind.Busy)
        {
            using var halo = new Pen(Color.FromArgb(90, Theme.Warn), 1.2f);
            g.DrawEllipse(halo, 8.5f, Height / 2f - 6f, 12f, 12f);
        }
        var textRect = new Rectangle(23, 0, Width - 29, Height);
        TextRenderer.DrawText(g, _label, _font, textRect, _kind == StatusPillKind.Online ? Theme.Text : Theme.Sub,
            TextFormatFlags.Left | TextFormatFlags.VerticalCenter |
            TextFormatFlags.SingleLine | TextFormatFlags.NoPadding | TextFormatFlags.EndEllipsis);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _font.Dispose();
        base.Dispose(disposing);
    }
}

internal sealed class BrandView : Control
{
    private readonly Font _titleFont = Theme.MakeFont(11.2f, FontStyle.Bold);
    private readonly Font _subFont = Theme.MakeFont(7.6f);

    public BrandView()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                 ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = Theme.Bg;
        Size = new Size(250, 32);
        TabStop = false;
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        Graphics g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;
        Theme.DrawBrandMark(g, new RectangleF(0, 1, 30, 30));
        using (var b = new SolidBrush(Theme.Text))
            g.DrawString("LanMirror", _titleFont, b, 40f, -1.5f);
        using (var b = new SolidBrush(Theme.Sub))
            g.DrawString("原生低延迟 · 局域网直连", _subFont, b, 41f, 17f);
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _titleFont.Dispose();
            _subFont.Dispose();
        }
        base.Dispose(disposing);
    }
}

internal enum DockIconKind
{
    Back,
    Home,
    Recents,
    Screen,
    ScreenOn,
    Speaker,
    SpeakerMuted,
    Text,
    Fullscreen
}

internal sealed class DockButton : Control
{
    private readonly Font _font = Theme.MakeFont(7.4f);
    private bool _hover;
    private bool _pressed;
    private DockIconKind _icon;
    private string _labelText = "";

    public DockIconKind Icon
    {
        get => _icon;
        set { if (_icon != value) { _icon = value; Invalidate(); } }
    }

    public string LabelText
    {
        get => _labelText;
        set { if (_labelText != value) { _labelText = value; Invalidate(); } }
    }

    public DockButton()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                 ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = Theme.Panel;
        TabStop = false;
        Cursor = Cursors.Hand;
        Height = 42;
    }

    protected override void OnMouseEnter(EventArgs e) { base.OnMouseEnter(e); _hover = true; Invalidate(); }
    protected override void OnMouseLeave(EventArgs e) { base.OnMouseLeave(e); _hover = false; _pressed = false; Invalidate(); }
    protected override void OnMouseDown(MouseEventArgs e) { base.OnMouseDown(e); if (e.Button == MouseButtons.Left) { _pressed = true; Invalidate(); } }
    protected override void OnMouseUp(MouseEventArgs e)
    {
        base.OnMouseUp(e);
        bool click = _pressed && e.Button == MouseButtons.Left && ClientRectangle.Contains(e.Location);
        _pressed = false;
        Invalidate();
        if (click) OnClick(EventArgs.Empty);
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        Graphics g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        if (_hover || _pressed)
        {
            var r = new RectangleF(4f, 3f, Math.Max(1, Width - 8f), Math.Max(1, Height - 6f));
            using var path = Theme.RoundRect(r, 10f);
            using var brush = new SolidBrush(_pressed ? Theme.PanelPressed : Theme.PanelHover);
            g.FillPath(brush, path);
        }
        Color fg = _hover ? Theme.Text : Theme.Sub;
        float cx = Width / 2f;
        float cy = Height / 2f - 7f;
        DrawIcon(g, _icon, cx, cy, fg);
        var labelRect = new Rectangle(2, Height - 18, Math.Max(1, Width - 4), 16);
        TextRenderer.DrawText(g, _labelText, _font, labelRect, fg,
            TextFormatFlags.HorizontalCenter | TextFormatFlags.VerticalCenter |
            TextFormatFlags.SingleLine | TextFormatFlags.NoPadding);
    }

    private static void DrawIcon(Graphics g, DockIconKind kind, float cx, float cy, Color color)
    {
        using var pen = new Pen(color, 1.8f)
        {
            StartCap = LineCap.Round,
            EndCap = LineCap.Round,
            LineJoin = LineJoin.Round
        };
        switch (kind)
        {
            case DockIconKind.Back:
                g.DrawLines(pen, new[]
                {
                    new PointF(cx + 4.5f, cy - 7f),
                    new PointF(cx - 4f, cy),
                    new PointF(cx + 4.5f, cy + 7f)
                });
                break;
            case DockIconKind.Home:
                g.DrawEllipse(pen, cx - 6.4f, cy - 6.4f, 12.8f, 12.8f);
                break;
            case DockIconKind.Recents:
                using (var p = Theme.RoundRect(new RectangleF(cx - 6.5f, cy - 6.5f, 13f, 13f), 3f))
                    g.DrawPath(pen, p);
                break;
            case DockIconKind.Screen:
                using (var p = Theme.RoundRect(new RectangleF(cx - 8f, cy - 8f, 16f, 11f), 2.2f))
                    g.DrawPath(pen, p);
                g.DrawLine(pen, cx - 4f, cy + 6.5f, cx + 4f, cy + 6.5f);
                break;
            case DockIconKind.ScreenOn:
                g.DrawEllipse(pen, cx - 3.6f, cy - 3.6f, 7.2f, 7.2f);
                for (int i = 0; i < 8; i++)
                {
                    double a = i * Math.PI / 4;
                    float x1 = cx + (float)Math.Cos(a) * 6.2f;
                    float y1 = cy + (float)Math.Sin(a) * 6.2f;
                    float x2 = cx + (float)Math.Cos(a) * 8.4f;
                    float y2 = cy + (float)Math.Sin(a) * 8.4f;
                    g.DrawLine(pen, x1, y1, x2, y2);
                }
                break;
            case DockIconKind.Speaker:
            case DockIconKind.SpeakerMuted:
            {
                // Small speaker cone pointing right.
                g.DrawLines(pen, new[]
                {
                    new PointF(cx - 8.5f, cy - 2.6f),
                    new PointF(cx - 5.2f, cy - 2.6f),
                    new PointF(cx - 1.4f, cy - 6.2f),
                    new PointF(cx - 1.4f, cy + 6.2f),
                    new PointF(cx - 5.2f, cy + 2.6f),
                    new PointF(cx - 8.5f, cy + 2.6f),
                    new PointF(cx - 8.5f, cy - 2.6f)
                });
                if (kind == DockIconKind.Speaker)
                {
                    g.DrawArc(pen, cx - 1.0f, cy - 4.4f, 6.4f, 8.8f, -55f, 110f);
                    g.DrawArc(pen, cx - 1.6f, cy - 7.2f, 10.6f, 14.4f, -55f, 110f);
                }
                else
                {
                    g.DrawLine(pen, cx + 1.4f, cy - 4f, cx + 6.6f, cy + 4f);
                    g.DrawLine(pen, cx + 6.6f, cy - 4f, cx + 1.4f, cy + 4f);
                }
                break;
            }
            case DockIconKind.Text:
                using (var p = Theme.RoundRect(new RectangleF(cx - 9f, cy - 5.5f, 18f, 11f), 2.6f))
                    g.DrawPath(pen, p);
                using (var dot = new SolidBrush(color))
                {
                    g.FillEllipse(dot, cx - 5.5f, cy - 2f, 2f, 2f);
                    g.FillEllipse(dot, cx - 1f, cy - 2f, 2f, 2f);
                    g.FillEllipse(dot, cx + 3.5f, cy - 2f, 2f, 2f);
                }
                g.DrawLine(pen, cx - 4f, cy + 2.4f, cx + 4f, cy + 2.4f);
                break;
            case DockIconKind.Fullscreen:
                g.DrawLines(pen, new[] { new PointF(cx - 8f, cy - 2.5f), new PointF(cx - 8f, cy - 8f), new PointF(cx - 2.5f, cy - 8f) });
                g.DrawLines(pen, new[] { new PointF(cx + 2.5f, cy - 8f), new PointF(cx + 8f, cy - 8f), new PointF(cx + 8f, cy - 2.5f) });
                g.DrawLines(pen, new[] { new PointF(cx + 8f, cy + 2.5f), new PointF(cx + 8f, cy + 8f), new PointF(cx + 2.5f, cy + 8f) });
                g.DrawLines(pen, new[] { new PointF(cx - 2.5f, cy + 8f), new PointF(cx - 8f, cy + 8f), new PointF(cx - 8f, cy + 2.5f) });
                break;
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _font.Dispose();
        base.Dispose(disposing);
    }
}

internal sealed class FooterPanel : Control
{
    private readonly Font _font = Theme.MakeFont(8f);
    private string _leftText = "";
    private Color _leftColor = Theme.Sub;
    private string _rightText = "";

    public string LeftText
    {
        get => _leftText;
        set { if (_leftText != value) { _leftText = value; Invalidate(); } }
    }

    public Color LeftColor
    {
        get => _leftColor;
        set { if (_leftColor != value) { _leftColor = value; Invalidate(); } }
    }

    public string RightText
    {
        get => _rightText;
        set { if (_rightText != value) { _rightText = value; Invalidate(); } }
    }

    public FooterPanel()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                 ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = Theme.Bg;
        Height = 24;
        TabStop = false;
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        Graphics g = e.Graphics;
        using (var line = new Pen(Theme.BorderSoft, 1f))
            g.DrawLine(line, 16, 0, Math.Max(16, Width - 16), 0);

        int pad = 16;
        int rightW = 0;
        if (_rightText.Length > 0)
        {
            rightW = TextRenderer.MeasureText(g, _rightText, _font).Width;
            var rr = new Rectangle(Math.Max(pad, Width - pad - rightW), 2, rightW, Height - 3);
            TextRenderer.DrawText(g, _rightText, _font, rr, Theme.Sub,
                TextFormatFlags.Right | TextFormatFlags.VerticalCenter |
                TextFormatFlags.SingleLine | TextFormatFlags.NoPadding);
        }
        if (_leftText.Length > 0)
        {
            int leftMax = Math.Max(0, Width - pad * 2 - (rightW > 0 ? rightW + 14 : 0));
            if (leftMax > 20)
            {
                var lr = new Rectangle(pad, 2, leftMax, Height - 3);
                TextRenderer.DrawText(g, _leftText, _font, lr, _leftColor,
                    TextFormatFlags.Left | TextFormatFlags.VerticalCenter |
                    TextFormatFlags.SingleLine | TextFormatFlags.NoPadding | TextFormatFlags.EndEllipsis);
            }
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing) _font.Dispose();
        base.Dispose(disposing);
    }
}

internal sealed class VideoOverlay : Control
{
    private readonly Font _titleFont = Theme.MakeFont(13f, FontStyle.Bold);
    private readonly Font _subFont = Theme.MakeFont(9f);
    private readonly Font _hintFont = Theme.MakeFont(8.2f);
    private string _title = "等待连接";
    private string _sub = "输入手机地址并点击连接\n手机与电脑保持在同一局域网即可开始投屏";

    public VideoOverlay()
    {
        SetStyle(ControlStyles.UserPaint | ControlStyles.AllPaintingInWmPaint |
                 ControlStyles.OptimizedDoubleBuffer | ControlStyles.ResizeRedraw, true);
        BackColor = Theme.VideoBg;
        TabStop = false;
    }

    public void SetMessage(string title, string sub)
    {
        if (_title == title && _sub == sub) return;
        _title = title;
        _sub = sub;
        Invalidate();
    }

    protected override void OnPaint(PaintEventArgs e)
    {
        Graphics g = e.Graphics;
        g.SmoothingMode = SmoothingMode.AntiAlias;
        g.TextRenderingHint = TextRenderingHint.ClearTypeGridFit;

        float cx = Width / 2f;
        float cy = Height / 2f;
        // Logo
        Theme.DrawBrandMark(g, new RectangleF(cx - 27f, cy - 105f, 54f, 54f));

        using var center = new StringFormat { Alignment = StringAlignment.Center, LineAlignment = StringAlignment.Center };
        using var wrap = new StringFormat
        {
            Alignment = StringAlignment.Center,
            LineAlignment = StringAlignment.Near,
            FormatFlags = StringFormatFlags.LineLimit
        };
        using (var b = new SolidBrush(Theme.Text))
            g.DrawString(_title, _titleFont, b, new RectangleF(20, cy - 40, Width - 40, 32), center);
        using (var b = new SolidBrush(Theme.Sub))
            g.DrawString(_sub, _subFont, b, new RectangleF(28, cy - 10, Math.Max(40, Width - 56), 62), wrap);
        if (Height > 360)
        {
            using var b = new SolidBrush(Theme.Muted);
            g.DrawString("左键触控 · 右键返回 · 滚轮滑动 · F11 全屏", _hintFont, b,
                new RectangleF(12, Height - 34, Width - 24, 20), center);
        }
    }

    protected override void Dispose(bool disposing)
    {
        if (disposing)
        {
            _titleFont.Dispose();
            _subFont.Dispose();
            _hintFont.Dispose();
        }
        base.Dispose(disposing);
    }
}

internal sealed class DarkMenuRenderer : ToolStripProfessionalRenderer
{
    public DarkMenuRenderer() : base(new DarkColors()) { RoundedEdges = false; }

    protected override void OnRenderToolStripBackground(ToolStripRenderEventArgs e)
    {
        using var b = new SolidBrush(Theme.Panel);
        e.Graphics.FillRectangle(b, e.AffectedBounds);
    }

    protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs e)
    {
        using var p = new Pen(Theme.Border, 1f);
        e.Graphics.DrawRectangle(p, 0, 0, e.ToolStrip.Width - 1, e.ToolStrip.Height - 1);
    }

    protected override void OnRenderMenuItemBackground(ToolStripItemRenderEventArgs e)
    {
        if (!e.Item.Selected || !e.Item.Enabled) return;
        e.Graphics.SmoothingMode = SmoothingMode.AntiAlias;
        var r = new RectangleF(4f, 1f, e.Item.Width - 8f, e.Item.Height - 2f);
        using var path = Theme.RoundRect(r, 7f);
        using var b = new SolidBrush(Theme.PanelHover);
        e.Graphics.FillPath(b, path);
    }

    protected override void OnRenderItemText(ToolStripItemTextRenderEventArgs e)
    {
        e.TextColor = e.Item.Enabled ? Theme.Text : Theme.Muted;
        base.OnRenderItemText(e);
    }

    private sealed class DarkColors : ProfessionalColorTable
    {
        public override Color MenuBorder => Theme.Border;
        public override Color MenuItemBorder => Theme.Border;
        public override Color MenuItemSelected => Theme.PanelHover;
        public override Color MenuItemSelectedGradientBegin => Theme.PanelHover;
        public override Color MenuItemSelectedGradientEnd => Theme.PanelHover;
        public override Color ImageMarginGradientBegin => Theme.Panel;
        public override Color ImageMarginGradientMiddle => Theme.Panel;
        public override Color ImageMarginGradientEnd => Theme.Panel;
        public override Color ToolStripDropDownBackground => Theme.Panel;
    }
}