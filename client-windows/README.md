# LanMirror Windows 轻客户端（v1.0.0 实验版）

目标：在保留浏览器零安装入口的前提下，验证原生客户端相对浏览器能降低多少本机处理延迟。复用手机端 v4.4.0 的现有 HTTP/WebSocket 协议，不改手机端。

## 结构

- `MainForm.cs`：WinForms 深色窗口、连接/编码选择、顶部快捷按钮、状态栏（FPS/解码/收→显/RTT/丢帧）、记住地址、全屏、窗口按视频方向自动适配
- `Core/PhoneConnection.cs`：`ClientWebSocket` 连接 `/ws/{avc|hevc}?ll=1`；解析 config/Annex-B 帧（9 字节头）；控制 API 走单队列串行发送，move 合并；`/api/status` + `/api/ping` 每 2 秒监测；断线退避重连
- `Core/VideoDecoder.cs`：FFmpeg.AutoGen 封装，`AV_CODEC_FLAG_LOW_DELAY`、`thread_count=1`，YUV420P 直接按行拷贝，其他格式 swscale 兜底
- `Core/SdlVideoHost.cs`：SDL2 嵌入 WinForms 面板，`SDL_UpdateYUVTexture` + `SDL_RenderPresent`（关闭 vsync）；鼠标捕获、滚轮、键盘/文本输入事件解析
- `Core/Frames.cs`：4 槽非托管帧池
- `Native/Sdl2.cs`：SDL2 / user32 P/Invoke
- `packaging/使用说明.txt`：随发布压缩包分发的用户说明
- `native-win64/`：SDL2 2.32.10 与 FFmpeg 8.1 LGPL shared DLL（大文件不入库；从 Releases 的 `LanMirrorClient-v1.0.0-win64.zip` 里把 `SDL2.dll`、`avcodec-62.dll`、`avutil-60.dll`、`swscale-9.dll`、`swresample-6.dll` 解压到此目录即可）

## 构建

```bash
# 需要 .NET 8 SDK；本机环境已装在 /home/user/.dotnet
PATH=/home/user/.dotnet:$PATH DOTNET_CLI_HOME=/home/user/.dotnet_home \
  dotnet publish client-windows/LanMirrorClient.csproj -c Release -r win-x64 --self-contained true -o build/win-client/publish
# 或直接打包：
./build-client.sh 1.0.0
```

## 已知限制

- 未在真实 Windows 上运行验证（构建环境为 Linux）；SDL 嵌入、键盘焦点、鼠标捕获、全屏 DPI 依赖真机验收
- 无音频、无 UHID 键盘、无 AV1；兼容模式仅能看画面，触控需增强模式
- 发布体积约 99MB（自包含 .NET 8 约 60MB + FFmpeg DLL 约 46MB）；后续如需瘦身可裁剪 FFmpeg 解码器或改框架依赖发布
- 首次连接可能因手机端启动 scrcpy 管线等待 2–5 秒；9 秒无 config/首帧会断线重连
