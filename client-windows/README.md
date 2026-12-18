# LanMirror Windows 客户端（v1.2.0）

浏览器的零安装入口继续保留；**Windows 原生客户端延迟与稳定度更高，电脑上建议优先使用客户端**。
手机端协议不变，客户端连接手机页面显示的地址即可。

## 界面

- 深色极简主题：顶部品牌 + 状态胶囊 + 地址输入 + 编码选择 + 连接按钮
- 中部圆角投屏画框：未连接显示引导覆盖层，连接后自动贴合横竖屏
- 底部 7 键图标 Dock：返回 / 主页 / 任务 / 熄屏 / 声音 / 文字 / 全屏
- 底部状态栏：连接状态、分辨率/FPS、解码耗时、收→显耗时、RTT、丢帧
- 内置应用图标与品牌标记；支持 F11 全屏、自动记忆地址与编码

## 结构

- `MainForm.cs`：WinForms 深色窗口、连接/重连、编码菜单、DWM 深色标题栏/圆角、横竖屏自动适配窗口
- `Core/RawWebSocket.cs`：轻量 RFC 6455 客户端（`TCP_NODELAY`、关闭 keepalive、手工 HTTP Upgrade，逐字节读完 101 响应头避免吞首帧）
- `Core/PhoneConnection.cs`：`/ws/{avc|hevc}?ll=1` 收流；`SemaphoreSlim` 事件驱动控制通道、紧急队列优先、move 合并、`ArrayPool<byte>` 池化、`ValueWebSocketReceiveResult` 收包；`/api/status` + `/api/ping` 监测；断线退避重连
- `Core/AudioDecoder.cs`：FFmpeg.AutoGen AAC 解码（extradata = AudioSpecificConfig），swresample 统一转 S16/48k/双声道
- `Core/AudioPlayer.cs`：SDL2 队列音频输出（1024 采样 ≈21ms 缓冲），积压超过 260ms 自动跳到最新音频
- `Core/VideoDecoder.cs`：FFmpeg.AutoGen 封装，`AV_CODEC_FLAG_LOW_DELAY`、`thread_count=1`，YUV420P 直接按行拷贝
- `Core/Frames.cs`：4 槽非托管帧池
- `Core/VideoPanel.cs`：SDK 宿主面板，抑制 GDI 擦除，用自定义 `WM_APP` 消息唤醒呈现
- `Core/SdlVideoHost.cs`：SDL2 嵌入 WinForms，优先 `direct3d11`、关闭 vsync、`SDL_UpdateYUVTexture` + `SDL_RenderPresent`；仅保留最新帧；滑出画框持续捕获鼠标；键盘/文字/滚轮
- `UI/Theme.cs`、`UI/Controls.cs`：主题与全部自绘控件（圆角面板、圆角按钮、地址框、状态胶囊、图标 Dock、覆盖层、深色菜单）
- `Native/Sdl2.cs`：SDL2 / user32 P/Invoke
- `app.ico`：应用图标（品牌薄荷绿投屏标记）
- `packaging/使用说明.txt`：随发布包分发的用户说明
- `native-win64/`：SDL2 2.32.10 与 FFmpeg 8.1 LGPL shared DLL（大文件不入库，从 Releases 里下载客户端 zip 解压可得）

## v1.2.0 修复

- **全屏无效**：`FormBorderStyle` 在运行时会重建窗口句柄，导致 SDL 子窗口失效、窗口被还原成设计尺寸（表现为“闪一下”）。
  现在直接用 `SetWindowLongPtr` 去掉标题栏/边框并用 `SetWindowPos` 定位到屏幕范围，句柄不变，投屏不中断。
- **点 Dock 按钮误触手机**：SDL 全局鼠标事件与 WinForms 按钮会竞争；现在按钮点击后 200ms 内忽略 SDL 输入，
  并且只有在 OS 光标确实位于画面面板内时才认定为触控。
- **电脑无声音**：新增 AAC 解码 + SDL 音频输出；手机端同时修复了“后连接的客户端收不到音频编码配置”的问题（APK v4.10.0）。
- **画面句柄变化**：监听面板 `HandleCreated` 自动重建 SDL window/renderer。

## 相对 v1.0.0 的低延迟改动

- WebSocket 强制 `TCP_NODELAY`，避免触控小包等待 Nagle 合并
- 控制通道从轮询改为信号量事件唤醒；触控移动只保留最新值，按下/抬起/按键优先发送
- 收包路径改用 `Memory<byte>` 重载并减少临时分配；发送缓冲用 `ArrayPool` 复用
- 帧呈现从每帧 `BeginInvoke` 改为 `PostMessage(WM_APP)`，直接唤醒 UI 线程复用最新帧
- SDL 渲染优先 D3D11 加速并显式关闭 vsync；窗口尺寸变化/全屏切换立即重绘最后纹理
- 断线重连清空旧纹理与统计，避免显示冻结旧画面

## 构建

```bash
# 需要 .NET 8 SDK；本机环境在 /home/user/.dotnet
PATH=/home/user/.dotnet:$PATH DOTNET_CLI_HOME=/home/user/.dotnet_home \
  ./build-client.sh 1.2.0
```
输出：`build/win-client/publish` 与 `dist/LanMirrorClient-v1.2.0-win64.zip`。

## 已知限制

- 构建环境为 Linux，WinForms/SDL 真机交互（高 DPI、输入法、全屏）需 Windows 10/11 实机验收
- 音频依赖手机端 AAC 音轨与“同时/仅电脑”路由；无 UHID 键盘、无 AV1；兼容模式仅能看画面，触控需增强模式
- 自包含 .NET 8 + FFmpeg DLL，解压体积约 100MB+
