using System.Diagnostics;
using System.Drawing;
using System.Globalization;
using System.Text.Json;
using System.Windows.Forms;
using LanMirrorClient.Core;
using LanMirrorClient.Native;

namespace LanMirrorClient;

public sealed class MainForm : Form
{
    private readonly Panel _topPanel;
    private readonly Panel _videoPanel;
    private readonly StatusStrip _statusBar;
    private readonly ToolStripStatusLabel _statusLeft;
    private readonly ToolStripStatusLabel _statusRight;
    private readonly TextBox _addrBox;
    private readonly ComboBox _codecBox;
    private readonly Button _connectBtn;
    private readonly Button _screenBtn;
    private readonly Button _fullBtn;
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

    private bool _fullscreen;
    private FormBorderStyle _prevBorder;
    private FormWindowState _prevState;
    private Rectangle _prevBounds;
    private int _lastOrientation;

    private long _lastStatsTicks;
    private long _lastPresented;
    private int _lastFps;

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
        Text = "LanMirror 轻客户端";
        StartPosition = FormStartPosition.CenterScreen;
        BackColor = Color.FromArgb(11, 18, 32);
        ForeColor = Color.FromArgb(226, 232, 240);
        Font = new Font("Microsoft YaHei UI", 9F, FontStyle.Regular, GraphicsUnit.Point);
        AutoScaleMode = AutoScaleMode.Dpi;
        AutoScaleDimensions = new SizeF(96F, 96F);
        KeyPreview = true;
        MinimumSize = new Size(360, 520);
        ClientSize = new Size(460, 880);
        DoubleBuffered = true;

        _settingsPath = Path.Combine(
            Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
            "LanMirrorClient", "settings.json");

        _topPanel = new Panel
        {
            Dock = DockStyle.Top,
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            BackColor = Color.FromArgb(15, 23, 42),
            Padding = new Padding(10, 7, 10, 6)
        };
        var stack = new TableLayoutPanel
        {
            Dock = DockStyle.Top,
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            ColumnCount = 1,
            RowCount = 2,
            Margin = Padding.Empty,
            Padding = Padding.Empty,
            BackColor = Color.Transparent
        };
        stack.ColumnStyles.Add(new ColumnStyle(SizeType.Percent, 100F));
        stack.RowStyles.Add(new RowStyle(SizeType.AutoSize));
        stack.RowStyles.Add(new RowStyle(SizeType.AutoSize));

        var row1 = new FlowLayoutPanel
        {
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            WrapContents = true,
            FlowDirection = FlowDirection.LeftToRight,
            Margin = new Padding(0, 0, 0, 3),
            Padding = Padding.Empty,
            BackColor = Color.Transparent
        };
        var row2 = new FlowLayoutPanel
        {
            AutoSize = true,
            AutoSizeMode = AutoSizeMode.GrowAndShrink,
            WrapContents = true,
            Margin = Padding.Empty,
            Padding = Padding.Empty,
            BackColor = Color.Transparent
        };

        var addrLabel = new Label
        {
            Text = "地址", AutoSize = true, ForeColor = Color.FromArgb(148, 163, 184),
            Margin = new Padding(0, 6, 4, 0), BackColor = Color.Transparent
        };
        _addrBox = new TextBox
        {
            Width = 150, BorderStyle = BorderStyle.FixedSingle,
            BackColor = Color.FromArgb(11, 18, 32), ForeColor = Color.FromArgb(241, 245, 249),
            PlaceholderText = "手机 IP:8080", Margin = new Padding(0, 2, 8, 4)
        };
        _addrBox.KeyDown += (_, e) =>
        {
            if (e.KeyCode == Keys.Enter)
            {
                e.SuppressKeyPress = true;
                e.Handled = true;
                BeginConnect();
            }
        };

        _connectBtn = MakeButton("连接", 60, primary: true);
        _connectBtn.Click += (_, _) => { ToggleConnect(); FocusVideo(); };
        _connectBtn.Margin = new Padding(0, 1, 8, 4);

