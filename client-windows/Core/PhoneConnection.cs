using System.Buffers;
using System.Diagnostics;
using System.Globalization;
using System.Net.Http;
using System.Net.WebSockets;
using System.Text;
using System.Text.Json;

namespace LanMirrorClient.Core;

public sealed class ConnectionCallbacks
{
    /// <summary>Called on the network/decode thread with a leased pooled frame.</summary>
    public Action<YuvFrame>? OnFrame;
    /// <summary>Called on a background thread with a stable status string.</summary>
    public Action<string>? OnStatus;
    /// <summary>Called on a background thread with a transient error/toast string.</summary>
    public Action<string>? OnToast;
    public Action<string, int, int>? OnConfig;
}

/// <summary>
/// One client session: WebSocket video receiver + FFmpeg decode + ordered,
/// coalescing control channel. Reconnects automatically until disposed.
/// </summary>
public sealed class PhoneConnection : IDisposable
{
    private static readonly HttpClient Http = CreateHttpClient();
    private static readonly UTF8Encoding Utf8 = new UTF8Encoding(false);

    private readonly string _host;
    private readonly int _port;
    private readonly string _codec; // avc | hevc | av1
    private readonly FramePool _pool;
    private readonly ConnectionCallbacks _cb;
    private readonly CancellationTokenSource _cts = new();
    private readonly VideoDecoder _decoder = new();
    private readonly AudioDecoder _audioDecoder = new();
    private readonly AudioPlayer? _audioOut;

    private readonly object _ctrlLock = new();
    private readonly Queue<string> _urgent = new();
    private readonly SemaphoreSlim _ctrlSignal = new(0, 1);
    private string? _pendingMove;
    private long _apiSeq;

    private volatile RawWebSocket? _link;
    private volatile WebSocket? _ws;
    private Task? _sessionTask;

    private byte[] _csd = Array.Empty<byte>();
    private byte[] _combine = new byte[256 * 1024];
    private bool _needKey = true;
    private long _lastKeyRequestTicks;
    private long _lastToastTicks;
    private string _lastToast = "";
    private bool _disposed;

    // Stats (read by UI timer)
    public long DecodedFrames => Interlocked.Read(ref _decodedFrames);
    public long DroppedFrames => Interlocked.Read(ref _droppedFrames);
    public long RttMs => Interlocked.Read(ref _rttMs);
    public string CaptureMode => _captureMode;
    public string AudioRoute => _audioRoute;
    public long AudioFrames => Interlocked.Read(ref _audioFrames);
    public bool AudioReady => _audioDecoder.IsConfigured;
    public string LastError { get; private set; } = "";
    public bool Connected { get; private set; }
    public int VideoWidth => _videoWidth;
    public int VideoHeight => _videoHeight;

    private long _decodedFrames;
    private long _audioFrames;
    private volatile string _audioRoute = "";
    private long _droppedFrames;
    private long _rttMs = -1;
    private volatile string _captureMode = "";
    private volatile int _videoWidth;
    private volatile int _videoHeight;
    private int _reportedW;
    private int _reportedH;
    private int _gotConfig;
    private int _gotFrame;

    private static HttpClient CreateHttpClient()
    {
        var handler = new SocketsHttpHandler
        {
            ConnectTimeout = TimeSpan.FromMilliseconds(1500),
            PooledConnectionIdleTimeout = TimeSpan.FromSeconds(30),
            UseProxy = false
        };
        return new HttpClient(handler) { Timeout = TimeSpan.FromSeconds(2) };
    }

    public PhoneConnection(string host, int port, string codec, FramePool pool, ConnectionCallbacks cb,
        AudioPlayer? audioOut = null)
    {
        _host = host;
        _port = port;
        _codec = codec;
        _pool = pool;
        _cb = cb;
        _audioOut = audioOut;
        _decoder.Configure(codec == "hevc" ? "hevc" : codec == "av1" ? "av1" : "avc", 0, 0);
    }

    public string BaseUrl => $"http://{_host}:{_port}";
    public string Codec => _codec;

