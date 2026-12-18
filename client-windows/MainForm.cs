using System.Diagnostics;
using System.Drawing;
using System.Globalization;
using System.Runtime.InteropServices;
using System.Text.Json;
using System.Windows.Forms;
using LanMirrorClient.Core;
using LanMirrorClient.Native;
using LanMirrorClient.UI;

namespace LanMirrorClient;

public sealed class MainForm : Form
{
    private readonly Panel _header;
    private readonly BrandView _brand;
    private readonly StatusPill _statusPill;
    private readonly AddressField _addrField;
    private readonly PickerButton _codecPicker;
    private readonly PillButton _connectBtn;
    private readonly Panel _body;
    private readonly RoundedPanel _videoFrame;
    private readonly VideoPanel _videoPanel;
    private readonly VideoOverlay _overlay;
    private readonly Panel _dockWrap;
    private readonly RoundedPanel _dockPanel;
    private readonly DockButton _screenBtn;
    private readonly DockButton _soundBtn;
    private readonly DockButton _fullBtn;
    private readonly AudioPlayer _audioPlayer = new();
    private readonly FooterPanel _footer;
    private readonly ContextMenuStrip _codecMenu;
    private readonly System.Windows.Forms.Timer _statsTimer;
    private readonly ToolTip _tips = new();
    private readonly FramePool _pool = new();
    private SdlVideoHost? _video;
    private PhoneConnection? _connection;
    private readonly string _settingsPath;
    private bool _loadingSettings;
    private bool _appIdleHooked;

    private string _stateText = "未连接";
    private string _toastText = "";
    private long _toastUntilTicks;
    private bool _screenOff;
    private bool _muted;
    private int _codecIndex;

    private bool _fullscreen;
    private long _savedStyle;
    private FormWindowState _prevState;
    private Rectangle _prevBounds;
    private Padding _prevBodyPadding;
    private int _prevFrameRadius;
    private int _prevFrameBorder;
    private int _lastOrientation;

    private long _lastStatsTicks;
    private long _lastPresented;
    private int _lastFps;

    private static readonly string[] CodecLabels = { "自动", "H.264", "H.265" };

    private static readonly Dictionary<Keys, int> KeyMap = new()
    {
        [Keys.Enter] = 66,
        [Keys.Back] = 67,
        [Keys.Delete] = 112,
        [Keys.Tab] = 61,
        [Keys.Escape] = 111,
        [Keys.Up] = 19,
        [Keys.Down] = 20,
        [Keys.Left] = 21,
        [Keys.Right] = 22,
        [Keys.Home] = 122,
        [Keys.End] = 123,
        [Keys.PageUp] = 92,
        [Keys.PageDown] = 93,
        [Keys.Insert] = 124,
    };

    public MainForm()
    {
        Text = "LanMirror · 原生投屏";
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = Theme.Bg;
        ForeColor = Theme.Text;
        Font = Theme.MakeFont(9f);
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoScaleDimensions = new SizeF(96F, 96F);
        KeyPreview = true;
        MinimumSize = new Size(380, 560);
        ClientSize = new Size(440, 900);
        DoubleBuffered = true;
        try { Icon = Icon.ExtractAssociatedIcon(Application.ExecutablePath); } catch { }

        _settingsPath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "LanMirrorClient", "settings.json");

        // --------------------------------------------------------------
        // Header: brand + status, then address + codec + connect
        // --------------------------------------------------------------
        _header = new Panel
        {
            Dock = DockStyle.Top,
            Height = 96,
            BackColor = Theme.Bg,
            Padding = new Padding(16, 10, 16, 8)
        };
        _header.Paint += (_, e) =>
        {
            using var pen = new Pen(Theme.BorderSoft, 1f);
            e.Graphics.DrawLine(pen, 16, _header.Height - 1, _header.Width - 16, _header.Height - 1);
        };