        var codecLabel = new Label
        {
            Text = "编码", AutoSize = true, ForeColor = Color.FromArgb(148, 163, 184),
            Margin = new Padding(0, 6, 4, 0), BackColor = Color.Transparent
        };
        _codecBox = new ComboBox
        {
            Width = 112, DropDownStyle = ComboBoxStyle.DropDownList,
            BackColor = Color.FromArgb(11, 18, 32), ForeColor = Color.FromArgb(241, 245, 249),
            FlatStyle = FlatStyle.Flat, Margin = new Padding(0, 2, 0, 4)
        };
        _codecBox.Items.AddRange(new object[] { "自动 (H.264)", "H.264", "H.265" });
        _codecBox.SelectedIndex = 0;
        _codecBox.SelectedIndexChanged += (_, _) =>
        {
            if (_loadingSettings) return;
            SaveSettings();
            if (_connection != null) BeginConnect();
        };

        row1.Controls.Add(addrLabel);
        row1.Controls.Add(_addrBox);
        row1.Controls.Add(_connectBtn);
        row1.Controls.Add(codecLabel);
        row1.Controls.Add(_codecBox);

        var backBtn = MakeButton("返回", 46);
        backBtn.Click += (_, _) => { Nav("back"); FocusVideo(); };
        var homeBtn = MakeButton("主页", 46);
        homeBtn.Click += (_, _) => { Nav("home"); FocusVideo(); };
        var recentBtn = MakeButton("任务", 46);
        recentBtn.Click += (_, _) => { Nav("recents"); FocusVideo(); };
        _screenBtn = MakeButton("熄屏", 46);
        _screenBtn.Click += (_, _) => { ToggleScreen(); FocusVideo(); };
        var textBtn = MakeButton("输入文字", 68);
        textBtn.Click += (_, _) => { OpenTextDialog(); FocusVideo(); };
        _fullBtn = MakeButton("全屏", 46);
        _fullBtn.Click += (_, _) => { ToggleFullscreen(); FocusVideo(); };

        foreach (var b in new[] { backBtn, homeBtn, recentBtn, _screenBtn, textBtn, _fullBtn })
        {
            b.Margin = new Padding(0, 0, 4, 0);
            row2.Controls.Add(b);
        }
        backBtn.Margin = new Padding(0, 0, 4, 0);

        stack.Controls.Add(row1, 0, 0);
        stack.Controls.Add(row2, 0, 1);
        _topPanel.Controls.Add(stack);

        _statusBar = new StatusStrip
        {
            Dock = DockStyle.Bottom,
            BackColor = Color.FromArgb(11, 18, 32),
            ForeColor = Color.FromArgb(203, 213, 225),
            SizingGrip = false,
            Padding = new Padding(8, 0, 8, 0),
            Renderer = new DarkStatusRenderer()
        };
        _statusLeft = new ToolStripStatusLabel
        {
            Text = "未连接", ForeColor = Color.FromArgb(203, 213, 225),
            TextAlign = ContentAlignment.MiddleLeft, Spring = false
        };
        _statusRight = new ToolStripStatusLabel
        {
            Text = "", ForeColor = Color.FromArgb(148, 163, 184),
            TextAlign = ContentAlignment.MiddleRight, Spring = true
        };
        _statusBar.Items.Add(_statusLeft);
        _statusBar.Items.Add(_statusRight);

        _videoPanel = new Panel
        {
            Dock = DockStyle.Fill,
            BackColor = Color.Black,
            TabStop = false
        };

        Controls.Add(_videoPanel);
        Controls.Add(_statusBar);
        Controls.Add(_topPanel);

        _tips.SetToolTip(_videoPanel,
            "左键点击/拖动 = 触控\n右键 = 返回，中键 = 主页，滚轮 = 滑动\nF11 = 全屏，Esc = 返回，Ctrl+V = 粘贴文字");

        _statsTimer = new System.Windows.Forms.Timer { Interval = 400 };
        _statsTimer.Tick += (_, _) => RefreshStatus();
        _statsTimer.Start();
        _lastStatsTicks = Stopwatch.GetTimestamp();

        LoadSettings();