    public void Start()
    {
        _sessionTask = Task.Run(() => SessionLoopAsync(_cts.Token));
    }

    private async Task SessionLoopAsync(CancellationToken outer)
    {
        int failures = 0;
        try
        {
        while (!outer.IsCancellationRequested)
        {
            using var connCts = CancellationTokenSource.CreateLinkedTokenSource(outer);
            RawWebSocket? link = null;
            WebSocket? ws = null;
            Task? controlTask = null;
            Task? watchdogTask = null;
            Task? pingTask = null;
            try
            {
                ReportStatus(failures == 0 ? "正在连接…" : "正在重连…");
                lock (_ctrlLock) { _urgent.Clear(); _pendingMove = null; }
                _csd = Array.Empty<byte>();
                _audioRoute = "";
                _needKey = true;
                Interlocked.Exchange(ref _gotConfig, 0);
                Interlocked.Exchange(ref _gotFrame, 0);
                _videoWidth = 0;
                _videoHeight = 0;
                _reportedW = 0;
                _reportedH = 0;

                using (var connectTimeout = CancellationTokenSource.CreateLinkedTokenSource(connCts.Token))
                {
                    connectTimeout.CancelAfter(6000);
                    // Raw TCP socket with TCP_NODELAY: touch packets leave the
                    // host immediately instead of waiting for delayed ACKs.
                    link = await RawWebSocket.ConnectAsync(_host, _port, "/ws/" + _codec + "?ll=1",
                        connectTimeout.Token).ConfigureAwait(false);
                }
                ws = link.Socket;
                _link = link;
                _ws = ws;
                Connected = true;
                failures = 0;
                RequestKeyframe(true);
                controlTask = Task.Run(() => ControlLoopAsync(ws, connCts.Token));
                watchdogTask = Task.Run(() => WatchdogAsync(ws, connCts.Token));
                pingTask = Task.Run(() => PingLoopAsync(connCts.Token));
                ReportStatus("已连接，等待编码参数…");

                await ReceiveLoopAsync(ws, connCts.Token).ConfigureAwait(false);
                if (!outer.IsCancellationRequested)
                {
                    ReportStatus("连接已断开，正在重连…");
                }
            }
            catch (OperationCanceledException) when (outer.IsCancellationRequested)
            {
                break;
            }
            catch (Exception ex)
            {
                failures++;
                LastError = ShortError(ex);
                if (!outer.IsCancellationRequested)
                {
                    ReportStatus("连接中断：" + LastError + " · 重试中…");
                }
            }
            finally
            {
                Connected = false;
                if (_ws == ws) _ws = null;
                if (_link == link) _link = null;
                try { connCts.Cancel(); } catch { }
                lock (_ctrlLock) { _urgent.Clear(); _pendingMove = null; }
                try { link?.Abort(); } catch { }
                try { if (ws != null) { ws.Abort(); } } catch { }
                try { link?.Dispose(); } catch { }
                try { ws?.Dispose(); } catch { }
                try { if (controlTask != null) await Task.WhenAny(controlTask, Task.Delay(300)).ConfigureAwait(false); } catch { }
                // Return the decoder to a clean state for the next connection.
                _decoder.Configure(_codec == "hevc" ? "hevc" : _codec == "av1" ? "av1" : "avc", 0, 0);
            }

            if (outer.IsCancellationRequested) break;
            int delay = failures <= 1 ? 700 : 1600;
            try { await Task.Delay(delay, outer).ConfigureAwait(false); } catch { break; }
        }
        ReportStatus("已断开");
        }
        finally
        {
            // Safe decoder teardown: only this session loop touches the decoders.
            try { _decoder.Dispose(); } catch { }
            try { _audioDecoder.Dispose(); } catch { }
        }
    }