        var headerGrid = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 1,
            RowCount = 2,
            BackColor = Theme.Bg,
            Margin = Padding.Empty,
            Padding = Padding.Empty
        };
        headerGrid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
        headerGrid.RowStyles.Add(new RowStyle(SizeType.Absolute, 32F));
        headerGrid.RowStyles.Add(new RowStyle(SizeType.Absolute, 46F));

        var brandRow = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 2,
            RowCount = 1,
            BackColor = Theme.Bg,
            Margin = Padding.Empty,
            Padding = Padding.Empty
        };
        brandRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
        brandRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 108F));
        brandRow.RowStyles.Add(new RowStyle(SizeType.Percent, 100F));

        _brand = new BrandView { Dock = DockStyle.Fill, Margin = Padding.Empty };
        _statusPill = new StatusPill { Dock = DockStyle.Fill, Margin = new Padding(0, 2, 0, 2) };
        brandRow.Controls.Add(_brand, 0, 0);
        brandRow.Controls.Add(_statusPill, 1, 0);

        var connRow = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 3,
            RowCount = 1,
            BackColor = Theme.Bg,
            Margin = new Padding(0, 8, 0, 0),
            Padding = Padding.Empty
        };
        connRow.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
        connRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 102F));
        connRow.ColumnStyles.Add(new ColumnStyle(SizeType.Absolute, 80F));
        connRow.RowStyles.Add(new RowStyle(SizeType.Percent, 100F));

        _addrField = new AddressField { Dock = DockStyle.Fill, Margin = new Padding(0, 0, 8, 0) };
        _codecPicker = new PickerButton { Dock = DockStyle.Fill, Margin = new Padding(0, 0, 8, 0), DisplayText = CodecLabels[0] };
        _connectBtn = new PillButton
        {
            Dock = DockStyle.Fill,
            Margin = Padding.Empty,
            Text = "连接",
            Variant = PillButtonVariant.Primary,
            SurfaceColor = Theme.Bg
        };
        connRow.Controls.Add(_addrField, 0, 0);
        connRow.Controls.Add(_codecPicker, 1, 0);
        connRow.Controls.Add(_connectBtn, 2, 0);

        headerGrid.Controls.Add(brandRow, 0, 0);
        headerGrid.Controls.Add(connRow, 0, 1);
        _header.Controls.Add(headerGrid);

        // --------------------------------------------------------------
        // Video surface + connection overlay
        // --------------------------------------------------------------
        _body = new Panel
        {
            Dock = DockStyle.Fill,
            BackColor = Theme.Bg,
            Padding = new Padding(16, 2, 16, 10)
        };
        _videoFrame = new RoundedPanel
        {
            Dock = DockStyle.Fill,
            CornerRadius = 14,
            FillColor = Theme.VideoBg,
            BorderColor = Theme.Border,
            BorderWidth = 1,
            Padding = new Padding(1)
        };
        _videoPanel = new VideoPanel { Dock = DockStyle.Fill, BackColor = Theme.VideoBg };
        _overlay = new VideoOverlay { Dock = DockStyle.Fill };
        _videoFrame.Controls.Add(_videoPanel);
        _videoFrame.Controls.Add(_overlay);
        _overlay.BringToFront();
        _body.Controls.Add(_videoFrame);

        // --------------------------------------------------------------
        // Bottom dock: Android navigation + screen/text/fullscreen
        // --------------------------------------------------------------
        _dockWrap = new Panel
        {
            Dock = DockStyle.Bottom,
            Height = 60,
            BackColor = Theme.Bg,
            Padding = new Padding(16, 2, 16, 8)
        };
        _dockPanel = new RoundedPanel
        {
            Dock = DockStyle.Fill,
            CornerRadius = 14,
            FillColor = Theme.Panel,
            BorderColor = Theme.Border,
            BorderWidth = 1,
            Padding = new Padding(4, 3, 4, 3)
        };
        var dockGrid = new TableLayoutPanel
        {
            Dock = DockStyle.Fill,
            ColumnCount = 7,
            RowCount = 1,
            BackColor = Theme.Panel,
            Margin = Padding.Empty,
            Padding = Padding.Empty
        };
        for (int i = 0; i < 7; i++)
            dockGrid.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 14.2857F));
        dockGrid.RowStyles.Add(new RowStyle(SizeType.Percent, 100F));

        var backBtn = MakeDockButton(DockIconKind.Back, "返回");
        var homeBtn = MakeDockButton(DockIconKind.Home, "主页");
        var recentBtn = MakeDockButton(DockIconKind.Recents, "任务");
        _screenBtn = MakeDockButton(DockIconKind.Screen, "熄屏");
        _soundBtn = MakeDockButton(DockIconKind.Speaker, "声音");
        var textBtn = MakeDockButton(DockIconKind.Text, "文字");
        _fullBtn = MakeDockButton(DockIconKind.Fullscreen, "全屏");
        _tips.SetToolTip(backBtn, "返回（右键 / Esc）");
        _tips.SetToolTip(homeBtn, "主页（中键）");
        _tips.SetToolTip(recentBtn, "最近任务");
        _tips.SetToolTip(_screenBtn, "手机熄屏 / 亮屏");
        _tips.SetToolTip(_soundBtn, "电脑端声音开关");
        _tips.SetToolTip(textBtn, "输入文字（Ctrl+V 可直接粘贴）");
        _tips.SetToolTip(_fullBtn, "全屏 / 退出全屏（F11）");
        _tips.SetToolTip(_videoPanel, "左键点击/拖动 = 触控\n右键 = 返回，中键 = 主页，滚轮 = 滑动\nF11 = 全屏，Ctrl+V = 粘贴文字");

        backBtn.Click += (_, _) => UiClick(() => Nav("back"));
        homeBtn.Click += (_, _) => UiClick(() => Nav("home"));
        recentBtn.Click += (_, _) => UiClick(() => Nav("recents"));
        _screenBtn.Click += (_, _) => UiClick(ToggleScreen);
        _soundBtn.Click += (_, _) => UiClick(ToggleMute);
        textBtn.Click += (_, _) => UiClick(OpenTextDialog);
        _fullBtn.Click += (_, _) => UiClick(ToggleFullscreen);

        DockButton[] dockButtons = { backBtn, homeBtn, recentBtn, _screenBtn, _soundBtn, textBtn, _fullBtn };
        for (int i = 0; i < dockButtons.Length; i++)
            dockGrid.Controls.Add(dockButtons[i], i, 0);
        _dockPanel.Controls.Add(dockGrid);
        _dockWrap.Controls.Add(_dockPanel);

        _footer = new FooterPanel { Dock = DockStyle.Bottom };

        Controls.Add(_body);
        Controls.Add(_dockWrap);
        Controls.Add(_footer);
        Controls.Add(_header);

        // --------------------------------------------------------------
        // Codec picker menu
        // --------------------------------------------------------------
        _codecMenu = new ContextMenuStrip
        {
            Renderer = new DarkMenuRenderer(),
            BackColor = Theme.Panel,
            ForeColor = Theme.Text,
            ShowImageMargin = false,
            ShowCheckMargin = false,
            Padding = new Padding(4),
            Font = Theme.MakeFont(9f)
        };
        _codecMenu.Opening += (_, _) => BuildCodecMenu();

        _addrField.Input.KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.Enter)
            {
                e.SuppressKeyPress = true;
                e.Handled = true;
                BeginConnect();
            }
        };
        _connectBtn.Click += (_, _) => UiClick(ToggleConnect);
        _codecPicker.Click += (_, _) => ShowCodecMenu();

        _videoPanel.Resize += (_, _) => _video?.NotifyViewportChanged();
        _videoPanel.HandleCreated += (_, _) => _video?.Rebind();

        _statsTimer = new System.Windows.Forms.Timer { Interval = 200 };
        _statsTimer.Tick += (_, _) => RefreshStatus();
        _statsTimer.Start();
        _lastStatsTicks = Stopwatch.GetTimestamp();

        LoadSettings();
        UpdateCodecText();
        UpdateConnectUi(false);
        UpdateScreenButton();
        UpdateSoundButton();

        Shown += OnFormShown;
        FormClosing += OnFormClosing;
        KeyDown += OnFormKeyDown;
        KeyPress += OnFormKeyPress;
    }

    private DockButton MakeDockButton(DockIconKind icon, string label)
    {
        return new DockButton
        {
            Icon = icon,
            LabelText = label,
            Dock = DockStyle.Fill,
            Margin = new Padding(2, 0, 2, 0),
            BackColor = Theme.Panel
        };
    }

    private void UpdateCodecText()
    {
        _codecPicker.DisplayText = CodecLabels[Math.Clamp(_codecIndex, 0, 2)];
    }

    private void ShowCodecMenu()
    {
        BuildCodecMenu();
        _codecMenu.Show(_codecPicker, new Point(0, _codecPicker.Height + 4));
    }

    private void BuildCodecMenu()
    {
        _codecMenu.Items.Clear();
        string[] labels = { "自动（优先 H.264）", "H.264 · 最低延迟", "H.265 · 更高画质" };
        for (int i = 0; i < labels.Length; i++)
        {
            int index = i;
            bool selected = i == _codecIndex;
            var item = new ToolStripMenuItem((selected ? "✓  " : "    ") + labels[i])
            {
                ForeColor = selected ? Theme.Accent : Theme.Text,
                Padding = new Padding(8, 6, 8, 6),
                Tag = i
            };
            item.Click += (_, _) => SelectCodec(index);
            _codecMenu.Items.Add(item);
        }
    }

    private void SelectCodec(int index)
    {
        if (index < 0 || index > 2) return;
        if (_codecIndex == index) return;
        _codecIndex = index;
        UpdateCodecText();
        SaveSettings();
        if (_connection != null) BeginConnect();
        FocusVideo();
    }

    private void UpdateConnectUi(bool active)
    {
        _connectBtn.Text = active ? "断开" : "连接";
        _connectBtn.Variant = active ? PillButtonVariant.Danger : PillButtonVariant.Primary;
        _connectBtn.Invalidate();
    }

    private void UpdateSoundButton()
    {
        _soundBtn.Icon = _muted ? DockIconKind.SpeakerMuted : DockIconKind.Speaker;
        _soundBtn.LabelText = _muted ? "静音" : "声音";
        _soundBtn.Invalidate();
    }

    private void UpdateScreenButton()
    {
        _screenBtn.LabelText = _screenOff ? "亮屏" : "熄屏";
        _screenBtn.Icon = _screenOff ? DockIconKind.ScreenOn : DockIconKind.Screen;
    }

    // ------------------------------------------------------------------
    // Window chrome
    // ------------------------------------------------------------------

    [DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);

    private static void SetWindowCorner(IntPtr handle, bool rounded)
    {
        try
        {
            int pref = rounded ? 2 : 1; // DWMWCP_ROUND / DWMWCP_DONOTROUND
            DwmSetWindowAttribute(handle, 33, ref pref, sizeof(int));
        }
        catch { }
    }

    private static void ApplyDarkChrome(IntPtr handle)
    {
        try
        {
            int dark = 1;
            // 20 = DWMWA_USE_IMMERSIVE_DARK_MODE (Win10 2004+), 19 = older builds.
            if (DwmSetWindowAttribute(handle, 20, ref dark, sizeof(int)) != 0)
                DwmSetWindowAttribute(handle, 19, ref dark, sizeof(int));
        }
        catch { }
        try
        {
            int round = 2; // DWMWCP_ROUND (Windows 11)
            DwmSetWindowAttribute(handle, 33, ref round, sizeof(int));
        }
        catch { }
        try
        {
            // DWMWA_BORDER_COLOR = 34; COLORREF is 0x00BBGGRR.
            int border = Theme.Border.R | (Theme.Border.G << 8) | (Theme.Border.B << 16);
            DwmSetWindowAttribute(handle, 34, ref border, sizeof(int));
        }
        catch { }
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        ApplyDarkChrome(Handle);
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    private void OnFormShown(object? sender, EventArgs e)
    {
        try
        {
            _video = new SdlVideoHost(_videoPanel, _pool);
            _video.OnTouch = (phase, nx, ny) => _connection?.SendTouch(phase, nx, ny);
            _video.OnKeyAction = action => Nav(action);
            _video.OnSwipe = (x1, y1, x2, y2, ms) => _connection?.SendSwipe(x1, y1, x2, y2, ms);
            _video.OnKeycode = kc => _connection?.SendKeycode(kc);
            _video.OnText = text => _connection?.SendText(text);
            _video.OnToggleFullscreen = ToggleFullscreen;
            _video.OnPaste = PasteClipboard;
            _video.OnVideoSizeChanged = OnVideoSizeChanged;
            _video.Initialize();
            // SDL is up at this point, so the audio subsystem joins the same runtime.
            _audioPlayer.Muted = _muted;
            _audioPlayer.Open();
            if (_audioPlayer.LastError.Length > 0) LogLine("audio: " + _audioPlayer.LastError);
            Application.Idle += OnApplicationIdle;
            _appIdleHooked = true;
        }
        catch (Exception ex)
        {
            LogLine("SDL init failed: " + ex);
            MessageBox.Show(this,
                "无法初始化视频渲染：" + ex.Message +
                "\n\n请确认 SDL2.dll 与 FFmpeg 的 DLL 和 LanMirrorClient.exe 在同一目录。",
                "LanMirror", MessageBoxButtons.OK, MessageBoxIcon.Error);
            BeginInvoke(Close);
            return;
        }
        _video?.NotifyViewportChanged();

        if (_addrField.Input.Text.Trim().Length > 0)
        {
            BeginInvoke(BeginConnect);
        }
    }

    private void OnApplicationIdle(object? sender, EventArgs e)
    {
        _video?.PollEvents();
    }

    private void OnFormClosing(object? sender, FormClosingEventArgs e)
    {
        if (_appIdleHooked)
        {
            Application.Idle -= OnApplicationIdle;
            _appIdleHooked = false;
        }
        SaveSettings();
        var conn = _connection;
        _connection = null;
        try { conn?.Dispose(); } catch { }
        try { _statsTimer.Stop(); _statsTimer.Dispose(); } catch { }
        try { _video?.Dispose(); } catch { }
        try { _pool.Dispose(); } catch { }
        try { _audioPlayer.Dispose(); } catch { }
        try { _codecMenu.Dispose(); } catch { }
    }

    // ------------------------------------------------------------------
    // Connection
    // ------------------------------------------------------------------

    private void ToggleConnect()
    {
        if (_connection != null) DisconnectInternal("已断开");
        else BeginConnect();
    }

    private void BeginConnect()
    {
        DisconnectInternal("正在连接…");
        string raw = _addrField.Input.Text;
        if (!TryParseAddress(raw, out string host, out int port))
        {
            _stateText = "地址格式不对";
            ShowToastOnUi("请输入手机 IP:8080（只填 IP 默认端口 8080）");
            _addrField.Input.Focus();
            _addrField.Input.SelectAll();
            return;
        }
        string codec = _codecIndex == 2 ? "hevc" : "avc";
        _lastOrientation = 0;
        _lastPresented = 0;
        _lastFps = 0;
        _lastStatsTicks = Stopwatch.GetTimestamp();
        _screenOff = false;
        UpdateScreenButton();

        PhoneConnection? conn = null;
        var callbacks = new ConnectionCallbacks
        {
            OnFrame = frame =>
            {
                var current = Volatile.Read(ref _connection);
                var video = _video;
                if (!ReferenceEquals(current, conn) || video == null) { _pool.Return(frame.Slot); return; }
                video.SubmitFrame(frame);
            },
            OnStatus = s => PostIfCurrent(conn, () => _stateText = s),
            OnToast = s => PostIfCurrent(conn, () => ShowToastOnUi(s)),
            OnConfig = (codecName, w, h) => PostIfCurrent(conn, () => { })
        };
        conn = new PhoneConnection(host, port, codec, _pool, callbacks, _audioPlayer);
        _connection = conn;
        UpdateConnectUi(true);
        _stateText = "正在连接 " + host + ":" + port + "…";
        _addrField.Input.Text = host + ":" + port;
        SaveSettings();
        LogLine("connect " + host + ":" + port + " codec=" + codec);
        conn.Start();
        RefreshStatus();
        FocusVideo();
    }

    private void DisconnectInternal(string state)
    {
        var conn = _connection;
        _connection = null;
        if (conn != null)
        {
            try { conn.Dispose(); } catch { }
        }
        _video?.ClearVideo();
        _audioPlayer.Clear();
        UpdateConnectUi(false);
        _stateText = state;
        _screenOff = false;
        UpdateScreenButton();
        RefreshStatus();
    }

    private void PostIfCurrent(PhoneConnection? conn, Action action)
    {
        if (conn == null || IsDisposed || Disposing) return;
        try
        {
            BeginInvoke(() =>
            {
                if (IsDisposed || Disposing) return;
                if (!ReferenceEquals(_connection, conn)) return;
                action();
                RefreshStatus();
            });
        }
        catch { }
    }

    private void Nav(string action)
    {
        var conn = _connection;
        if (conn == null)
        {
            ShowToastOnUi("请先连接手机");
            return;
        }
        conn.SendKeyAction(action);
    }

    private void ToggleScreen()
    {
        var conn = _connection;
        if (conn == null) { ShowToastOnUi("请先连接手机"); return; }
        _screenOff = !_screenOff;
        conn.SendKeyAction(_screenOff ? "screen_off" : "screen_on");
        UpdateScreenButton();
    }

    private void OpenTextDialog()
    {
        var conn = _connection;
        if (conn == null) { ShowToastOnUi("请先连接手机"); return; }
        using var dlg = new Form
        {
            Text = "发送文字到手机",
            FormBorderStyle = FormBorderStyle.FixedDialog,
            StartPosition = FormStartPosition.CenterParent,
            MinimizeBox = false,
            MaximizeBox = false,
            ShowInTaskbar = false,
            BackColor = Theme.Bg,
            ForeColor = Theme.Text,
            Font = Theme.MakeFont(9f),
            ClientSize = new Size(384, 164)
        };
        dlg.HandleCreated += (_, _) => ApplyDarkChrome(dlg.Handle);

        var label = new Label
        {
            Text = "输入要发送到手机的文字",
            AutoSize = true,
            ForeColor = Theme.Sub,
            BackColor = Theme.Bg,
            Left = 16,
            Top = 14
        };
        var box = new RoundedPanel
        {
            Left = 16, Top = 38, Width = 352, Height = 72,
            CornerRadius = 10,
            FillColor = Color.FromArgb(11, 19, 33),
            BorderColor = Theme.Border,
            Padding = new Padding(10)
        };
        var tb = new TextBox
        {
            Dock = DockStyle.Fill,
            Multiline = true,
            BorderStyle = BorderStyle.None,
            BackColor = Color.FromArgb(11, 19, 33),
            ForeColor = Theme.Text,
            Font = Theme.MakeFont(9.5f),
            ScrollBars = ScrollBars.Vertical,
            AcceptsReturn = true
        };
        tb.Enter += (_, _) => box.BorderColor = Theme.Accent;
        tb.Leave += (_, _) => box.BorderColor = Theme.Border;
        box.Controls.Add(tb);

        var ok = new PillButton
        {
            Text = "发送", Width = 76, Height = 34,
            Variant = PillButtonVariant.Primary, SurfaceColor = Theme.Bg
        };
        var cancel = new PillButton
        {
            Text = "取消", Width = 76, Height = 34,
            Variant = PillButtonVariant.Secondary, SurfaceColor = Theme.Bg
        };
        ok.Left = 292; ok.Top = 120;
        cancel.Left = 208; cancel.Top = 120;
        cancel.Click += (_, _) => { dlg.DialogResult = DialogResult.Cancel; };
        ok.Click += (_, _) => { dlg.DialogResult = DialogResult.OK; };
        dlg.KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.Escape)
            {
                e.Handled = true;
                dlg.DialogResult = DialogResult.Cancel;
            }
            else if (e.Control && e.KeyCode == Keys.Enter)
            {
                e.Handled = true;
                if (tb.Text.Length > 0) dlg.DialogResult = DialogResult.OK;
            }
        };
        dlg.Shown += (_, _) => tb.Focus();
        dlg.Controls.Add(label);
        dlg.Controls.Add(box);
        dlg.Controls.Add(ok);
        dlg.Controls.Add(cancel);
        if (dlg.ShowDialog(this) == DialogResult.OK && tb.Text.Length > 0)
        {
            conn.SendText(tb.Text);
        }
    }

    private void FocusVideo()
    {
        try
        {
            if (_video != null && _videoPanel.IsHandleCreated) User32.SetFocus(_videoPanel.Handle);
        }
        catch { }
    }

    private static bool TryParseAddress(string raw, out string host, out int port)
    {
        host = ""; port = 8080;
        string s = (raw ?? "").Trim();
        if (s.Length == 0) return false;
        if (s.StartsWith("http://", StringComparison.OrdinalIgnoreCase)) s = s.Substring(7);
        if (s.StartsWith("https://", StringComparison.OrdinalIgnoreCase)) s = s.Substring(8);
        int slash = s.IndexOf('/');
        if (slash >= 0) s = s.Substring(0, slash);
        string hostPart = s;
        string portPart = "";
        int colon = s.LastIndexOf(':');
        if (colon > 0 && s.IndexOf(':') == colon)
        {
            hostPart = s.Substring(0, colon);
            portPart = s.Substring(colon + 1);
        }
        hostPart = hostPart.Trim();
        if (hostPart.Length == 0) return false;
        foreach (char ch in hostPart)
        {
            if (!(char.IsLetterOrDigit(ch) || ch == '.' || ch == '-')) return false;
        }
        if (portPart.Length > 0)
        {
            if (!int.TryParse(portPart, NumberStyles.Integer, CultureInfo.InvariantCulture, out int p) || p < 1 || p > 65535)
                return false;
            port = p;
        }
        host = hostPart;
        // Bare phone IPs use the app's default port 8080.
        return true;
    }

    // ------------------------------------------------------------------
    // Window sizing / fullscreen
    // ------------------------------------------------------------------

    private void OnVideoSizeChanged(int vw, int vh)
    {
        if (vw <= 0 || vh <= 0) return;
        int orientation = vh >= vw ? 1 : 2;
        if (orientation == _lastOrientation) return;
        _lastOrientation = orientation;
        if (_fullscreen || WindowState != FormWindowState.Normal) return;
        AutoFitWindow(vw, vh);
    }

    private void AutoFitWindow(int vw, int vh)
    {
        var wa = Screen.FromControl(this).WorkingArea;
        int chromeX = 34;
        int chromeY = Math.Max(120, Height - _videoPanel.Height);
        double availW = wa.Width * (vw > vh ? 0.86 : 0.55);
        double availH = Math.Max(260, wa.Height * 0.90 - chromeY);
        double maxVidW = Math.Max(220, availW - chromeX);
        double scale = Math.Min(maxVidW / vw, availH / vh);
        int cw = Math.Max(340, (int)Math.Round(vw * scale));
        int ch = Math.Max(240, (int)Math.Round(vh * scale));
        ClientSize = new Size(cw + chromeX, ch + chromeY);
        int outerW = Width, outerH = Height;
        int x = wa.Left + Math.Max(0, (wa.Width - outerW) / 2);
        int y = wa.Top + Math.Max(0, (wa.Height - outerH) / 2);
        Location = new Point(x, y);
    }

    // Win32 style bits used for borderless fullscreen without changing
    // FormBorderStyle: that property recreates the window handle at runtime,
    // which killed the SDL child surface and made fullscreen "flash" back.
    private const int GWL_STYLE = -16;
    private const long WS_CAPTION = 0x00C00000L;
    private const long WS_THICKFRAME = 0x00040000L;
    private const long WS_MINIMIZEBOX = 0x00020000L;
    private const long WS_MAXIMIZEBOX = 0x00010000L;
    private const long WS_SYSMENU = 0x00080000L;
    private const uint SWP_FRAMECHANGED = 0x0020;
    private const uint SWP_NOZORDER = 0x0004;
    private const uint SWP_NOOWNERZORDER = 0x0200;
    private const uint SWP_SHOWWINDOW = 0x0040;

    private void ToggleFullscreen()
    {
        if (!_fullscreen) EnterFullscreen();
        else ExitFullscreen();
        Activate();
        FocusVideo();
        _video?.PollEvents();
        _video?.NotifyViewportChanged();
    }

    private void EnterFullscreen()
    {
        _prevState = WindowState;
        _prevBounds = Bounds;
        _prevBodyPadding = _body.Padding;
        _prevFrameRadius = _videoFrame.CornerRadius;
        _prevFrameBorder = _videoFrame.BorderWidth;

        if (WindowState != FormWindowState.Normal) WindowState = FormWindowState.Normal;

        _header.Visible = false;
        _dockWrap.Visible = false;
        _footer.Visible = false;
        _body.Padding = Padding.Empty;
        _videoFrame.CornerRadius = 0;
        _videoFrame.BorderWidth = 0;

        var scr = Screen.FromControl(this).Bounds;
        _savedStyle = User32.GetWindowLongPtr(Handle, GWL_STYLE).ToInt64();
        long borderless = _savedStyle & ~(WS_CAPTION | WS_THICKFRAME | WS_MINIMIZEBOX | WS_MAXIMIZEBOX | WS_SYSMENU);
        User32.SetWindowLongPtr(Handle, GWL_STYLE, (IntPtr)borderless);
        User32.SetWindowPos(Handle, IntPtr.Zero, scr.X, scr.Y, scr.Width, scr.Height,
            SWP_FRAMECHANGED | SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_SHOWWINDOW);
        SetWindowCorner(Handle, false);
        _fullscreen = true;
        _fullBtn.LabelText = "还原";
    }

    private void ExitFullscreen()
    {
        _header.Visible = true;
        _dockWrap.Visible = true;
        _footer.Visible = true;
        _body.Padding = _prevBodyPadding;
        _videoFrame.CornerRadius = _prevFrameRadius;
        _videoFrame.BorderWidth = _prevFrameBorder;

        if (_savedStyle != 0)
        {
            User32.SetWindowLongPtr(Handle, GWL_STYLE, (IntPtr)_savedStyle);
            _savedStyle = 0;
        }
        User32.SetWindowPos(Handle, IntPtr.Zero, _prevBounds.X, _prevBounds.Y, _prevBounds.Width, _prevBounds.Height,
            SWP_FRAMECHANGED | SWP_NOZORDER | SWP_NOOWNERZORDER | SWP_SHOWWINDOW);
        SetWindowCorner(Handle, true);
        if (_prevState == FormWindowState.Maximized) WindowState = FormWindowState.Maximized;
        _fullscreen = false;
        _fullBtn.LabelText = "全屏";
    }

    /// <summary>
    /// Run a toolbar/dock action while shielding the SDL surface from the same
    /// physical click (otherwise the click can leak into a phone tap).
    /// </summary>
    private void UiClick(Action action)
    {
        _video?.SuppressInput(200);
        try
        {
            action();
        }
        finally
        {
            FocusVideo();
        }
    }

    private void ToggleMute()
    {
        _muted = !_muted;
        _audioPlayer.Muted = _muted;
        _soundBtn.Icon = _muted ? DockIconKind.SpeakerMuted : DockIconKind.Speaker;
        _soundBtn.LabelText = _muted ? "静音" : "声音";
        _soundBtn.Invalidate();
        SaveSettings();
        if (!_muted) _audioPlayer.Clear();
        ShowToastOnUi(_muted ? "电脑端声音已关闭" : "电脑端声音已开启");
    }

    // ------------------------------------------------------------------
    // Keyboard
    // ------------------------------------------------------------------

    private void PasteClipboard()
    {
        var conn = _connection;
        if (conn == null) return;
        try
        {
            string clip = Clipboard.GetText();
            if (!string.IsNullOrEmpty(clip)) conn.SendText(clip);
        }
        catch { }
    }

    private void OnFormKeyDown(object? sender, KeyEventArgs e)
    {
        if (_video != null && _video.RecentlyHandledKey) return;
        if (e.KeyCode == Keys.Escape && _fullscreen)
        {
            e.Handled = true;
            e.SuppressKeyPress = true;
            ToggleFullscreen();
            return;
        }
        if (e.KeyCode == Keys.F11)
        {
            e.Handled = true;
            e.SuppressKeyPress = true;
            ToggleFullscreen();
            return;
        }
        if (_addrField.Input.Focused) return;
        var conn = _connection;
        if (conn == null) return;

        if (e.Control && e.KeyCode == Keys.V)
        {
            e.Handled = true;
            e.SuppressKeyPress = true;
            PasteClipboard();
            return;
        }
        if (e.Control || e.Alt) return;
        if (e.KeyCode == Keys.F5) { e.Handled = true; e.SuppressKeyPress = true; return; }
        if (KeyMap.TryGetValue(e.KeyCode, out int kc))
        {
            e.Handled = true;
            e.SuppressKeyPress = true;
            conn.SendKeycode(kc);
        }
    }

    private void OnFormKeyPress(object? sender, KeyPressEventArgs e)
    {
        if (_video != null && _video.RecentlyHandledKey) return;
        if (_addrField.Input.Focused) return;
        var conn = _connection;
        if (conn == null) return;
        char ch = e.KeyChar;
        if (ch >= 0x20 && ch != 0x7f)
        {
            e.Handled = true;
            conn.SendText(ch.ToString());
        }
    }

    // ------------------------------------------------------------------
    // Status / footer / overlay
    // ------------------------------------------------------------------

    private void ShowToastOnUi(string msg)
    {
        _toastText = msg;
        _toastUntilTicks = Stopwatch.GetTimestamp() + (long)(Stopwatch.Frequency * 2.8);
        RefreshStatus();
    }

    private void RefreshStatus()
    {
        long now = Stopwatch.GetTimestamp();
        if (_toastText.Length > 0 && now >= _toastUntilTicks) _toastText = "";

        var conn = _connection;
        var video = _video;
        bool liveVideo = video != null && video.HasVideo && conn != null;
        bool toast = _toastText.Length > 0;

        // Overlay visibility / message
        if (liveVideo)
        {
            if (_overlay.Visible) _overlay.Visible = false;
        }
        else
        {
            if (!_overlay.Visible)
            {
                _overlay.Visible = true;
                _overlay.BringToFront();
            }
            if (conn == null)
            {
                if (_stateText == "地址格式不对")
                    _overlay.SetMessage("地址格式不对", "请输入「手机 IP:8080」\n只填 IP 时默认使用 8080 端口");
                else
                    _overlay.SetMessage("等待连接", "输入手机地址并点击连接\n手机与电脑保持在同一局域网即可开始投屏");
            }
            else if (conn.Connected)
            {
                _overlay.SetMessage("正在准备画面…", "已连接到手机，等待视频流编码参数与首帧");
            }
            else
            {
                _overlay.SetMessage("正在连接手机…", _stateText);
            }
        }

        // Header status pill
        if (conn == null)
        {
            _statusPill.SetState(_stateText.StartsWith("正在连接", StringComparison.Ordinal) ? "连接中" : "未连接",
                _stateText.StartsWith("正在连接", StringComparison.Ordinal) ? StatusPillKind.Busy : StatusPillKind.Idle);
        }
        else if (liveVideo)
        {
            _statusPill.SetState("已连接", StatusPillKind.Online);
        }
        else
        {
            _statusPill.SetState(conn.Connected ? "接收画面" : "连接中", StatusPillKind.Busy);
        }

        // Footer left status
        string left = toast ? "⚠ " + _toastText : _stateText;
        if (!toast && conn != null && conn.Connected)
        {
            string cm = conn.CaptureMode;
            if (cm.Length > 0 && cm != "scrcpy" && cm != "shizuku")
                left += " · 手机不是增强模式，触控不可用";
            if (conn.AudioRoute == "phone")
                left += " · 手机端未共享音频（声音设为仅手机）";
            else if (conn.AudioFrames == 0 && conn.AudioReady)
                left += " · 等待音频数据…";
        }
        _footer.LeftText = left;
        _footer.LeftColor = toast ? Theme.Warn
            : (conn != null && conn.Connected ? Color.FromArgb(134, 239, 172) : Theme.Sub);

        // Footer right stats
        string stats = "";
        if (liveVideo && video != null && conn != null)
        {
            double elapsedMs = (now - _lastStatsTicks) * 1000.0 / Stopwatch.Frequency;
            long presented = video.PresentedFrames;
            if (elapsedMs >= 250)
            {
                double fps = (presented - _lastPresented) * 1000.0 / elapsedMs;
                _lastFps = (int)Math.Round(fps);
                _lastPresented = presented;
                _lastStatsTicks = now;
            }
            string codec = conn.Codec == "hevc" ? "H.265" : conn.Codec == "av1" ? "AV1" : "H.264";
            long rtt = conn.RttMs;
            stats = codec + " " + video.VideoWidth + "×" + video.VideoHeight +
                " · " + _lastFps.ToString(CultureInfo.InvariantCulture) + " FPS" +
                " · 解码 " + video.DecodeAvgMs.ToString("0.0", CultureInfo.InvariantCulture) + "ms" +
                " · 收→显 " + video.RecvToPresentAvgMs.ToString("0.0", CultureInfo.InvariantCulture) + "ms";
            if (rtt >= 0) stats += " · RTT " + rtt.ToString(CultureInfo.InvariantCulture) + "ms";
            if (_muted) stats += " · 静音";
            long lost = video.OverwrittenFrames + conn.DroppedFrames;
            if (lost > 0) stats += " · 丢 " + lost.ToString(CultureInfo.InvariantCulture);
            if (toast || _fullscreen) stats = "";
        }
        _footer.RightText = stats;
    }

    // ------------------------------------------------------------------
    // Settings / diagnostics
    // ------------------------------------------------------------------

    private sealed class Settings
    {
        public string Address { get; set; } = "";
        public int Codec { get; set; }
        public bool Mute { get; set; }
    }

    private void LoadSettings()
    {
        _loadingSettings = true;
        try
        {
            if (File.Exists(_settingsPath))
            {
                var s = JsonSerializer.Deserialize<Settings>(File.ReadAllText(_settingsPath));
                if (s != null)
                {
                    _addrField.Input.Text = s.Address ?? "";
                    if (s.Codec >= 0 && s.Codec <= 2) _codecIndex = s.Codec;
                    _muted = s.Mute;
                }
            }
        }
        catch { }
        _loadingSettings = false;
    }

    private void SaveSettings()
    {
        if (_loadingSettings) return;
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_settingsPath)!);
            var s = new Settings { Address = _addrField.Input.Text.Trim(), Codec = _codecIndex, Mute = _muted };
            File.WriteAllText(_settingsPath, JsonSerializer.Serialize(s));
        }
        catch { }
    }

    public static string LogPath => Path.Combine(
        Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
        "LanMirrorClient", "client.log");

    public static void LogLine(string msg)
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(LogPath)!);
            File.AppendAllText(LogPath, DateTime.Now.ToString("yyyy-MM-dd HH:mm:ss.fff ") + msg + Environment.NewLine);
        }
        catch { }
    }
}