        Shown += OnFormShown;
        FormClosing += OnFormClosing;
        KeyDown += OnFormKeyDown;
        KeyPress += OnFormKeyPress;
        Resize += (_, _) => _video?.PollEvents();
    }

    private static Button MakeButton(string text, int width, bool primary = false)
    {
        var b = new NoFocusButton
        {
            Text = text,
            Width = width,
            Height = 28,
            FlatStyle = FlatStyle.Flat,
            BackColor = primary ? Color.FromArgb(16, 185, 129) : Color.FromArgb(30, 41, 59),
            ForeColor = primary ? Color.FromArgb(5, 46, 34) : Color.FromArgb(226, 232, 240),
            TabStop = false,
            UseVisualStyleBackColor = false,
            Padding = Padding.Empty,
            AutoSize = false
        };
        b.FlatAppearance.BorderSize = primary ? 0 : 1;
        b.FlatAppearance.BorderColor = Color.FromArgb(51, 65, 85);
        b.FlatAppearance.MouseOverBackColor = primary ? Color.FromArgb(52, 211, 153) : Color.FromArgb(51, 65, 85);
        b.FlatAppearance.MouseDownBackColor = primary ? Color.FromArgb(5, 150, 105) : Color.FromArgb(71, 85, 105);
        return b;
    }

    protected override void OnHandleCreated(EventArgs e)
    {
        base.OnHandleCreated(e);
        TryEnableDarkTitleBar();
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    private void OnFormShown(object? sender, EventArgs e)
    {
        try
        {
            _video = new SdlVideoHost(this, _videoPanel, _pool);
            _video.OnTouch = (phase, nx, ny) => _connection?.SendTouch(phase, nx, ny);
            _video.OnKeyAction = action => Nav(action);
            _video.OnSwipe = (x1, y1, x2, y2, ms) => _connection?.SendSwipe(x1, y1, x2, y2, ms);
            _video.OnKeycode = kc => _connection?.SendKeycode(kc);
            _video.OnText = text => _connection?.SendText(text);
            _video.OnToggleFullscreen = ToggleFullscreen;
            _video.OnPaste = PasteClipboard;
            _video.OnVideoSizeChanged = OnVideoSizeChanged;
            _video.Initialize();
            Application.Idle += OnApplicationIdle;
            _appIdleHooked = true;
        }
        catch (Exception ex)
        {
            LogLine("SDL init failed: " + ex);
            MessageBox.Show(this,
                "无法初始化视频渲染：" + ex.Message +
                "\n\n请确认 SDL2.dll 与 FFmpeg 的 DLL 和 LanMirrorClient.exe 在同一目录。",
                "LanMirror 轻客户端", MessageBoxButtons.OK, MessageBoxIcon.Error);
            BeginInvoke(Close);
            return;
        }

        if (_addrBox.Text.Trim().Length > 0)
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
        if (!TryParseAddress(_addrBox.Text, out string host, out int port))
        {
            _stateText = "地址格式不对，请输入 手机IP:8080";
            _addrBox.Focus();
            _addrBox.SelectAll();
            return;
        }
        string codec = _codecBox.SelectedIndex == 2 ? "hevc" : "avc";
        _lastOrientation = 0;
        _lastPresented = 0;
        _lastFps = 0;
        _lastStatsTicks = Stopwatch.GetTimestamp();
        _screenOff = false;
        _screenBtn.Text = "熄屏";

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
            OnConfig = (codecName, w, h) => PostIfCurrent(conn, () =>
            {
                // Target fps is not in OnConfig; leave measured FPS as truth.
            })
        };
        conn = new PhoneConnection(host, port, codec, _pool, callbacks);
        _connection = conn;
        _connectBtn.Text = "断开";
        _connectBtn.BackColor = Color.FromArgb(239, 68, 68);
        _connectBtn.ForeColor = Color.White;
        _connectBtn.FlatAppearance.MouseOverBackColor = Color.FromArgb(248, 113, 113);
        _stateText = "正在连接 " + host + ":" + port + "…";
        _addrBox.Text = host + ":" + port;
        SaveSettings();
        LogLine("connect " + host + ":" + port + " codec=" + codec);
        conn.Start();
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
        _video?.ClearPending();
        _connectBtn.Text = "连接";
        _connectBtn.BackColor = Color.FromArgb(16, 185, 129);
        _connectBtn.ForeColor = Color.FromArgb(5, 46, 34);
        _connectBtn.FlatAppearance.MouseOverBackColor = Color.FromArgb(52, 211, 153);
        _stateText = state;
        _statusRight.Text = "";
        _screenOff = false;
        _screenBtn.Text = "熄屏";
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
        _screenBtn.Text = _screenOff ? "亮屏" : "熄屏";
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
            MinimizeBox = false, MaximizeBox = false, ShowInTaskbar = false,
            BackColor = Color.FromArgb(15, 23, 42), ForeColor = Color.FromArgb(226, 232, 240),
            Font = Font, ClientSize = new Size(360, 96)
        };
        var tb = new TextBox
        {
            Left = 12, Top = 12, Width = 336,
            BackColor = Color.FromArgb(11, 18, 32), ForeColor = Color.White,
            BorderStyle = BorderStyle.FixedSingle
        };
        var ok = MakeButton("发送", 64, primary: true);
        ok.Left = 284; ok.Top = 52;
        var cancel = MakeButton("取消", 64);
        cancel.Left = 214; cancel.Top = 52;
        cancel.DialogResult = DialogResult.Cancel;
        ok.Click += (_, _) => { dlg.DialogResult = DialogResult.OK; };
        dlg.AcceptButton = ok;
        dlg.CancelButton = cancel;
        dlg.Controls.Add(tb);
        dlg.Controls.Add(ok);
        dlg.Controls.Add(cancel);
        dlg.Shown += (_, _) => tb.Focus();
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
        int extra = Math.Max(80, Height - _videoPanel.Height);
        double maxVidW = vw > vh ? wa.Width * 0.86 : Math.Min(wa.Width * 0.55, 620);
        double maxVidH = Math.Max(240, wa.Height * 0.90 - extra);
        double scale = Math.Min(maxVidW / vw, maxVidH / vh);
        int cw = Math.Max(340, (int)Math.Round(vw * scale));
        int ch = Math.Max(240, (int)Math.Round(vh * scale));
        int bars = _topPanel.Height + _statusBar.Height;
        ClientSize = new Size(cw, ch + bars);
        int outerW = Width, outerH = Height;
        int x = wa.Left + Math.Max(0, (wa.Width - outerW) / 2);
        int y = wa.Top + Math.Max(0, (wa.Height - outerH) / 2);
        Location = new Point(x, y);
    }

    private void ToggleFullscreen()
    {
        if (!_fullscreen)
        {
            _prevBorder = FormBorderStyle;
            _prevState = WindowState;
            _prevBounds = Bounds;
            _topPanel.Visible = false;
            _statusBar.Visible = false;
            FormBorderStyle = FormBorderStyle.None;
            WindowState = FormWindowState.Normal;
            var scr = Screen.FromControl(this);
            Bounds = scr.Bounds;
            _fullscreen = true;
            _fullBtn.Text = "退出全屏";
        }
        else
        {
            _topPanel.Visible = true;
            _statusBar.Visible = true;
            FormBorderStyle = _prevBorder;
            WindowState = FormWindowState.Normal;
            Bounds = _prevBounds;
            if (_prevState == FormWindowState.Maximized) WindowState = FormWindowState.Maximized;
            _fullscreen = false;
            _fullBtn.Text = "全屏";
        }
        Activate();
        FocusVideo();
        _video?.PollEvents();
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
        if (e.KeyCode == Keys.F11)
        {
            e.Handled = true;
            e.SuppressKeyPress = true;
            ToggleFullscreen();
            return;
        }
        if (_addrBox.Focused) return;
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
        if (_addrBox.Focused) return;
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
    // Status bar / toast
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
        bool toast = _toastText.Length > 0;
        string left = toast ? "⚠ " + _toastText : _stateText;
        if (!toast && conn != null && conn.Connected)
        {
            string cm = conn.CaptureMode;
            if (cm.Length > 0 && cm != "scrcpy" && cm != "shizuku")
                left += " · 手机不是增强模式，触控不可用";
        }
        if (_statusLeft.Text != left) _statusLeft.Text = left;
        Color leftColor = toast ? Color.FromArgb(251, 191, 36)
            : (conn != null && conn.Connected ? Color.FromArgb(134, 239, 172) : Color.FromArgb(203, 213, 225));
        if (_statusLeft.ForeColor != leftColor) _statusLeft.ForeColor = leftColor;

        if (video != null && video.HasVideo && conn != null)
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
            string stats = codec + " " + video.VideoWidth + "×" + video.VideoHeight +
                " · " + _lastFps.ToString(CultureInfo.InvariantCulture) + " FPS" +
                " · 解码 " + video.DecodeAvgMs.ToString("0.0", CultureInfo.InvariantCulture) + " ms" +
                " · 收→显 " + video.RecvToPresentAvgMs.ToString("0.0", CultureInfo.InvariantCulture) + " ms";
            if (rtt >= 0) stats += " · RTT " + rtt.ToString(CultureInfo.InvariantCulture) + " ms";
            long lost = video.OverwrittenFrames + conn!.DroppedFrames;
            if (lost > 0) stats += " · 丢 " + lost.ToString(CultureInfo.InvariantCulture);
            if (_fullscreen) stats = ""; // bars are hidden in fullscreen
            if (_statusRight.Text != stats) _statusRight.Text = stats;
        }
        else
        {
            var sr = _statusRight;
            if (sr != null && !string.IsNullOrEmpty(sr.Text)) sr.Text = "";
        }
    }

    // ------------------------------------------------------------------
    // Settings / diagnostics
    // ------------------------------------------------------------------

    private sealed class Settings
    {
        public string Address { get; set; } = "";
        public int Codec { get; set; }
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
                    _addrBox.Text = s.Address ?? "";
                    if (s.Codec >= 0 && s.Codec < _codecBox.Items.Count) _codecBox.SelectedIndex = s.Codec;
                }
            }
        }
        catch { }
        _loadingSettings = false;
    }

    private void SaveSettings()
    {
        try
        {
            Directory.CreateDirectory(Path.GetDirectoryName(_settingsPath)!);
            var s = new Settings { Address = _addrBox.Text.Trim(), Codec = _codecBox.SelectedIndex };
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

    // DWM dark title bar on Windows 10 1809+ / Windows 11.
    [System.Runtime.InteropServices.DllImport("dwmapi.dll")]
    private static extern int DwmSetWindowAttribute(IntPtr hwnd, int attr, ref int value, int size);

    private void TryEnableDarkTitleBar()
    {
        try
        {
            int dark = 1;
            // 20 = DWMWA_USE_IMMERSIVE_DARK_MODE (Win10 2004+), 19 = older builds.
            if (DwmSetWindowAttribute(Handle, 20, ref dark, sizeof(int)) != 0)
                DwmSetWindowAttribute(Handle, 19, ref dark, sizeof(int));
        }
        catch { }
    }

    private sealed class NoFocusButton : Button
    {
        public NoFocusButton()
        {
            SetStyle(ControlStyles.Selectable, false);
            SetStyle(ControlStyles.UserMouse, true);
        }
    }

    private sealed class DarkStatusRenderer : ToolStripProfessionalRenderer
    {
        public DarkStatusRenderer() : base(new DarkColors()) { RoundedEdges = false; }
        protected override void OnRenderToolStripBackground(ToolStripRenderEventArgs e)
        {
            using var b = new SolidBrush(Color.FromArgb(11, 18, 32));
            e.Graphics.FillRectangle(b, e.AffectedBounds);
        }
        protected override void OnRenderToolStripBorder(ToolStripRenderEventArgs e) { }
    }

    private sealed class DarkColors : ProfessionalColorTable
    {
        public override Color StatusStripGradientBegin => Color.FromArgb(11, 18, 32);
        public override Color StatusStripGradientEnd => Color.FromArgb(11, 18, 32);
        public override Color ToolStripBorder => Color.FromArgb(11, 18, 32);
    }
}