    private async Task ReceiveLoopAsync(WebSocket ws, CancellationToken ct)
    {
        byte[] buf = new byte[4 * 1024 * 1024];
        MemoryStream? spill = null;
        while (!ct.IsCancellationRequested && ws.State == WebSocketState.Open)
        {
            int count = 0;
            WebSocketMessageType messageType = WebSocketMessageType.Binary;
            spill?.SetLength(0);
            try
            {
                while (true)
                {
                    ValueWebSocketReceiveResult r;
                    if (spill == null)
                    {
                        r = await ws.ReceiveAsync(new Memory<byte>(buf, count, buf.Length - count), ct).ConfigureAwait(false);
                        count += r.Count;
                        messageType = r.MessageType;
                        if (r.EndOfMessage) break;
                        if (count >= buf.Length)
                        {
                            spill = new MemoryStream(8 * 1024 * 1024);
                            spill.Write(buf, 0, count);
                        }
                    }
                    else
                    {
                        r = await ws.ReceiveAsync(new Memory<byte>(buf), ct).ConfigureAwait(false);
                        messageType = r.MessageType;
                        spill.Write(buf, 0, r.Count);
                        if (r.EndOfMessage) break;
                    }
                }
            }
            catch (OperationCanceledException) { throw; }
            catch (WebSocketException) { break; }
            catch (ObjectDisposedException) { break; }
            catch (IOException) { break; }

            if (messageType == WebSocketMessageType.Close)
            {
                break;
            }
            byte[] data = spill != null ? spill.GetBuffer() : buf;
            int dataCount = spill != null ? (int)spill.Length : count;
            if (dataCount <= 0) continue;
            if (messageType == WebSocketMessageType.Text)
            {
                string text = Encoding.UTF8.GetString(data, 0, dataCount);
                HandleText(text);
                continue;
            }
            if (messageType == WebSocketMessageType.Binary)
            {
                HandleBinary(data, dataCount);
            }
        }
    }

    private void HandleBinary(byte[] data, int count)
    {
        if (count < 10) return;
        byte b0 = data[0];
        if ((b0 & 2) != 0)
        {
            HandleAudio(data, count, b0);
            return;
        }
        bool key = (b0 & 1) != 0;
        long pts = 0;
        for (int i = 1; i <= 8; i++) pts = (pts << 8) | data[i];
        long recvTicks = Stopwatch.GetTimestamp();
        if (!_decoder.IsConfigured) return;
        if (_needKey && !key)
        {
            Interlocked.Increment(ref _droppedFrames);
            RequestKeyframe(false);
            return;
        }
        int payloadOffset = 9;
        int payloadLen = count - 9;
        int slot = _pool.Rent();
        if (slot < 0)
        {
            Interlocked.Increment(ref _droppedFrames);
            _needKey = true;
            RequestKeyframe(false);
            return;
        }
        int w = 0, h = 0;
        bool got = false;
        try
        {
            if (key && _csd.Length > 0)
            {
                int total = _csd.Length + payloadLen;
                if (_combine.Length < total) _combine = new byte[Math.Max(total, _combine.Length * 2)];
                Buffer.BlockCopy(_csd, 0, _combine, 0, _csd.Length);
                Buffer.BlockCopy(data, payloadOffset, _combine, _csd.Length, payloadLen);
                got = _decoder.Decode(_combine, 0, total, pts, true, _pool.Ptr(slot), _pool.Capacity, out w, out h);
            }
            else
            {
                got = _decoder.Decode(data, payloadOffset, payloadLen, pts, key, _pool.Ptr(slot), _pool.Capacity, out w, out h);
            }
        }
        catch (Exception ex)
        {
            LastError = ShortError(ex);
            _pool.Return(slot);
            ReportToast("解码异常：" + LastError);
            return;
        }
        if (!got)
        {
            _pool.Return(slot);
            if (key && _decoder.LastError.Length > 0) ReportToast(_decoder.LastError);
            return;
        }
        _needKey = false;
        long readyTicks = Stopwatch.GetTimestamp();
        Interlocked.Exchange(ref _gotFrame, 2);
        _videoWidth = w;
        _videoHeight = h;
        if (w != _reportedW || h != _reportedH)
        {
            _reportedW = w;
            _reportedH = h;
            ReportStatus("已连接 · " + (CodecName() + " " + w + "×" + h));
        }
        Interlocked.Increment(ref _decodedFrames);
        var frame = new YuvFrame
        {
            Slot = slot, Width = w, Height = h,
            Seq = Interlocked.Read(ref _decodedFrames),
            RecvTicks = recvTicks, ReadyTicks = readyTicks,
            DecodeMs = (readyTicks - recvTicks) * 1000.0 / Stopwatch.Frequency
        };
        _cb.OnFrame?.Invoke(frame);
    }

