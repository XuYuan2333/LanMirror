using System.Drawing.Drawing2D;

namespace LanMirrorClient.UI;

internal static class Theme
{
    public static readonly Color Bg = Color.FromArgb(8, 13, 22);
    public static readonly Color Panel = Color.FromArgb(15, 23, 38);
    public static readonly Color PanelHover = Color.FromArgb(24, 36, 56);
    public static readonly Color PanelPressed = Color.FromArgb(33, 50, 78);
    public static readonly Color Border = Color.FromArgb(31, 46, 70);
    public static readonly Color BorderSoft = Color.FromArgb(23, 35, 56);
    public static readonly Color Text = Color.FromArgb(236, 242, 250);
    public static readonly Color Sub = Color.FromArgb(148, 163, 184);
    public static readonly Color Muted = Color.FromArgb(100, 116, 139);
    public static readonly Color Accent = Color.FromArgb(63, 224, 176);
    public static readonly Color AccentHover = Color.FromArgb(90, 236, 194);
    public static readonly Color AccentPressed = Color.FromArgb(45, 196, 152);
    public static readonly Color AccentInk = Color.FromArgb(5, 46, 34);
    public static readonly Color Warn = Color.FromArgb(251, 191, 36);
    public static readonly Color Danger = Color.FromArgb(248, 113, 113);
    public static readonly Color DangerPanel = Color.FromArgb(46, 22, 28);
    public static readonly Color DangerHover = Color.FromArgb(66, 29, 37);
    public static readonly Color DangerPressed = Color.FromArgb(82, 34, 44);
    public static readonly Color DangerBorder = Color.FromArgb(104, 46, 54);
    public static readonly Color VideoBg = Color.FromArgb(2, 5, 10);

    public const string FontFamilyName = "Microsoft YaHei UI";

    public static Font MakeFont(float size, FontStyle style = FontStyle.Regular)
    {
        try
        {
            return new Font(FontFamilyName, size, style, GraphicsUnit.Point);
        }
        catch
        {
            return new Font(FontFamily.GenericSansSerif, size, style, GraphicsUnit.Point);
        }
    }

    public static GraphicsPath RoundRect(RectangleF r, float radius)
    {
        var path = new GraphicsPath();
        if (r.Width <= 0 || r.Height <= 0)
        {
            path.AddRectangle(r);
            return path;
        }
        float d = Math.Min(radius * 2f, Math.Min(r.Width, r.Height));
        if (d <= 0.5f)
        {
            path.AddRectangle(r);
            return path;
        }
        path.AddArc(r.X, r.Y, d, d, 180, 90);
        path.AddArc(r.Right - d, r.Y, d, d, 270, 90);
        path.AddArc(r.Right - d, r.Bottom - d, d, d, 0, 90);
        path.AddArc(r.X, r.Bottom - d, d, d, 90, 90);
        path.CloseFigure();
        return path;
    }

    public static void DrawChevron(Graphics g, float cx, float cy, Color color, float halfW = 4f, float halfH = 2.2f)
    {
        using var pen = new Pen(color, 1.6f) { StartCap = LineCap.Round, EndCap = LineCap.Round, LineJoin = LineJoin.Round };
        g.DrawLines(pen, new[]
        {
            new PointF(cx - halfW, cy - halfH),
            new PointF(cx, cy + halfH),
            new PointF(cx + halfW, cy - halfH)
        });
    }

    public static void DrawBrandMark(Graphics g, RectangleF r)
    {
        // Rounded mint tile with a minimal cast/screen glyph.
        using (var path = RoundRect(r, r.Width * 0.27f))
        using (var fill = new LinearGradientBrush(r, Color.FromArgb(84, 238, 196), Color.FromArgb(38, 196, 154), 45f))
        {
            g.FillPath(fill, path);
        }

        float s = r.Width / 30f;
        float ox = r.X;
        float oy = r.Y;
        using var ink = new Pen(Color.FromArgb(5, 48, 37), Math.Max(1.4f, 1.7f * s))
        {
            StartCap = LineCap.Round,
            EndCap = LineCap.Round,
            LineJoin = LineJoin.Round
        };
        var screen = new RectangleF(ox + 7.5f * s, oy + 8f * s, 15f * s, 10f * s);
        using (var sp = RoundRect(screen, 2.4f * s))
            g.DrawPath(ink, sp);
        g.DrawLine(ink, ox + 11f * s, oy + 21.5f * s, ox + 19f * s, oy + 21.5f * s);
        // Small cast waves inside the screen.
        g.DrawArc(ink, ox + 10f * s, oy + 10f * s, 6.5f * s, 6.5f * s, 10, 80);
        g.DrawArc(ink, ox + 10f * s, oy + 11.8f * s, 3.8f * s, 3.8f * s, 10, 80);
    }
}