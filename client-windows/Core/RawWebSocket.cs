using System.Buffers;
using System.Net.Sockets;
using System.Net.WebSockets;
using System.Security.Cryptography;
using System.Text;

namespace LanMirrorClient.Core;

/// <summary>
/// Minimal RFC 6455 client over a deliberately configured TCP socket.
/// Compared with ClientWebSocket it guarantees TCP_NODELAY (critical for
/// interactive touch packets), disables WebSocket keepalive timers and avoids
/// the extra HTTP handler layers. Only plain ws:// on the local network is
/// supported, which is exactly what the phone serves.
/// </summary>
public sealed class RawWebSocket : IDisposable
{
    private readonly TcpClient _tcp;
    private readonly NetworkStream _stream;
    public WebSocket Socket { get; }

    public bool NoDelay => _tcp.NoDelay;

    private RawWebSocket(TcpClient tcp, NetworkStream stream, WebSocket socket)
    {
        _tcp = tcp;
        _stream = stream;
        Socket = socket;
    }

    public static async Task<RawWebSocket> ConnectAsync(string host, int port, string pathAndQuery, CancellationToken ct)
    {
        var tcp = new TcpClient { NoDelay = true };
        try
        {
            await tcp.ConnectAsync(host, port, ct).ConfigureAwait(false);
            NetworkStream stream = tcp.GetStream();

            string key = Convert.ToBase64String(RandomNumberGenerator.GetBytes(16));
            string request =
                "GET " + pathAndQuery + " HTTP/1.1\r\n" +
                "Host: " + host + ":" + port + "\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: " + key + "\r\n" +
                "Sec-WebSocket-Version: 13\r\n" +
                "\r\n";
            byte[] reqBytes = Encoding.ASCII.GetBytes(request);
            await stream.WriteAsync(reqBytes, ct).ConfigureAwait(false);
            await stream.FlushAsync(ct).ConfigureAwait(false);

            // Read the HTTP upgrade response byte-by-byte so no WebSocket frame
            // that arrives in the same TCP segment is accidentally swallowed.
            byte[] header = new byte[8192];
            int len = 0;
            bool complete = false;
            while (len < header.Length)
            {
                int n = await stream.ReadAsync(header.AsMemory(len, 1), ct).ConfigureAwait(false);
                if (n <= 0) throw new IOException("WebSocket 握手时连接已关闭");
                len += n;
                if (len >= 4 &&
                    header[len - 4] == (byte)'\r' && header[len - 3] == (byte)'\n' &&
                    header[len - 2] == (byte)'\r' && header[len - 1] == (byte)'\n')
                {
                    complete = true;
                    break;
                }
            }
            if (!complete) throw new IOException("WebSocket 握手响应过长");

            string head = Encoding.ASCII.GetString(header, 0, len);
            string[] lines = head.Split("\r\n", StringSplitOptions.RemoveEmptyEntries);
            if (lines.Length == 0 || !lines[0].Contains(" 101 ", StringComparison.Ordinal))
                throw new IOException("WebSocket 握手失败：" + (lines.Length > 0 ? lines[0] : "空响应"));

            string? accept = null;
            for (int i = 1; i < lines.Length; i++)
            {
                int colon = lines[i].IndexOf(':');
                if (colon <= 0) continue;
                if (lines[i][..colon].Trim().Equals("Sec-WebSocket-Accept", StringComparison.OrdinalIgnoreCase))
                {
                    accept = lines[i][(colon + 1)..].Trim();
                    break;
                }
            }
            string expected = Convert.ToBase64String(
                SHA1.HashData(Encoding.ASCII.GetBytes(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")));
            if (!string.Equals(accept, expected, StringComparison.Ordinal))
                throw new IOException("WebSocket 握手校验失败");

            var ws = WebSocket.CreateFromStream(stream, new WebSocketCreationOptions
            {
                IsServer = false,
                KeepAliveInterval = TimeSpan.Zero
            });
            return new RawWebSocket(tcp, stream, ws);
        }
        catch
        {
            try { tcp.Dispose(); } catch { }
            throw;
        }
    }

    public void Abort()
    {
        try { Socket.Abort(); } catch { }
        try { _tcp.Client.Close(0); } catch { }
    }

    public void Dispose()
    {
        try { Socket.Dispose(); } catch { }
        try { _stream.Dispose(); } catch { }
        try { _tcp.Dispose(); } catch { }
    }
}