    private string CodecName() => _codec == "hevc" ? "H.265" : _codec == "av1" ? "AV1" : "H.264";

    private void HandleAudio(byte[] data, int count, byte b0)
    {
        int payloadOffset = 9;
        int payloadLen = count - payloadOffset;
        if (payloadLen <= 0) return;
        // Bit0 marks the codec config; older phone builds also set it on audio
        // keyframes, so only a short AudioSpecificConfig counts as config.
        bool config = (b0 & 1) != 0 && payloadLen <= 8;
        try
        {
            if (config)
            {
                byte[] csd = new byte[payloadLen];
                Buffer.BlockCopy(data, payloadOffset, csd, 0, payloadLen);
                if (_audioDecoder.Configure(csd)) _audioRoute = "on";
                return;
            }
            if (!_audioDecoder.IsConfigured) return;
            if (!_audioDecoder.Decode(data, payloadOffset, payloadLen, out IntPtr pcm, out int pcmBytes)) return;
            Interlocked.Increment(ref _audioFrames);
            _audioOut?.Enqueue(pcm, pcmBytes);
        }
        catch
        {
            // Audio is best-effort: never break the video pipeline because of it.
        }
    }

    private void HandleText(string text)
    {
        if (string.IsNullOrEmpty(text)) return;
        try
        {
            using var doc = JsonDocument.Parse(text);
            var root = doc.RootElement;
            if (root.ValueKind != JsonValueKind.Object) return;
            string type = root.TryGetProperty("type", out var tv) ? tv.GetString() ?? "" : "";
            if (type == "config")
            {
                string codec = root.TryGetProperty("codec", out var cv) ? cv.GetString() ?? _codec : _codec;
                int width = root.TryGetProperty("width", out var wv) ? wv.GetInt32() : 0;
                int height = root.TryGetProperty("height", out var hv) ? hv.GetInt32() : 0;
                byte[] c0 = root.TryGetProperty("csd0", out var c0v) && c0v.ValueKind == JsonValueKind.String
                    ? SafeB64(c0v.GetString()) : Array.Empty<byte>();
                byte[] c1 = root.TryGetProperty("csd1", out var c1v) && c1v.ValueKind == JsonValueKind.String
                    ? SafeB64(c1v.GetString()) : Array.Empty<byte>();
                if (!_decoder.Configure(codec, width, height))
                {
                    ReportToast(_decoder.LastError);
                    LastError = _decoder.LastError;
                    return;
                }
                byte[] csd = new byte[c0.Length + c1.Length];
                Buffer.BlockCopy(c0, 0, csd, 0, c0.Length);
                Buffer.BlockCopy(c1, 0, csd, c0.Length, c1.Length);
                _csd = csd;
                _needKey = true;
                Interlocked.Exchange(ref _gotConfig, 1);
                if (Volatile.Read(ref _gotFrame) == 0) Interlocked.Exchange(ref _gotFrame, 1);
                _videoWidth = width;
                _videoHeight = height;
                LastError = "";
                _cb.OnConfig?.Invoke(codec, width, height);
                RequestKeyframe(true);
                // The first frame status arrives from HandleBinary.
                // Report decode format early so the UI can show progress.
            }
            else if (type == "error")
            {
                string msg = root.TryGetProperty("message", out var mv) ? mv.GetString() ?? "编码器不可用" : "编码器不可用";
                LastError = msg;
                ReportToast(msg);
                try { _ws?.Abort(); } catch { }
            }
            else if (type == "apiResult")
            {
                if (root.TryGetProperty("result", out var res) && res.ValueKind == JsonValueKind.Object)
                {
                    bool ok = !res.TryGetProperty("ok", out var okv) || okv.ValueKind != JsonValueKind.False;
                    if (!ok)
                    {
                        string err = res.TryGetProperty("error", out var ev) ? ev.GetString() ?? "" : "";
                        string msg = res.TryGetProperty("message", out var mv) ? mv.GetString() ?? "" : err;
                        if (msg.Length == 0) msg = err;
                        ReportToast("操控失败：" + msg);
                    }
                }
            }
        }
        catch { }
    }

    private static byte[] SafeB64(string? s)
    {
        if (string.IsNullOrEmpty(s)) return Array.Empty<byte>();
        try { return Convert.FromBase64String(s); } catch { return Array.Empty<byte>(); }
    }

    private async Task WatchdogAsync(WebSocket ws, CancellationToken ct)
    {
        try
        {
            await Task.Delay(9000, ct).ConfigureAwait(false);
            if (ct.IsCancellationRequested) return;
            if (Interlocked.CompareExchange(ref _gotConfig, 0, 0) == 0)
            {
                ReportToast("等待编码参数超时");
                try { ws.Abort(); } catch { }
            }
            else if (Interlocked.CompareExchange(ref _gotFrame, 0, 0) < 2)
            {
                // Config arrived but no frame yet: ask again and give it one more window.
                RequestKeyframe(true);
                await Task.Delay(5000, ct).ConfigureAwait(false);
                if (Interlocked.CompareExchange(ref _gotFrame, 0, 0) < 2)
                {
                    ReportToast("等待首帧超时");
                    try { ws.Abort(); } catch { }
                }
            }
        }
        catch { }
    }

    private async Task ControlLoopAsync(WebSocket ws, CancellationToken ct)
    {
        while (!ct.IsCancellationRequested && ws.State == WebSocketState.Open)
        {
            string? msg = null;
            lock (_ctrlLock)
            {
                if (_urgent.Count > 0)
                {
                    msg = _urgent.Dequeue();
                }
                else if (_pendingMove != null)
                {
                    msg = _pendingMove;
                    _pendingMove = null;
                }
            }
            if (msg == null)
            {
                try { await _ctrlSignal.WaitAsync(ct).ConfigureAwait(false); } catch { break; }
                continue;
            }
            byte[] buf = ArrayPool<byte>.Shared.Rent(Encoding.UTF8.GetMaxByteCount(msg.Length));
            try
            {
                int n = Utf8.GetBytes(msg, 0, msg.Length, buf, 0);
                await ws.SendAsync(new ReadOnlyMemory<byte>(buf, 0, n), WebSocketMessageType.Text, true, ct).ConfigureAwait(false);
            }
            catch { break; }
            finally { ArrayPool<byte>.Shared.Return(buf); }
        }
    }

    private async Task PingLoopAsync(CancellationToken ct)
    {
        while (!ct.IsCancellationRequested)
        {
            try
            {
                using var resp = await Http.GetAsync(BaseUrl + "/api/status", HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
                if (resp.IsSuccessStatusCode)
                {
                    string body = await resp.Content.ReadAsStringAsync(ct).ConfigureAwait(false);
                    using var doc = JsonDocument.Parse(body);
                    if (doc.RootElement.TryGetProperty("captureMode", out var cm))
                        _captureMode = cm.GetString() ?? "";
                    if (doc.RootElement.TryGetProperty("audioRoute", out var ar))
                        _audioRoute = ar.GetString() ?? "";
                }
            }
            catch { }
            try
            {
                long t0 = Stopwatch.GetTimestamp();
                using var resp = await Http.GetAsync(BaseUrl + "/api/ping", HttpCompletionOption.ResponseHeadersRead, ct).ConfigureAwait(false);
                if (resp.IsSuccessStatusCode)
                {
                    long dt = Stopwatch.GetTimestamp() - t0;
                    Interlocked.Exchange(ref _rttMs, (long)Math.Round(dt * 1000.0 / Stopwatch.Frequency));
                }
                else Interlocked.Exchange(ref _rttMs, -1);
            }
            catch { Interlocked.Exchange(ref _rttMs, -1); }
            try { await Task.Delay(2000, ct).ConfigureAwait(false); } catch { break; }
        }
    }

    // ------------------------------------------------------------------
    // Control API (thread-safe enqueue; one sender coroutine preserves order)
    // ------------------------------------------------------------------

    private void SignalControl()
    {
        try { _ctrlSignal.Release(); } catch (SemaphoreFullException) { }
    }

    private void EnqueueUrgent(string json, bool clearPendingMove = false)
    {
        lock (_ctrlLock)
        {
            if (clearPendingMove) _pendingMove = null;
            _urgent.Enqueue(json);
        }
        SignalControl();
    }

    public void RequestKeyframe(bool force)
    {
        long now = Stopwatch.GetTimestamp();
        if (!force && (now - Interlocked.Read(ref _lastKeyRequestTicks)) * 1000.0 / Stopwatch.Frequency < 350)
            return;
        Interlocked.Exchange(ref _lastKeyRequestTicks, now);
        EnqueueUrgent("{\"type\":\"requestKeyframe\"}");
    }

    private static string Num(double v) => v.ToString("0.######", CultureInfo.InvariantCulture);

    private string ApiJson(string path, string bodyFields)
    {
        // id > 0 makes the phone return an apiResult (used to surface control errors).
        long id = Interlocked.Increment(ref _apiSeq);
        return "{\"type\":\"api\",\"id\":" + id + ",\"path\":\"" + path + "\",\"body\":{" + bodyFields + "}}";
    }

    public void SendTouch(string phase, double nx, double ny)
    {
        string body = "\"phase\":\"" + phase + "\",\"nx\":" + Num(nx) + ",\"ny\":" + Num(ny);
        if (phase == "move")
        {
            string msg = ApiJson("/api/touch", body);
            lock (_ctrlLock) { _pendingMove = msg; }
            SignalControl();
        }
        else
        {
            EnqueueUrgent(ApiJson("/api/touch", body), clearPendingMove: true);
        }
    }

    public void SendKeyAction(string action)
    {
        EnqueueUrgent(ApiJson("/api/key", "\"action\":\"" + action + "\""));
    }

    public void SendKeycode(int keycode)
    {
        EnqueueUrgent(ApiJson("/api/key", "\"keycode\":" + keycode + ",\"action\":\"press\",\"meta\":0"));
    }

    public void SendText(string text)
    {
        if (string.IsNullOrEmpty(text)) return;
        string esc = JsonSerializer.Serialize(text);
        EnqueueUrgent(ApiJson("/api/text", "\"text\":" + esc));
    }

    public void SendSwipe(double x1, double y1, double x2, double y2, int ms)
    {
        string body = "\"x1\":" + Num(x1) + ",\"y1\":" + Num(y1) + ",\"x2\":" + Num(x2) + ",\"y2\":" + Num(y2) + ",\"ms\":" + ms;
        EnqueueUrgent(ApiJson("/api/swipe", body));
    }

    private void ReportStatus(string s) { try { _cb.OnStatus?.Invoke(s); } catch { } }

    private void ReportToast(string s)
    {
        long now = Stopwatch.GetTimestamp();
        if (s == _lastToast && (now - _lastToastTicks) * 1000.0 / Stopwatch.Frequency < 1500) return;
        _lastToast = s;
        _lastToastTicks = now;
        try { _cb.OnToast?.Invoke(s); } catch { }
    }

    private static string ShortError(Exception ex)
    {
        if (ex is AggregateException ae && ae.InnerException != null) ex = ae.InnerException;
        string m = ex.Message;
        if (m.Length > 80) m = m.Substring(0, 80);
        return m;
    }

    public void Dispose()
    {
        if (_disposed) return;
        _disposed = true;
        try { _cts.Cancel(); } catch { }
        try { _link?.Abort(); } catch { }
        try { _ws?.Abort(); } catch { }
        var task = _sessionTask;
        if (task != null)
        {
            try { task.Wait(900); } catch { }
        }
        else
        {
            try { _decoder.Dispose(); } catch { }
        }
    }
}
