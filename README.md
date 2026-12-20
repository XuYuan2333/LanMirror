# 局域网投屏（LanMirror）v4.18.0 · 真我 GT6 / ColorOS

**不再依赖 Shizuku。** 手机只装本 APK，电脑用现有浏览器打开局域网地址，即可实时查看并操控手机（含通知栏、控制中心、状态栏、导航栏）。

> **Windows 用户建议优先使用原生轻客户端**：少一层浏览器解码/合成/标签页调度，延迟更低、长时间连接更稳定、UI 更简洁。浏览器仍保留，适合临时使用或非 Windows 设备。

- 安装包：`dist/LanMirror-v4.18.0.apk`（约 4.9 MB，arm64-v8a）
- 应用名：局域网投屏　包名：`com.xuyuan.lanmirror`
- 版本：4.18.0（versionCode 52，可直接覆盖安装 4.x / 3.x / 2.x / 1.x，签名相同）
- 系统要求：Android 8.0+（API 26），targetSdk 34；针对真我 GT6（Android 14+ / ColorOS）优化
- 签名：APK Signature Scheme v2 + v3；zipalign 通过
- 权限：网络、Wi-Fi 状态、多播（mDNS 自动发现无线调试端口）、附近 Wi-Fi 设备（仅用于发现本机调试端口，不用于定位）、唤醒锁、前台服务（specialUse）、通知

## 仓库与发布

- GitHub：<https://github.com/XuYuan2333/LanMirror>
- 安装包与发布文件：GitHub Releases 的 `v4.18.0`（Android APK、Windows 客户端 v1.2.0 zip、源码包、完整发布包、校验值）
- 源码目录：
  - `app/`：Android 端源码、资源、内置 `scrcpy-server` 与构建所需 jar
  - `client-windows/`：Windows 轻客户端 C# 源码（WinForms + SDL2 + FFmpeg）
  - `tools/`：图标生成、模拟手机服务端与浏览器回归脚本
  - `build-apk.sh` / `build-client.sh`：无 Gradle 的 APK 构建脚本与 Windows 客户端交叉构建脚本
  - `NOTICE.md`：内置开源组件声明

### 从源码构建

```bash
# Android APK（需要 Android SDK 34 / build-tools 34.0.0、JDK 17）
# 首次构建未找到 signing/lanmirror-release.jks 时会自动生成本地签名，并把随机密码写到
# 本地 gitignored 的 signing/.keystore-pass；也可通过 LANMIRROR_KEYSTORE_PASS 环境变量指定。
./build-apk.sh

# Windows 客户端（需要 .NET 8 SDK，详见 client-windows/README.md）
# client-windows/native-win64/ 的 SDL2/FFmpeg DLL 不入库；从 Releases 的
# LanMirrorClient-v1.2.0-win64.zip 中解压 DLL 到该目录后再运行：
./build-client.sh 1.2.0
```

> 签名 keystore、密码、构建产物 `build/`、`dist/` 与第三方 Windows 运行时 DLL 均不提交到仓库。

## v4.18.0：横竖屏代码整体重构（单一权威状态 + 单一同步入口）

### 1. 为什么重构
- 横竖屏相关逻辑此前散落在 10 余处（`viewAngle` / `drawPresented` / `fitCanvasToDisplay` / `refreshPresentation` / `syncLayout` / `enforcePresentation` / `applyRotateImmediate` / `<video>` `resize` / `loadedmetadata` / `onPlayerLive` / 全屏切换 / 触控映射），每处都各自重复写一遍 `state.width/height`、`decodedW/H`、canvas 样式与可见性同步。历次「横屏没反应、要重连才行、全屏点偏、内容方向反」都是某一条分支漏同步或顺序不一致导致的。

### 2. 重构后的结构
- **唯一权威状态**：源画面方向只由 `decodedW/decodedH`（解码源真实尺寸，来自 SPS/解码帧/`videoWidth×videoHeight`）与 `state.rotateMode`（电脑画框 自动/横屏/竖屏）决定；`viewAngle()` 算旋转角、`displaySize()` 算显示尺寸、`applyDisplayDims()` 是运行期**唯一**写 `state.width/height` 的地方。
- **唯一同步入口** `syncFromSource(w, h, opts)`：所有"源尺寸已更新"的事件（MSE 首帧、`video` resize、`loadedmetadata`、WebCodecs 首帧、看门狗自愈）统一走它 → `refreshPresentation()` 一次完成 尺寸 → 布局（`layout-land`/侧栏）→ 状态栏 → canvas/视频层切换 → 重绘。
- **唯一触控逆变换** `displayToSource()`：点击与拖动的 90° 显示→源坐标换算合并为一处。
- **服务端补齐**：`ScrcpySession.activeDims()` 在收到 SPS 后直接信任 SPS 尺寸（不再用会滞后的显示尺寸估算回写 `videoW/H`），触控消息里的 `screenSize` 与 scrcpy-server 编码器 `videoSize` 严格一致，旋转瞬间的点击不会再被 `PositionMapper` 静默丢弃。
- **顺带修掉的两处漏同步**：MSE 重建期间 `<video>` 的首个 `resize`（新方向）不再因 `!player.live` 被忽略；全屏切换统一走重绘入口（极速路径保留帧 + 兼容路径旋转画布）。
- 去掉冗余的 CSS 旋转注释/死变量；旋转点击仍走同步重绘（静止画面不等下一帧），无重绘源时退化为仅改样式不重分配位图。

### 3. 验证（Playwright + 无头 Chromium + JVM 服务端夹具）
- 兼容(MSE) 与极速(WebCodecs) 两条路径：连接 → 流中途竖→横→竖 → 旋转按钮 自动/横屏/竖屏 三态 → 全屏进出，状态栏尺寸、画布比例、画面填充率（fill=1）全部正确，无 JS 报错。
- 坐标映射：窗口/旋转画布/全屏旋转/自动横屏 letterbox 下抓 `/api/tap`、`/api/touch`，相对坐标误差 < 0.001。
- 故意错配夹具（config 宽高方向与 SPS/画面相反）：页面仍自动按 SPS 尺寸呈现，方向与画面一致。

## v4.17.1：修复横竖屏后「外框方向对、里面画面方向反 / 触控失灵」

### 1. 根因
- 旋转时会重启 scrcpy 编码器并推送新的 SPS/PPS。服务端在刷新 config 时用「当前显示尺寸」估算宽高；ColorOS 上本应用的 DisplayInfo/Configuration 刷新可能滞后于 scrcpy-server，导致广播给电脑端的 `width/height` 与编码器实际输出的方向相反（截图里就是外框 2376×1080 横屏、里面却是 1080×2376 竖屏条，或反过来）。
- 浏览器（兼容/MSE 路径）用这个方向错误的宽高生成 fMP4 初始化段：`<video>` 元素盒按错误方向排布，真实解码帧被 `object-fit: contain` 缩成一条居中窄条，页面状态栏也显示反了的尺寸。
- 同时手机端注入触控时带的 `screenSize` 也是错的，而 scrcpy-server 的 `PositionMapper` 发现 `screenSize != 当前 videoSize` 会**直接丢弃点击**，所以点击/滑动「识别不准」甚至无效。

### 2. 本次修复
- **以编码码流 SPS 为唯一权威尺寸**：新增 `SpsInfo`（服务端 Java）与页面内 H.264/H.265 SPS 解析，双方都从新 config 的 SPS 解析真实编码宽高（含裁剪），不再依赖会滞后的显示尺寸。
- 服务端 `ScrcpySession` 广播 config、以及 `activeDims()`（触控坐标与 `screenSize`）都改用 SPS 尺寸，和 scrcpy-server 的 `videoSize` 严格一致，点击不再被丢弃；`rotationCheck` 不再用估算值回写帧尺寸。
- 页面 `installConfig` 收到 config 时也用 SPS 尺寸覆盖 `width/height` 再构建 MSE 初始化段，`<video>` 盒、布局、状态栏、触控映射与真实画面方向永远一致；中途重建 MSE 时在 `loadedmetadata` 立即同步布局。
- Windows 客户端同步受益（它同样读取服务端 config 的 width/height 配置解码器）。

### 3. 验证
- 故意构造「config 宽高方向与 SPS/画面相反」的错配夹具（模拟 ColorOS 实测故障）：网页端初始与旋转后均自动采用 SPS 尺寸，外框/状态栏/`videoWidth×videoHeight` 与画面方向一致，画面铺满无黑边窄条。
- 既有旋转回归（中途竖→横→竖、按钮三态、全屏、点击/拖动映射）在兼容(MSE)与极速(WebCodecs)两条路径全部 PASS，无 JS 报错。
- SPS 解析单测覆盖 H.264 Baseline/High 与 H.265（540×1170、1170×540、720×1280 等）。

## v4.17.0：修复横屏「画幅转了内容没有、触控识别不准」

### 1. 根因
- **旋转依赖 CSS `transform: rotate(90deg)` 作用在低延迟 canvas 上**：极速路径的画布用 `getContext('2d', { desynchronized: true })` 创建（低延迟画布走浏览器直通合成通道）。在部分 Windows GPU / 驱动组合上，被 CSS 旋转的低延迟 canvas 合成异常：外层画框按横屏尺寸排好（所以"画幅横过来了"），canvas 内容层却画面丢失（黑/空）或呈现位置与元素盒不一致；点击按 `getBoundingClientRect()`（横屏盒）换算，但屏幕上看不到对应内容，表现为"识别也不准"。
- **中途切换配置复用了同一个硬件解码器**：手机横过来时 scrcpy 重启编码器、在同一条 WS 上广播新的分辨率与 SPS/PPS。v4.16.0 在原来的 `VideoDecoder` 上 `reset()+configure()` 复用硬件解码器；Media Foundation / D3D11VA 等硬解后端对"不重建实例的分辨率切换"支持不稳定，可能框已经转成横屏尺寸但后续不再输出帧（画面空），或输出停在旧帧导致触控坐标与画面不一致。
- MSE 回退路径重建播放器后如果一直没有首帧，也没有超时兜底，会停在"框是横的、画面是空"的状态。

### 2. 本次修复
- **旋转直接画进位图，canvas 不再做 CSS 旋转**：`drawPresented` 按显示方向绘制——横屏时用上下文矩阵 `setTransform(0, bh/sw, -bw/sh, 0, bw, 0)` 把 90° 顺时针旋转烘焙到 canvas 位图里；`fitCanvasToDisplay` 的 canvas CSS 盒/背景存储始终就是横屏显示盒，`transform` 只剩 `translate(-50%, -50%)`。画布是普通直立的低延迟 canvas，合成、低延迟直通与点击命中盒三者永远一致，方向与之前 CSS 旋转版视觉完全一致（逐帧截图比对）。
- 旋转点击仍同步重绘：点击时立刻用保留的上一帧 `lastFrame`（或 MSE 的 `<video>`）以新方向 `forceDraw` 重绘，静止画面也不等下一帧。
- **中途切配置一律换全新 `VideoDecoder`**：`applyConfig` 不再 `reset()+configure()` 复用实例，而是用新 codecString/CSD 新建解码器实例并 `configure`，再关闭旧实例；播放器对象、canvas 与保留帧不变，无闪烁、不断音频、不需要重连。
- **无帧超时兜底**：新解码器 1.2 s 内没有解出任何帧 → 自动再换一次新解码器并请求关键帧；仍无帧 → 触发一次自动完整重连。MSE 路径重建播放器后 3.5 s 仍未 live 同样自动重连。
- `enforcePresentation` 150 ms 自检改为校验"canvas 直立无 rotate、wrap 与 canvas 盒尺寸一致、比例与期望方向一致"；发现漂移会重新适配并用保留帧强制重绘。

### 3. 验证（Playwright + 无头 Chromium）
- 像素级验证：两条路径在「手动点横屏（实时/静止画面）」「手机流中途旋转」「全屏横屏」下 canvas 采样亮度均正常（修复前只能验证 DOM 尺寸，无法发现内容缺失），横屏截图与 CSS 旋转版基线方向、纹理逐像素一致。
- 坐标验证：抓页面发出的 `/api/tap`、`/api/swipe`，窗口/全屏/横屏/竖屏/先旋转再全屏/拖动/视口变化下相对坐标误差 < 0.001。
- 旋转回归套件（中途竖→横→竖、按钮三态循环、全屏进出、watchdog 自愈）两条路径全部 PASS，无 JS 报错。

## v4.16.1：修复全屏后点击位置偏移 / 底部误触导航键

### 1. 根因
- **兼容（MSE）播放路径**：全屏 CSS 把 `<video>` 拉成整个舞台大小（如 1500×860）并用 `object-fit: contain` 显示竖屏画面，真实画面只占居中的一条（约 397×860），两侧是黑边。旧版 `bindSurface` 用 `el.getBoundingClientRect()`（含黑边的元素外盒）归一化鼠标坐标，点画面中间会被映射成偏左/偏右的位置，宽屏窗口下偏移很大；点在黑边上也会发出触摸坐标。
- **极速（WebCodecs / canvas）路径**：全屏 `.stage` 同时写了 `inset: 0 0 58px 0` 和 `height: 100%`，后者覆盖了底部 58px 预留，画面一直铺到视口底边，被固定在底部的三大金刚导航条（返回/主页/任务）盖住。点手机屏幕底部区域实际点到导航按钮，表现为“位置不对”。

### 2. 本次修复
- 新增 `surfaceRect(el)`：全屏下 `<video>` 若为 `object-fit: contain / scale-down`，按 `videoWidth / videoHeight` 与元素尺寸计算**居中内容盒**，`bindSurface` 的 `pointerdown` 改用该内容盒记录 `pointer.rect`，后续 tap / 拖动滑动全部基于内容盒归一化与旋转逆变换。
- `.stage` 全屏样式去掉 `height: 100%`，让 `inset: 0 0 58px 0` 生效：画面完全位于导航条上方，不再被遮挡；`fitCanvasToDisplay` 读取舞台内框尺寸，画面自适应同步变小 ≈6%。
- 点击/拖动坐标在窗口、全屏、横屏旋转、竖屏、进入全屏前已旋转、视口缩放、DPR 1.25 下均与画面内容盒精确对齐。

### 3. 验证（Playwright + 无头 Chromium）
- 抓页面发出的 `/api/tap`、`/api/swipe`：WebCodecs 与 MSE 两条路径在「窗口竖屏 / 全屏竖屏 / 全屏横屏 / 退回窗口 / 全屏内拖动 / 进入全屏前先旋转 / 视口变化」下相对坐标误差 < 0.001；全屏竖屏点击画面 95%、98.5% 底部区域能正常发出 tap（修复前命中导航条）。
- 旋转回归套件（中途竖→横→竖、按钮三态、自检自愈）两条路径全部 PASS，无 JS 报错。

## v4.16.0：手机旋转流中途切换就地重配（不再“必须重连才生效”）

### 1. 根因（已在本地复现）
- 手机横过来看横屏视频时，scrcpy-server 会重启编码器，服务器在**同一条 WebSocket 上**广播新的 config（新分辨率 + 新 SPS/PPS）。
- 旧逻辑收到新 config 会**销毁播放器并异步重建**：重建期间到达的二进制帧（包括紧跟 config 的那一个关键帧 IDR）全部被丢弃；重建完成后，`onPlayerLive` 在已连接状态下（settled=true）**什么都不做**——MSE 回退路径下 `decodedW/decodedH` 一直是 0，状态栏/画框停在旧方向，旋转按钮也按旧尺寸算不动，表现就是“横屏没反应、每次都得手动点重连”。
- 另外，重复到达的同参数 config 会在 WebCodecs 播放器上触发 `player.muxer.fps` 空指针（WebCodecs 播放器没有 muxer）。
- 点击旋转本身在 v4.15 已同步生效，但没有任何自检：一旦样式被别的路径重置或某次更新被绕过，只能等下一帧或重连。

### 2. 本次修复
- **WebCodecs 就地重配**：中途收到新 config 时不再销毁播放器——同一个 `VideoDecoder` 执行 `reset()` + `configure(新 codecString)`，更新 csd/sig，并把新 SPS/PPS 注入紧随其后、携带新分辨率的关键帧。旋转后的首个 IDR 不再丢，无黑帧、无“兼容”回退闪烁、不中断音频。
- **重建兜底路径补全**：异步创建播放器期间到达的二进制包先缓存（最多 90 帧），播放器就绪后按序回放；重建播放器首次出帧时（settled 状态）重新同步解码尺寸、`layout-land`、meta 与呈现；如果解码器拒绝新配置，自动走一次完整重连（等同“重连”按钮，但自动完成，无需手动）。
- **150 ms 呈现自检**：持续比对“期望方向（rotateMode + 解码尺寸）”与 DOM 实际状态（canvas transform、画框比例、`layout-land`、`wc-mode`）；任何漂移都会用纯 CSS 重适配自愈，不依赖解码帧、保留帧或 2D 上下文，从机制上杜绝“点了没反应直到重连”。
- `fitCanvasToDisplay` 与 2D 上下文解耦；`tools/JvmServerTest.java` 新增 `/__rotate_stream` 钩子模拟手机旋转重启编码器（同连接中途广播新 config）。

### 3. 验证（Playwright + 无头 Chromium）
- 同连接中途 竖屏 540×1170 → 横屏 1170×540 → 竖屏：WebCodecs 路径 150–400 ms 内切好、全程保持“极速”不闪退“兼容”；MSE 回退路径同样正确切换并刷新 meta。
- 中间插入静态推流（1.2 s 无帧）再切回竖屏：恢复出帧后自动变回 540×1170。
- 按钮循环（自动/横屏/竖屏）、全屏内旋转与退出、窗口缩放、人为破坏 DOM 样式后 600 ms 内自愈、无 JS 报错。

## v4.15.0：画幅横竖屏切换改用 CSS 合成器旋转（彻底不依赖重绘，点击即生效）

### 1. 为什么之前会“点了没反应”
- v4.14 及以前把“旋转”画进 canvas 位图：点一下按钮后必须**等一帧解码输出**（或依赖缓存的 `lastFrame` + rAF 重绘）才会看到横屏。手机画面静止、`frame.clone()` 失败、主线程被视频解码/绘制占满、rAF 被推迟时，表现就是“点了没反应 / 慢半拍”。
- 业界同类网页投屏（ws-scrcpy、escrcpy 网页端、Moonlight Web、WebRTC 类方案）的通行做法：**画面表层永远按自然方向渲染，方向切换交给 CSS `transform: rotate(90deg)`**（合成器线程 GPU 完成，代价接近 0），外层用 JS 设好横/竖画框尺寸。浏览器的合成器不依赖解码帧、不依赖主线程重绘，所以不存在“没反应”。

### 2. 本次重构
- **canvas 位图永远按解码自然方向绘制**（不再在 `drawImage` 前旋转坐标系，也不把旋转写进像素）。
- 新增 `.canvas-wrap` 画框容器：JS 按“横屏/竖屏显示盒”设置外层宽高；canvas 绝对定位居中、CSS `transform: rotate(90deg)` 完成旋转，纵向/横向自动铺满同一画框。位图分辨率按未旋转尺寸 × DPR（上限 1.3MP）分配，旋转 90° 后像素数不变，仍保持清晰。
- **点击按钮在事件处理函数里同步完成旋转**：`applyRotateImmediate()` 直接更新画框尺寸、CSS 旋转、`layout-land`、状态栏；有保留帧/实时 `<video>` 时同步按新分辨率重绘一次；即使没有任何可重绘的帧，CSS 旋转也照样立即生效（不会黑屏，因为不重分配位图）。
- 指针/触摸映射不受影响：canvas 经 CSS 旋转后 `getBoundingClientRect()` 返回的就是旋转后的显示盒，坐标归一化结果与旧版画进位图的旋转完全一致。
- 保留 v4.14 的解析式适配、单次位图分配、幂等重绘、MSE 兼容路径缩放重绘。

### 3. 验证（Playwright + 无头 Chromium）
- 点击后**同一同步快照**即满足：`canvas` 显示盒 1170×540（或按窗口适配）、`transform` 含 `rotate(90deg)`、`layout-land` 已切换、状态栏为横屏尺寸；竖屏/自动同理。
- WebCodecs（竖屏流、横屏流）与 MSE 兼容回退两条路径，实时/暂停推流/快速连点/全屏内旋转/全屏进出/窗口缩放全部通过，画面像素非空、比例正确、无重复分配、无 JS 报错。

## v4.14.0：网页端画幅横竖屏切换优化（不卡顿、不失效）

### 1. 问题根因（无头 Chromium 逐项计数复现）
- 旧 `fitCanvasToDisplay` 为了测量显示尺寸，先把 canvas 的**像素缓冲**改成解码原始尺寸（如 1170×540 / 540×1170）再 `getBoundingClientRect()`，随后再改成显示尺寸；而 `drawPresented` 先算尺寸再切换 `layout-land` 布局类，导致 `ResizeObserver` 又触发一轮完整重算——**一次旋转要做 8 次 canvas 尺寸赋值 = 4 次全量重分配 + 2 次整幅重绘 + 多次强制同步布局**，在主线程上直接卡一下（实测一次点击出现 60ms+ 长任务）。
- 两套 rAF 状态混用（`presentRaf` 同时当“呈现最新解码帧”和“重绘旧帧”的锁）：旋转瞬间到达的新帧可能被旧帧重绘占用一帧；`redrawLast` 在 `presentRaf` 非零时直接放弃本次重绘，快速连点或手机画面静止时表现为“点了没反应 / 慢半拍”。
- 兼容（MSE）回退路径旋转后，窗口缩放 / 全屏切换没有重绘入口，画布会停在旧尺寸。
- `frame.clone()` 失败时没有兜底，保留帧为空会让静止画面下的旋转无从重绘。

### 2. 本次优化
- **解析式适配，不再用像素缓冲测量**：直接读 `.stage-wrap` 可用区域 + canvas 计算后的 `max-width/max-height`，一次算出 CSS 显示尺寸并只做一次像素缓冲分配。窗口内且小于解码尺寸时不再放大（与旧版视觉一致）。
- **先定布局再适配**：`drawPresented` 先更新逻辑宽高并同步切换 `layout-land`（工具栏停靠底部），再按最终布局测量适配——消除“先按旧布局画一次、ResizeObserver 再整幅重画一次”的双倍开销。每次旋转从 8 次分配降到 **2 次（一次重分配）**、整幅重绘 2 次降到 **1 次**。
- **重绘幂等**：ResizeObserver/缩放触发的重绘先比对呈现签名，画布尺寸与内容都没变就跳过 `drawImage`（避免滚动条抖动等无意义整幅重绘）。
- **统一呈现调度器**：解码新帧优先，`redrawLast` 与帧呈现共用一个 rAF；旋转时若有待呈现帧，下一帧直接用新方向画出最新画面，不再出现“慢半拍/被旧帧顶掉”。
- **保留帧兜底**：`VideoFrame.clone()` 失败时退回 `new VideoFrame(frame)`。
- **MSE 兼容路径**：旋转后的画布在窗口缩放 / 全屏切换时也会从 `<video>` 重绘适配。

### 3. 验证（Playwright + 无头 Chromium，1600×900 与 1280×720 两种窗口）
- 自动/横屏/竖屏切换（竖屏流、横屏流）：显示尺寸、比例、`layout-land`、状态栏尺寸全部正确；每次切换像素缓冲分配 2 次（旧版 8 次），静止画面（暂停推流）下 1 个 rAF 内完成重绘且不空白。
- 快速连点、全屏进出、全屏内旋转、窗口缩放、静止画面旋转：画面非空、比例正确、无 JS 报错、无重复分配。
- MSE 兼容路径：旋转、旋转后缩放窗口均能重绘并保持正确尺寸。

## v4.13.0：网页端声音“卡卡的 + 忽大忽小”根治

### 1. 问题根因（在无头 Chromium 中把 WebAudio 输出录下来逐 50ms 测 RMS 复现）
- 旧调度在主线程卡顿（视频软解/重绘、标签页调度抖动）超过 60ms 缓冲垫时就欠载：重负载下 11 秒内 24 次欠载、6 次强制跳转，RMS 包络多次从 0.062 掉到 0.01–0.04 甚至 0（**卡顿断音**）。
- **“中间变小再变大”来自三处**：
  1. 积压时直接 `stop(now+0.012)` 停掉正在播的节点——把正在发声的波形从中间切断到 0，听感就是音量骤降再恢复（并带爆音）；
  2. 用 1.04 / 1.08 的档位变速追帧，档位来回切换造成音高/速度抖动；
  3. `AudioContext` 默认 44.1 kHz，而 AAC 帧是 48 kHz，每个 1024 采样小缓冲都被单独重采样，边界处有电平瑕疵。

### 2. 本次重写（`app/src/main/assets/index.html` `onDecodedAudio`）
- **自适应抖动缓冲**：目标缓冲 160ms 起步；每次真的欠载后目标上调 60ms（上限 340ms），稳定 15 秒后缓慢回落。遇到主线程卡顿先由缓冲吸收，不再直接断音。
- **永不截断正在播放的音频**：彻底删除 `stop()` 中途停节点逻辑；任何已排程的缓冲一定播到自然结尾，无淡出、无爆音。
- **连续微调速率（≤ ±3%）**：按当前缓冲余量连续计算 `playbackRate`（每帧差 < 0.1%），音高平滑无档位跳变。
- **积压只丢新帧**：只有积压超过“目标 + 350ms”（长时间断网恢复后的突发）才跳过新到达的整帧，等已排程部分自然播到“目标 + 150ms”再继续，不制造断口。
- **48 kHz AudioContext**：与 AAC 流同采样率，去掉了逐缓冲重采样。
- MSE 兜底路径同步收敛：变速上限从 1.2x 降到 1.04x，硬跳阈值从 0.35s 放宽到 0.9s，同样不再抽动。
- `__lmAudioState()` 字段更新为 `aheadMs`、`underruns`、`shed`、`rate`、`targetMs`。

### 3. 验证
- 轻负载基线：0 欠载、0 丢帧，RMS 全程 0.062–0.063，每帧无缝衔接（0 空隙 0 重叠）。
- 注入主线程卡顿（每 3 秒卡 120ms）：旧设计必断音，新设计 0 欠载、0 空隙，完全吸收。
- 注入 250ms 卡顿：首次产生 1 次 ~200ms 断口后目标缓冲自动升至 220ms，后续两次 250ms 卡顿全部被吸收，0 空隙、0 重叠。

## v4.12.0：修复静音后来声音“开头断一段” + 音频独立通道

### 1. 为什么静音后出声会断一段
- 浏览器端旧逻辑在 `AudioDecoder.decodeQueueSize > 16` 时直接丢弃新到的 AAC 帧。主线程一忙（渲染视频、处理大包）或网络抖动后成批到达时，解码队列瞬间超过 16，帧被直接扔掉 → 听感上就是**少了一段声音**；静音结束、视频/音乐刚开始时最容易撞上。
- 视频和音频共用一条 WebSocket（同一条 TCP）：手机端每秒一个的大关键帧写入时会把后面的音频包堵在 socket 里，堵得稍久服务端音频队列（上限 16 包 ≈ 341ms）就丢弃最旧的包，同样表现为**断一段**。

### 2. 本次修复
- **新增独立音频 WebSocket `/ws/audio`**：浏览器视频走 `/ws/<codec>?ll=1&audio=0`（不再带音频），音频单独走 `/ws/audio?ll=1`。音频只有 ~12 KB/s，不再排在几百 KB 的视频帧后面，彻底消除视频造成的音频阻塞与丢弃。旧版 APK / Windows 客户端不受影响（不传 `audio=0` 仍走原混合流）。
- **浏览器端不再按解码队列长度丢帧**：实测无头 Chromium 连续喂 400 帧突发仅 1.6 秒解完，队列根本不是瓶颈；去掉丢弃后，静音→有声的起始帧完整播放、0 丢帧。
- **重写 WebAudio 调度**：
  - 欠载（网络断流/主线程卡顿）后从 `now + 60ms` 续播，每一帧都从自己的第一个采样开始播放，不裁剪帧内容；
  - 积压超过 550ms（长时间断流后大批补发）时干净地跳回实时（停止尚未播的已排程节点，无重叠、无杂音）；
  - 200–550ms 的轻微积压用 4%–8% 的柔和加速追回，不跳采样，音画不会长期错位；
  - `__lmAudioState()` 新增 `aheadMs`、`underruns`、`skipped` 诊断字段。
- 修复音频配置包在独立通道下的重放（`onWebSocketOpened` 对纯音频连接只补发 AAC 配置，不重启编码器）。

## v4.11.0：网页端声音、旋转画布与丢帧优化

### 1. 网页端声音（WebCodecs AAC + WebAudio 低延迟主路径）
- 主路径改为 **AudioDecoder(AAC) → AudioBufferSourceNode 直接播放**：绕开 MSE 的大缓冲，电脑声音延迟从几百毫秒降到约 50–80ms；手机端或浏览器不支持时自动回退 MSE。
- **修复 MSE 兜底一直失败的问题**：手写 fMP4 音频 init 段的 `esds` 长度写错、`hdlr` 名称缺少结尾 `\0`，Chrome 的 MP4 解析器直接拒绝（此前网页端“没声音”的另一半真因）；同时兼容 Chrome 重复触发 `sourceopen`。
- 自动播放策略：首帧音频到达但浏览器未解锁时提示「点击页面任意位置后开启电脑声音」，任意点击/按键后立即出声。

### 2. 切换横屏/竖屏“卡住/失灵”
- WebCodecs 路径保留最后一帧：点旋转/改窗口大小/进出全屏时**立即用缓存帧重绘**，不再依赖“下一帧到达”——手机画面静止时旋转按钮也能即时生效。
- MSE 旋转改用 `requestVideoFrameCallback` 驱动，并且不再用 `display:none` 隐藏 `<video>`（Chromium 会因此暂缓解码），旋转播放不再冻结。
- 画布后备缓冲限制在约 130 万像素（横屏全窗口时约减 30% 绘制量），旋转瞬间不再掉帧。

### 3. 丢帧优化（服务端 + 浏览器）
- **服务端音频独立队列**：音频帧此前混在视频队列里，且“音频编码配置”包 bit0=1 被误判成视频关键帧，导致视频整段 GOP 被裁时音频一起被丢、还额外触发关键帧重置。现在音频走独立小队列（约 340ms 上限），优先发送、永不参与视频丢帧判断。
- **服务端低延迟视频预算从 ~112ms 放宽到 ~270ms**：Wi‑Fi 短暂抖动不再立刻丢整段 GOP 并卡在等 IDR；只有真实积压才请求新关键帧。
- **修复高码率下关键帧自身触发的重置循环**：不再把刚编码出的 IDR 大小当成积压（以前会导致 resetVideo → 新 IDR → 又 reset）。
- **浏览器端改为 rAF 合并呈现**：解码结果只保留最新一帧、下个刷新周期绘制；被超越的旧帧直接丢弃而不破坏解码参考链，主线程偶尔卡顿不再触发 needKey/IDR 等待。解码队列阈值从 3–8 帧放宽到 4–12 帧，IDR flush 冷却从 3s 降到 1.5s。

> Windows 客户端 v1.2.0 代码无需改动，与 v4.11.0 APK 配套使用即可。

## v4.10.0：修复电脑端没有声音 + 全屏/误触

- **音频包头标志修正（根因）**：音频包的 bit0 被同时用于“编码配置”和“关键帧”，而客户端按 bit0 判定配置，导致每一帧音频都被当成新的 AudioSpecificConfig：浏览器会不停重建音频管线，电脑端始终无声。现在 bit0 只表示编码配置；两侧同时兼容旧包（配置载荷固定很短）。
- 手机端缓存音频编码配置，新 WebSocket 客户端接入时立即补发，重连/后连接也能出声。
- Windows 客户端升级 v1.2.0：原生 AAC 解码 + SDL 低延迟音频输出（约 20–60ms）、底部“声音/静音”开关；全屏改为直接改窗口样式（不再重建句柄）；点底部按钮不会再误触手机画面。

## v3.0.0 重构：去掉 Shizuku，内置「无线调试 ADB + scrcpy-server」

旧版依赖 Shizuku App 提供 shell 权限，但 ColorOS 上切回应用时 Shizuku 容易停止服务甚至导致闪退。v3.0.0 把这条链路搬进 APK 内：

1. **APK 内置 ADB 客户端**（基于开源 `libadb-android` + SPAKE2 + Conscrypt/BouncyCastle，arm64 native 库随包打包）：直接连接 Android 官方的「无线调试」配对端口与连接端口，配对后保存 RSA 身份，后续免重装 Shizuku。
2. **用 ADB 启动内置 `scrcpy-server 3.1`**：通过 ADB `sync:` 把 `assets/scrcpy-server` 推到 `/data/local/tmp/lanmirror-scrcpy.jar`，用 `shell:` 以 shell 身份启动，再打开 `localabstract:scrcpy_<scid>` 的视频/控制通道。scrcpy-server 用 SurfaceControl 采集物理屏，**通知栏、控制中心、状态栏、导航栏都完整可见**，并通过原生控制协议注入触控/按键/文字（无需无障碍）。
3. **低延迟链路**：MediaCodec 硬件编码，`latency=1,i-frame-interval=1,max-bframes=0`；默认 H.265，浏览器不支持或编码失败自动改连 H.264；自动码率上限 12 Mbps，也可手动设置。画面通过 WebSocket（fMP4 + MSE）送到浏览器，支持分辨率/帧率/码率设置。
4. **修复触控协议**：`inject_touch_event` 数据包补齐 pressure 字段（32 字节），拖动走 `down → move → up` 连续触控；点击/滑动/三大金刚键/输入文字/锁屏/截屏/音量/通知栏/控制中心均可用。
5. **应用内不再包含 Shizuku SDK/Provider/权限**，也不会因 Shizuku 停止或 binder 断开而闪退。




## v4.9.0：可切换的鼠标指针样式

- **新增「鼠标指针」设置**（画面设置 → 鼠标指针），四档可选并自动保存到浏览器本地：
  - **圆点（默认）**：隐藏系统指针，改为 20 px 高对比圆环 + 薄荷绿中心点；按下时圆环放大高亮，兼顾触控位置与拖动反馈。
  - **准星**：保留原精准十字指针。
  - **箭头**：系统默认箭头指针。
  - **隐藏**：仅保留点击波纹，适合录屏或纯观看。
- **圆点指针低延迟跟随**：同时监听 `pointermove` 与 Chromium 的 `pointerrawupdate`，只用 `transform: translate3d()` 更新位置，不触发排版；拖动滑出手机画框时圆点会继续跟随鼠标，直到松手才恢复系统指针。
- **顺手修复**：把流畅策略按钮的点击监听从 `renderSettings()` 中移出，避免设置面板每刷新一次就重复绑定一次监听器；按钮提示文案同步为「硬解优先」。

## v4.8.0：参考 MoonlightWeb 改为硬解优先的双模式

MoonlightWeb 默认**硬解优先**：先用 `VideoDecoder.isConfigSupported({...config, hardwareAcceleration:'prefer-hardware'})` 明确探测硬件解码器，支持才配置 `prefer-hardware`；不支持则同一编码先用软件 WebCodecs 兜底，而不是直接切 MSE/换编码；只有 HDR 回读/增强路径需要 CPU 可读帧时才强制 `prefer-software`。参考这一策略，把两种流畅策略统一改为硬解优先（独立实现）：

- **极速（H.264 优先 · 硬解优先）**：编码顺序 H.264 → H.265 → AV1；每条编码按 `prefer-hardware` → `prefer-software` → `no-preference` 打分，硬件 H.264 优先，硬件不可用时先尝试软件 WebCodecs，最后才 MSE。之前极速档强制 H.264 软解。
- **自动（现代编码优先 · 硬解优先）**：编码保持现代编码优先（硬件 AV1 > 硬件 H.265 > 硬件 H.264；软件路径优先 H.264/H.265，不优先软解 AV1）；WebCodecs 不可用才落到 MSE，不再把 MSE 排在软件 WebCodecs 前面；实际配置阶段 `probeWcConfig` 也按 `prefer-hardware → prefer-software → no-preference` 依次回退，避免硬件探测失败直接掉到 MSE。
- 无头 Chromium 回归：无 GPU 环境自动退到 H.264 软件并显示 `极速 软解`；模拟 `prefer-hardware` 支持时页面探测选择 `WebCodecs 硬解`、顶栏显示 `硬解`，E2E 无报错。真实 Windows Chrome/3070 的硬解表现待实测。

## v4.7.0：参考 MoonlightWeb 的解码队列与 HEVC 呈现修正

参考 MoonlightWeb（GPL-3.0，仅参考思路独立实现，不复制其代码）浏览器端实测与源码后的取舍：

- **渲染后端不动**：MoonlightWeb 在 Windows Chrome 的实测显示 SDR 无增强时 **主线程 Canvas2D（desynchronized）最快**；WebGPU 平均多 4–12 ms，WebCodecs+OffscreenCanvas Worker 实测无收益（auto 默认关闭），`<video>` 慢 35–90 ms；WebGL2 只在 Firefox/iOS 或做超分增强时更优。因此继续用现有 Canvas2D desync 路径，不引入游戏引擎/WebGPU。
- **突发容忍的 WebCodecs 背压**：原先 `decodeQueueSize > 3` 立即丢 delta、等下一个 IDR，瞬时抖动也会触发整条流回 IDR，容易卡顿循环。现在按 MoonlightWeb 的时间策略改为：队列超阈值（约 100 ms 帧数，3–8 帧）先解码穿过突发；持续 >200 ms 才丢 delta 并请求 IDR（请求 300 ms 节流）；持续 >1 s 重建解码器；关键帧到来时若前面仍压着 ≥250 ms 的旧帧且距上次清理 ≥3 s，则 `reset()+configure()` 清掉陈旧帧并恢复 CSD 后再喂关键帧。
- **Windows Chrome HEVC NV12 残影防护**：检测到 HEVC `NV12` 硬解帧时，Canvas2D 使用 `globalCompositeOperation='copy'` 绘制，并在前 30 帧用 1×1 `getImageData` 做轻量 GPU 同步（只对 HEVC NV12 路径生效，H.264 软解默认极速档不受影响）。
- **未采用**：FramePacer 自适应 25 ms 抖动缓冲（MoonlightWeb 默认关闭，Wi‑Fi 下会明显加延迟）、WebGL/WebGPU 渲染、Worker 化、WebRTC 传输；这些要么无收益要么代价高于当前局域网低延迟优先目标。

## v4.6.0：画布按显示尺寸 1:1 渲染 + 触控首帧即发

- **画布 1:1 backing store**：WebCodecs/旋转画布由固定按解码尺寸（如 1080×2376）改为按屏幕实际显示框（CSS 像素 × DPR，上限 1.5）绘制，每帧省掉合成器对 1080p 大画布的缩放与显存/填充带宽；窗口缩放、全屏、手动旋转都会自动重新贴合，且全屏时画布元素就是视频实际内容区域，带黑边时触控坐标也能精确映射。
- **拖动触控零排队**：增强模式 move 不再固定等 4ms 定时器，命中 125–250Hz 鼠标时每个原始位置立即发出，仅对 1000Hz 以上鼠标按 2ms（500Hz 上限）合并；down/up 仍会先刷出待发 move，顺序不变。
- **关于垂直同步（vsync）**：页面无法关闭浏览器合成器/Windows DWM 的 vsync；极速档已使用 `desynchronized: true` 低延迟画布、解码回调内直接 `drawImage`，页面 JS 没有任何 rAF 等垂直同步的代码。若想进一步试验，只能给 Chrome/Edge 快捷方式加启动参数 `--disable-gpu-vsync --disable-frame-rate-limit`（整浏览器生效，可能撕裂/增加 GPU 占用，页面内做不到）。

## v4.5.0：浏览器低延迟链路（对齐轻客户端手感）

- **流畅策略（画面设置 → 流畅策略）**：默认「极速低延迟」= 优先 WebCodecs **H.264 软解**（optimizeForLatency，走渲染进程本地解码，避开浏览器 GPU 进程解码队列与硬件解码帧缓冲）；可切回「自动（硬解/现代编码优先）」保留 AV1/H.265 硬解优先逻辑。
- **修复 WebCodecs 关键帧识别**：H.264 改用 `avc1` 配置，并把 CSD（SPS/PPS）插在 AUD 之后再送入解码器（原先拼在 AUD 前，新版 Chromium 会判定非关键帧并报错/回退）；横竖屏新 config 自动重建解码器。
- **渲染热路径瘦身**：稳定帧只调用一次 `drawImage`，不再每帧重建 canvas transform/切换 class；状态轮询不再反复重建隐藏的设置面板与布局；全屏悬浮控制条关闭 `backdrop-filter` 模糊；画布去掉透明度过渡。
- **操控延迟**：增强模式下鼠标按下立即发送 `touch down`（不再等松手后 `/api/tap` 或移动 9px 阈值）；拖动监听 `pointerrawupdate` 并按 4ms 合并发送 move，滑出画框仍持续捕获。
- **顶栏指标**：新增 `收→画 Xms`（WebSocket 收到帧到绘制提交的耗时，便于和 Windows 客户端对比）。

## v4.4.0：滑出手机画框后继续拖动

- **增强模式（scrcpy 连续触控）**：拖动坐标不再夹在手机画框边缘。鼠标移出画框后继续按真实位移发送超出屏幕范围的触控坐标（Android 原生允许手势开始后手指/触控点移出屏幕边界），画框外往右滑、往左滑、斜向滑都会继续生效。
- **兼容模式（无障碍滑动）**：无障碍滑动必须从屏幕内开始，因此鼠标移出画框后会在最近的屏幕边缘生成方向、位移一致的等效滑动（例如在右边缘持续产生向右滑动），越过右/左/上/下边界都能继续操作；重新移回画框内时恢复跟手坐标。
- **兼容模式指令队列**：仅合并首尾严格相连的拖动分段，避免把画框外连续边缘滑动错误合并；队列积压时优先丢弃最旧的滑动/移动指令，防止松手后还在延迟执行。

## v4.3.0：切回标签页自动重连 + 滑出画面持续捕获鼠标

- **标签页切回自动重连**：浏览器从其他标签页切回时主动重建一次画面链路（重新请求关键帧和音频），同时清理后台期间可能卡住的鼠标手势；页面从往返缓存恢复（`pageshow`）也会重连。
- **指针持续捕获**：拖动改为在 `window` 级监听 `pointermove` / `pointerup` / `pointercancel`，鼠标滑出手机画框、划到两侧工具栏或松开在画面外仍会持续发送拖动并在松手时正确结束；窗口失焦、隐藏页面时自动释放手势。
- **修复鼠标卡死**：如果浏览器在窗口外丢失了 `pointerup`，下一次按下会用同一鼠标指针自动恢复手势，不再一直提示“暂不支持双指缩放”。
- **兼容模式拖动队列合并**：手机端把排队中的连续 `/api/swipe` 合并为「最早起点 → 最新终点」的一段，避免无障碍 `dispatchGesture` 回调较慢时排队堆积造成拖动发粘。

## v4.2.0：移除延迟模式开关 + 三大金刚键移到底部 + 兼容模式默认选中

- 删除「画面设置」里的延迟模式（低延迟 / 平衡）切换及其前后端配置字段，固定使用原有默认低延迟参数；保留「跳到最新画面」。
- 浏览器端：返回 / 主页 / 任务 三键移出左侧工具栏，固定到手机画框下方；仅图标无文字，等高 3 等分；宽度跟随手机画框（竖屏时为手机宽度，横屏时取画框短边即等同于竖屏宽度），横屏与全屏同样位于底部；全屏空闲时自动隐藏。
- 手机端：修复启动时两个模式 Tab 都未高亮的问题，启动即刷新 Tab 选中态；首次进入默认选中兼容模式（旧版本自动写入的增强模式偏好会迁移一次），之后保留用户手动切换。
## v4.1.0：连接自动择优（AV1/H.265/H.264）+ 网络质量自适应

- **自动选择最优编解码**：连接前探测手机硬件编码器（`/api/status` 新增 `encoders`，按 scrcpy 模式过滤 AV1）与浏览器解码能力（WebCodecs 硬解 > MSE > WebCodecs 软解，同档位现代编码优先 AV1 > H.265 > H.264），再按排序依次尝试并保留失败回退；增强模式新增 `/ws/av1` 与 scrcpy-server `video_codec=av1`，兼容模式仍只启用 H.265/H.264。
- AV1 在浏览器端走 WebCodecs 原始 OBU 路径，把 csd 序列头随关键帧送入解码器；MSE 路径不支持 AV1 时自动跳过。
- **连接时网络质量探测**：页面打开首次连接前先执行轻量测速（新增 `GET /api/ping` RTT/抖动探测与 `GET /api/speed` 2 MB 流式测速，浏览器读取约 320 ms 后取消），按实测带宽与 RTT 选择档位并调用 `/api/config` 下发分辨率、帧率、自动码率与延迟模式：
  - 优（≥40 Mbps，RTT≤22ms）：1080p · 60 FPS · 低延迟
  - 良（≥24 Mbps，RTT≤45ms）：960p · 45 FPS · 低延迟
  - 一般（≥12 Mbps）：720p · 30 FPS · 平衡
  - 较差（≥5 Mbps）：540p · 24 FPS · 平衡
  - 弱：540p · 15 FPS · 平衡
- 自动适配只在本页首次连接执行一次，之后手动调整设置或断线重连不会被覆盖；刷新页面重新测速。连接成功会提示「已按网络自动适配：分辨率 · 帧率 · 码率」。

## v4.0.0：低延迟 / 平衡双档 + 跳到最新画面 + 界面状态修复

- **低延迟 / 平衡两档（画面设置）**：默认保留平衡档。低延迟档同时把视频 WS 发送预算从 1/8 收紧到约 1/14、MSE 队列预算压到约 0.22 秒、WebCodecs 解码队列上限降到 1 帧、追帧阈值和自动跳转阈值大幅收紧，并在背压时更快请求新的关键帧；适合优先保证“看到的就是最新画面”，允许舍弃旧帧。平衡档保持 v3.9.0 行为。设置会持久化在手机端，浏览器重连自动带上当前档位。
- **跳到最新画面**：画面设置新增按钮，主动丢弃浏览器里已缓冲的旧画面并立刻请求手机重建关键帧，用于突发卡顿后快速追上实时画面。
- **横竖屏切换后侧栏回到原位**：`syncLayout()` 每次都先用最新真实解码尺寸（含手动画框旋转）校正画框方向，再判断横屏布局，并在下一帧布局完成后再定位一次侧栏，避免手机旋转回竖屏后仍因旧尺寸状态把操作按钮留在底部。
- **文案与手机端默认状态**：电脑端「多任务」改为「任务」；手机端默认进入增强模式，兼容模式面板与其独立管理，不再把两套选项同时展开。
- **本机直连通道（实验性，自动回退）**：`ScrcpySession` 优先通过 Android `LocalSocket` 直连 scrcpy 的 abstract socket，省去 ADB 转发层；若 ROM/SELinux 拒绝则自动回退既有 ADB 通道，视频/音频/控制三个流一致处理。该路径尚未在真机上单独确认是否被放行，状态阶段会显示「已使用 scrcpy 本机直连通道」。
- 回归：无头 Chromium 验证横屏底置 → 竖屏侧栏回位、过期状态不再把竖屏改回横屏、低延迟档请求体与按钮状态、跳到最新画面动作；APK 签名、zipalign 与版本校验通过。

## v3.9.0：旋转只控电脑画框 + 全控制链路 WebSocket 化

- **旋转语义纠正**：浏览器「自动 / 横屏 / 竖屏」只控制电脑端画框，不再修改手机系统旋转。自动档直接跟随真实解码帧尺寸；手动横竖屏在 canvas 上旋转呈现，触控坐标同步逆变换，避免点偏。首次启动会清除旧版 `rotate_mode` 偏好，并解除旧版可能遗留的手机横竖屏锁定一次，之后不再干预。
- **操控延迟根因修复**：此前每个点击、触控 move/up、滑动、按键都新建一次 HTTP 连接，拖动时持续握手/排队。现全部复用视频 WebSocket：浏览器按每帧合并触控 move，手机端独立控制线程串行写入 scrcpy，过期 move 服务端再次合并；按钮/键盘走同一长连接并支持响应/错误提示，HTTP 仅作无 WS 时兜底。
- **视频队列进一步防积压**：低延迟 WS 客户端软超预算立即请求编码器重启拿新 IDR；严重积压只保留最新关键帧或整 GOP 重同步，且修复了“大关键帧超过预算被误删”的边界。
- **编码参数落地**：scrcpy `video_codec_options` 增加 `latency=1,max-bframes=0,bitrate-mode=1`（低延迟、无 B 帧、恒定码率），保留 1 秒关键帧间隔；WebCodecs 解码积压 >2 帧即跳下一关键帧并请求重同步。
- 回归：真实 H.264/H.265 流 WebCodecs 出帧、横屏布局、全屏侧栏、手动画框旋转、旋转后触控坐标、点击/主页键 WS 发送均通过；APK 签名/zipalign 校验通过。

## v3.8.0：旋转同步修复 + 真正的零缓冲低延迟

- **横屏仍竖屏的根因与修复**：MainActivity 此前锁定 `screenOrientation="portrait"`，导致在 App 内点「横屏 / 自动」时系统无法旋转（user_rotation 设置被前台竖屏 Activity 压住），切到视频 App 又因 accelerometer_rotation 已被改成 0 而锁死竖屏。现已移除竖屏锁定（保留 configChanges 不重建 Activity），自动/横屏/竖屏三态真正作用于整机显示。
- **旋转信号修正**：核实 scrcpy 3.1 `SurfaceEncoder` 的 12 字节视频头只写一次（`headerWritten`），v3.5.2 的"中途视频头识别"分支是死代码，已删除；旋转真实信号是编码器重启后重新下发的 config（SPS/PPS 新尺寸）+ 按新尺寸编码的帧，尺寸由 `dimensionProvider`（实时显示尺寸 → scrcpyDims）给出，显示变化监听在 scrcpy 模式下同步更新状态尺寸；触控/滑动坐标改用实时尺寸，不再按旧竖屏尺寸缩放。
- **浏览器横屏布局修复**：WebCodecs 路径使用 canvas 而不是 `<video>`，旧守卫 `videoEl.videoWidth>0` 恒为假，状态轮询每 1.2s 把服务端旧尺寸写回 state，导致画框/侧栏退回竖屏。新增 `hasDecodedSize()` 统一按 canvas 或 video 的真实解码尺寸判定，并在首帧 markLive 时立即 syncLayout；解码尺寸变化即时刷新元信息与横屏布局。元信息新增「极速 / 兼容」标记区分 WebCodecs 与 MSE 路径。
- **延迟与丢帧**：
  - WebCodecs 客户端 WS 连接带 `?ll=1`，服务端进入低延迟模式：预算压到约 0.15s（原 ~1.2s），队列里一旦出现第二个关键帧就整 GOP 丢弃旧帧、只保留最新 GOP，不再积累多秒缓冲后再跳播。
  - scrcpy 模式下 WS 背压回调此前是空实现，队列溢出只能干等下一个自然关键帧；现接入 `requestEncoderSyncFrame`（700ms 节流），通过 scrcpy RESET_VIDEO 让编码器立刻重启并下发新 config + IDR 关键帧，快速回到实时。
  - WebCodecs 路径不再丢弃单个 delta 帧（会破坏参考链导致花屏/报错）；仅当解码队列 >6 帧时跳到下一个关键帧并请求手机立刻重建编码器。
  - MSE 兜底队列预算 0.8s → 0.5s。

## v3.7.0：WebCodecs 零缓冲快路径（极致低延迟）

- 借鉴 scrcpy 原生客户端原则（手动解码、立即渲染、丢旧保新），浏览器新增 WebCodecs 快路径：VideoDecoder 硬解（prefer-hardware + optimizeForLatency）+ canvas 2D desynchronized 每帧立即上屏，绕开 MSE 缓冲队列与 compositor 排队；decodeQueueSize>2 时直接丢 delta 帧（skip_frames 等价），不再整 GOP 裁剪跳播。
- Annex-B chunk 不带 description，编码串用 avc3/hev1 in-band 风味；config NAL 前置到首个关键帧；旋转时新 config 重建 decoder，canvas 随解码尺寸自适应。
- MSE 全链路保留为兜底：WebCodecs 不存在 / isConfigSupported 不支持 / decoder 报错（wcFailed 标记）时自动回退 MSE，再兜底 MJPEG；仅 MSE 不可用但 WebCodecs 可用的浏览器也能出画面。
- 输入/全屏/侧栏/横屏布局对 canvas 与 video 一视同仁（bindSurface、CSS 尺寸规则、object-fit contain）。

## v3.6.0：恢复 v1.0 式顶部双 Tab + 兼容模式无障碍服务落地

- 手机界面：顶部「增强模式 / 兼容模式」双 Tab（取代 hero 内三选 chips），两套独立管理面板：增强=无线调试配对卡+三步指南；兼容=兼容管理卡（录屏权限说明、MJPEG 兜底说明、无障碍状态与「去开启」入口）。Tab 切换即时切换面板与主按钮文案；旧 auto 偏好按是否已配对一次性迁移。
- 无障碍：RemoteControlService 此前已实现但从未在 manifest 声明，系统设置里根本看不到、无法开启，兼容模式遥控永远 no_accessibility。现补声明（BIND_ACCESSIBILITY_SERVICE + intent-filter + accessibility_service_config），系统列表名称「局域网投屏遥控」；兼容卡实时显示已开启/未开启，一键跳转系统无障碍设置。
- 兼容模式链路保持 v1.0 方案：MediaProjection 录屏 + H.265/H.264 + 浏览器 fMP4/MSE，MJPEG /stream 兜底；遥控走无障碍手势/全局键。

## v3.5.2：修复手机横屏后电脑仍竖屏画框

- 根因：scrcpy 在设备旋转时重启编码器并在视频流中途重写 12 字节视频头（codecId+宽+高）；旧解析把这段头当成帧 meta（pts/flags+size），导致尺寸永远停在初始竖屏值、后续包错位。现在识别中途视频头（高 32 位等于 codecId 且 size 为合理高度），更新 videoW/videoH 并等待新编码参数，config 广播带正确横屏尺寸，浏览器重建 MSE 后画框/元信息/侧栏随方向切换。
- 浏览器：状态轮询与 bootstrap 不再用服务端旧尺寸覆盖已解码的真实尺寸（live 且 videoWidth>0 时以解码尺寸为准），避免横竖屏来回跳。

## v3.5.1：侧栏贴近手机画框 + 恢复文字标签 + 修复兼容模式前台服务权限

- 布局：左右侧栏不再贴窗口边缘，而是跟随手机画框矩形定位（画框左/右外 10px、垂直居中），窗口 resize、画框尺寸变化、全屏切换时自动重排；空间不足或横屏时仍合并底部横排。全屏时侧栏贴视口两侧。
- 标签：所有按钮恢复图标+文字（10px），含声音/旋转状态字；底排同样带文字。
- 兼容模式：补声明 android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION。targetSdk 34 起以 mediaProjection 类型 startForeground 必须持有该权限，缺失即 SecurityException（通知文案「Starting FGS with type mediaProjection callerApp…」），导致兼容模式无法启动。

## v3.5.0：侧栏式控制布局 + 横屏底置 + 文案精简 + 丢帧调优

- 布局：控制按钮改为左右两条竖向侧栏（左=返回/主页/多任务/音量/通知栏/控制中心/截屏/熄屏，右=文字/键盘/声音/旋转/设置/全屏/重连），悬浮于画面两侧不占版面；全屏时同样侧栏叠加、闲置 2.6s 自动隐藏、动鼠标即现；手机横屏或窗口过窄时两条侧栏自动合并为底部单横排。按钮仅图标+悬停提示，声音/旋转保留两字状态。
- 文案：隐藏设置面板的实测摘要行与码率刻度小字，恢复推荐按钮缩短，工具条不再显示整排文字标签。
- 丢帧：自动码率上限 80→20 Mbps、系数 0.40→0.22（960p30 约 13.4 Mbps），浏览器队列预算 0.6→0.8s，追帧阈值 0.25/0.16/0.10→0.32/0.22/0.14、紧急跳 0.35→0.45s/冷却 600ms，减少整 GOP 裁剪造成的可见丢帧。

## v3.4.0：UHID 硬件键盘 + 声音/旋转快捷入口 + 横屏自适应

- 键盘：改用 scrcpy UHID 虚拟 HID 键盘注入（标准 boot-keyboard 描述符），Android 视为物理键盘：手机虚拟键盘不再弹出（并设置 show_ime_with_hard_keyboard=0），Ctrl/Alt/Shift 组合走系统级语义；浏览器侧拦截 F5/Ctrl+R 等可拦截快捷键，F11 映射为页面全屏；窗口失焦自动清空按键防卡键。兼容模式保留文本/全局键兜底。中文输入请用「输入文字」弹窗或手机输入法。
- 声音：工具栏新增声音按钮，循环 仅手机→仅电脑→同时（设置里同步显示）。
- 旋转：工具栏新增旋转按钮，循环 自动→横屏→竖屏（shell 设置 accelerometer_rotation/user_rotation，增强模式可用）；修复自动横屏时 MSE init 尺寸不更新导致的黑边/压扁：监听 video resize，按解码出的真实宽高重追加 init segment。

## v3.3.1：修复兼容模式启动崩溃 + 页面整体重构 + 全屏真正铺满

- 崩溃根因：CastService 在 manifest 只声明 specialUse，兼容模式 startForeground(MEDIA_PROJECTION) 抛异常被 catch 后 stopSelf，系统随后抛 ForegroundServiceDidNotStartInTimeException。修复：manifest 声明 specialUse|mediaProjection；onStartCommand 进入 ACTION_START 第一时间同步 startForeground（含重复启动/切换模式路径）；运行中切换模式会先停旧管线再启新管线。
- 全屏根因：#screenVideo 的 ID 级 width:auto/max-height 覆盖了全屏规则，画面缩在左上。修复：全屏用 ID 级规则强制 100%/contain 居中，stage 铺满视口纯黑无边框。
- 页面重构：取消左右侧栏与独立导航 dock，改为单列「画面居中 + 底部统一工具条」（导航三键 | 文字/键盘/熄屏 | 音量/通知栏/控制中心/截屏 | 设置/全屏/重连）；全屏时工具条变为底部居中图标浮层，2.6s 无操作自动隐藏、动鼠标即现。

## v3.3.0：兜底通道回归 + 两端界面重构 + 键盘/音频/熄屏 + 再降延迟

- 兜底投屏：恢复 MediaProjection 通道（无需无线调试）。手机端「自动 / 增强 / 兼容」三档：自动=已配对无线调试走 scrcpy，否则走系统录屏授权兜底；兼容模式遥控依赖「远程控制」无障碍服务。
- 音频：scrcpy 通道 AAC 音频流（audio_source=output）与兜底通道 AudioPlaybackCapture+AAC 硬编，浏览器 MSE 独立音轨播放并与画面追帧对齐；设置里「声音」三选：仅手机 / 仅电脑 / 同时（仅电脑时自动静音手机媒体流，停止投屏恢复）。
- 键盘：浏览器物理键盘直接操作手机（字符注入、Enter/退格/方向/Esc=返回 等功能键、Ctrl/Alt/Shift 组合 meta），工具栏「键盘」开关，输入框/弹窗聚焦时自动让行。
- 熄屏不锁屏：工具栏「锁屏」改为「熄屏/亮屏」开关；增强模式用 scrcpy 显示电源关闭 + PARTIAL_WAKE_LOCK 保持不自动锁屏；兼容模式用零亮度黑屏 Activity（屏幕 technically 常亮以维持采集）。
- 界面：删除两端多余小字提醒；全屏时隐藏顶栏/左栏/导航 dock，画面顶满视口，右栏变为紧凑图标浮层并 2.6s 无操作自动隐藏、动鼠标即现。
- 延迟：浏览器队列预算 0.9s→0.6s、手机端 1.2s→0.9s；追帧档 1.06/1.15/1.3，紧急跳播阈值 0.45s→0.35s、冷却 500ms；MSE 间隙跳播阈值 0.1s。

## v3.2.1：低延迟抗抖动——GOP 感知字节预算队列 + MSE 间隙跳播

- 现象：画面正常但延迟/丢帧频繁。根因：手机端 WS 队列仅 3 帧、浏览器队列仅 8 帧，超出即「清空等关键帧」；scrcpy 关键帧间隔 1s 且 3.1 的 RESET_VIDEO 只强制采集一帧、不能强制 IDR，因此每次 Wi-Fi/MSE 抖动都卡最多 1 秒。默认目标码率 24Mbps 时 1 个 GOP 约 3MB，3/8 帧的队列几乎必然溢出。
- 手机端：WS 视频队列改为字节预算（约 1.2s 码率流量，下限 2MB，随 /api/status 刷新），溢出时只整段丢弃队首 GOP（保留关键帧起的完整 GOP），解码器不再出现 GOP 中间空洞；仅单个 GOP 超预算时才清空等关键帧。
- 浏览器：接收队列同样改为字节预算（约 0.9s 码率流量，下限 600KB）+ 整 GOP 裁剪，替换「>8 帧清空」；MSE 追帧新增缓冲间隙检测跳播（整 GOP 裁剪留下的时间洞立即跳过，不再等 450ms 紧急跳播）；紧急跳播冷却 450ms→700ms，新增 lag>0.32s 时 1.25x 平滑追帧档。
- 预期：抖动时表现为短暂整段跳帧（画面连续、不花屏），而不是反复冻 1 秒；稳态延迟维持 0.1–0.3s。

## v3.2.0：修复视频读取线程优先级 API 误用（Priority out of range: -4）

- v3.1.9 真机已能推送并启动 scrcpy-server（日志出现 Device: realme RMX3800），但随即报 `scrcpy 启动失败：Priority out of range: -4`。
- 根因：`ScrcpySession` 用 `Thread.setPriority(-4)` 设置读取线程优先级；Java 线程优先级只接受 1–10，-4 是 `Process.setThreadPriority` 的常量，混用导致 IllegalArgumentException。
- 修复：Java 层改为 `Thread.NORM_PRIORITY + 2`；OS 层优先级改在 `readVideoLoop` 线程内用 `Process.setThreadPriority(THREAD_PRIORITY_DISPLAY)` 并 try/catch 兜底（个别 ROM 拒绝负优先级时不影响投屏）。

## v3.1.9：修复 sync 协议 ID 字节序（unknown command 53454e44）

- v3.1.8 真机日志：`sync FAIL: unknown command 53454e44`。54 45 4e 44 相关线索说明设备把我们的 SEND 头识别成了 0x53454e44 这个未知命令：sync 协议的 ID 是 4 个 ASCII 字符按**小端 uint32** 存放（`MKID('S','E','N','D') = 'S' | 'E'<<8 | 'N'<<16 | 'D'<<24 = 0x444e4553`），之前把 `0x53454e44` 按小端写出，实际字节是 `"DNES"`，所以设备直接拒绝。
- 修复：`AdbSync` 的 ID_SEND=0x444e4553、ID_DATA=0x41544144、ID_DONE=0x454e4f44，线上字节正好是 `"SEND"` / `"DATA"` / `"DONE"`；其余保持整包单 WRTE 推送与 FAIL 捕获。

## v3.1.8：整包单次 WRTE 推送 scrcpy-server，修复第二块数据等不到确认

- v3.1.7 真机日志：`ADB 写入等待确认超时（8000ms 未收到 OKAY，stream=2/61，payload=25112B）`——SEND 头和第一块（64KB）都收到了 OKAY，第二块 25112B 之后 adbd 不再回 OKAY；同时发现对端已 CLSE 但还有未读数据（例如 sync FAIL 响应）时，写线程看不到关闭信号，只会干等到超时。
- 修复：`AdbSync` 把整个上传（SEND 头 + 全部 DATA 帧 + DONE）组装成一个缓冲区，`AdbStream.write` 一次调用发出。安装包内 scrcpy-server 约 90KB，远小于协商的 256KB max payload，因此整包作为 **单个 WRTE 包** 发送，只需一次 OKAY 确认，不再有「后续 WRTE 不被确认」的问题；数据块大小改为 32KB。
- `AdbStream` 新增 `mPeerClosed`：收到对端 CLSE 立即唤醒等待中的写入方并报「ADB 流已被对端关闭」，不再干等 8 秒。
- 推送失败时自动读取 sync 流里设备已返回的响应并附在错误里（`sync FAIL: <设备原因>` / `设备响应: ...`），便于定位路径、权限或协议格式问题。

## v3.1.7：修复卡在「正在推送 scrcpy-server…」并补齐推送超时与分步诊断

- 根因：v3.1.6 定位到卡在 ADB sync 推送阶段——`AdbStream.write` 等待对端 OKAY 没有超时，`AdbSync` 读取 sync 响应也是无限阻塞；同时推送时把 8 字节头、路径、每个 64KB 数据块拆成多次极小 WRTE，每一笔都要等一次 OKAY，在无线调试链路上极易卡死且界面无法反映。
- 修复：`AdbStream` 写入等待 OKAY 增加 8 秒超时并报出 stream/payload 信息；`AdbSync` 把 SEND 头合并为一次写入、每个 DATA 块「8 字节头 + 数据」合并为一次写入，响应读取改为 15ms 轮询 + 12 秒总超时并识别对端关闭。
- 推送过程分步上报页面：`打开 sync 通道 → 发送文件头 → 发送第 N 块（已发字节） → 发送完成标记，等待设备确认 → 推送完成`，任何一步卡住或失败都会直接显示在覆盖层与诊断文案里。
- `ScrcpySession.stop()` 会关闭正在进行的 sync 流，旧会话被新连接替换时不会再残留卡死的推送线程。

## v3.1.6：修复页面停在「正在连接手机画面…」不前进的问题

- 根因：scrcpy 模式下页面首次探测 `/api/status` 只要有一次失败或超过 1.8 秒，就会误落到 MJPEG 的 `/stream` 分支；而 scrcpy 模式不产生 MJPEG 帧，页面此后既收不到图也不会报错，永远停在初始文案。另外 WebSocket 握手没有独立超时，握手卡住时同样不会进入失败诊断。
- 修复：探测 `/api/status` 失败时不再降级 MJPEG，改为保持「正在连接」并每 0.7 秒重试；WebSocket 增加 5 秒握手超时（失败原因会写明 `websocket connect timeout (state=…)`）。
- 连接过程中页面覆盖层实时显示手机端进度（`手机端阶段：推送 scrcpy-server / 启动服务进程 / 等待视频通道 / 视频头 / 编码参数 / 首帧`），ADB 断开会直接提示自动重连。
- 修复切换标签页 / 网络恢复时重复触发重连把进行中的握手打断的问题；诊断信息拉取增加 4 秒超时，不再卡在「正在读取手机端诊断信息…」。

## v3.1.5：修复 ADB 流控导致「推送 scrcpy-server 失败 / 连接中断」

- 根因：上一版为了避免视频流积压，把 ADB 的 OKAY 确认延后到应用层读完才发，并强制「上一条 WRTE 没读完就再来一条 WRTE 就抛异常」。但 adbd 的 shell / sync 服务会连续下发多个 WRTE，结果连接线程直接抛 `StreamCorruptedException: ADB peer sent WRTE before the previous packet was acknowledged`，整条无线调试连接被自己的代码掐断，推送 scrcpy-server 随即失败。
- 修复：恢复标准 ADB 流控——收到 WRTE 立即在连接线程回 OKAY，接收数据进入无上限队列由读取线程消费（不再限制只能有一条未确认 WRTE，也不再因为迟到/未知流的数据包断开整条连接）。
- 写入侧仍严格遵守：每个 WRTE 等 adbd 回 OKAY 后再发下一条，避免被对端判定违规。
- 连接守护、自动重连、页面自动等待重试、ADB 记录保留。

## v3.1.4：修复点击投屏后无线调试断开导致的「无线调试尚未连接」

- ADB 连接改为「已连接就复用」：不再先断开旧连接再连新端口，避免一次失败的重连把原本可用的无线调试连接杀掉。
- 新增后台连接守护：连接一旦中断自动记录原因，并依次用上次成功端口、本机回环端口、自动扫描 32768–60999 端口重连（无线调试重启换端口也能自动找回）。
- 投屏服务启动时不再因无线调试短暂断开就直接失败；浏览器请求视频流时会先在后台重连再启动 scrcpy-server；页面检测到无线调试断开后自动等待重试。
- ADB 流收到已关闭流的迟到数据包不再连带关闭整条连接；连接失败遮罩新增「ADB 记录」，显示每次连接/断开的时间与原因。

## v3.1.3：修复 Edge 下 H.265 / H.264 均无法解码，补齐手机端诊断信息

- 视频参数（SPS/PPS、VPS/SPS/PPS）改为收齐后随首帧一起下发，兼容 ColorOS 把配置拆成多个包的情况；浏览器端对参数集去重，并兼容 Annex-B 与长度前缀两种格式。
- 页面首次建 MSE 前就把 `<video>` 切到可见层，首帧前等待关键帧，避免隐藏元素不解码、非关键帧导致 MSE 卡死。
- 切换编码时手机会主动停掉旧编码会话并关闭旧 WebSocket，解决 H.265 失败后回退 H.264 被旧连接占用的竞态；页面重试等待放宽。
- 精简 scrcpy 编码器附加参数（只保留 1 秒关键帧间隔），降低 ColorOS 编码器拒绝配置的概率。
- 失败遮罩现在直接显示 H.265 / H.264 各自的失败原因、手机端流程阶段、ADB 连接状态和 scrcpy 日志；scrcpy-server 意外退出会立即报错，不再只显示笼统的「浏览器无法解码」。

## v3.1.2：一键配对（通知栏输一次配对码，不用填端口）

- 首页新增「打开无线调试」「开发者选项」两个快捷按钮，直接跳到系统对应页面（ColorOS 若无独立无线调试页则回退到开发者选项并提示）。
- 点「一键配对」/「一键开始投屏」时（首次只需允许一次通知权限）：
  1. App 常驻一条「局域网投屏：输入配对码」通知，并自动跳去「无线调试」页面。
  2. 在无线调试页点「使用配对码配对设备」，下拉通知栏，在通知上点「输入配对码」直接键入 6 位数字（和 Shizuku 的通知栏配对方式一样，不需要「通知使用权」权限）。
  3. App 自己通过 mDNS 找配对端口和连接端口，自动配对、连接；不用再填 IP / 端口。
  4. 从「一键开始投屏」进入时，连接成功后点通知或返回 App 就会自动开始投屏；从「一键配对」进入则只完成连接。
- 自动配对失败时才退回原来的「手动填写」对话框（已自动填好已识别端口和已输入的配对码）。
- 通知栏配对失败时通知本身带「重试 / 重新配对 / 取消」，不用回 App。

## v3.1.2：修复「没有找到配对端口」

- 重写 mDNS 发现逻辑，与 Shizuku 保持一致：兼容 IPv4 / IPv6 / 带 scope 的地址，只接受「地址属于本机网卡且该端口确实在 127.0.0.1 上被占用」的服务；区分配对/连接服务不再依赖可能重名的服务名；解析失败会自动重试。
- 收到配对码时重启一次 mDNS 发现（带 300ms 间隔，避免 ColorOS 上 `FAILURE_ALREADY_ACTIVE`），并固定连 `127.0.0.1` 进行配对。
- 2.5 秒内 mDNS 仍未给出配对端口时，自动扫描 127.0.0.1 临时端口段（32768-60999）作为兜底：找到候选端口后用短超时逐个尝试配对，再用其余候选端口兜底连接。
- 诊断信息里增加 `mDNS=... scan=[...]` 状态，方便再次排查。

## v3.1.2：修复 Edge 下「当前浏览器无法解码视频」/ H.265 无法回退 H.264

- 原因一：浏览器关闭 H.265 WebSocket 后立即连接 H.264，手机端旧连接关闭回调尚未处理，导致 H.264 请求被当成「其他页面正在使用另一种视频编码」拒绝，最终误报浏览器无法解码。现在手机端收到另一编码请求时会主动停止旧编码会话并切换到请求的编码，同时关闭旧编码的 WebSocket。
- 原因二：scrcpy 会话启动 + 首帧时间可能超过原来的 2.8 秒 WebSocket 配置超时，导致连接被提前判失败并连续超时。已把配置等待放宽到 9 秒、首帧等待放宽到 8 秒；编码回退之间增加 180ms 间隔。
- H.265 探测列表补充 `.90` 约束的常见 codec string（如 `hvc1.1.6.L150.90`），Edge 支持 HEVC MSE 时优先 H.265，否则自动 H.264，不再显示误报。

## 首次使用（只需配对一次）

1. 手机装好 APK，连上与电脑同一个 Wi-Fi（手机开热点也可以）。
2. 打开「局域网投屏」，点**一键配对**（或直接点主按钮「一键开始投屏」）：
   - 第一次只请求「通知权限」（用于显示可输入配对码的通知），没有其他特殊权限。
   - 允许后 App 自动打开「无线调试」页；打开无线调试开关，点「使用配对码配对设备」。
   - 下拉通知栏，在「局域网投屏：输入配对码」通知上点**输入配对码**，直接键入弹窗里的 6 位数字发送。
   - 通知变为「无线调试已连接」即完成，端口全程自动识别，无需手填。
3. 如果自动流程没走通，可点首页「手动填写」：选填已识别端口后点「配对并连接」；或点「打开无线调试」/「开发者选项」重新进入系统页面。
4. 建议点「应用设置」→ 耗电管理/电池 → 允许后台运行、自启动，避免 ColorOS 回收前台服务。

> 系统关闭无线调试、重启手机或系统更换端口后，需要重新打开无线调试；回 App 点「连接」或直接点「一键开始投屏」通常会自动重连，配对失效时重新走一次一键配对即可。

## 开始投屏

1. 已连接无线调试时，点 **一键开始投屏**（首次会请求通知权限，允许即可）。无需系统录屏弹窗，也不会跳到 Shizuku。
2. 页面显示访问地址（如 `http://192.168.1.23:8080`，端口从 8080 起自动尝试 8080–8091），在电脑 Chrome / Edge 地址栏打开。
3. 页面自动选择 H.265 → H.264；右上角显示当前通道与分辨率/FPS；右上角「画面设置」可调分辨率（540p/720p/960p/1080p/原生）、帧率（5–60）、码率（自动/手动 2–100 Mbps）。
4. 浏览器操作：
   - 单击＝点按；按住拖动＝连续触控滑动；长按＝长按；右键＝返回
   - 底部三大金刚键：返回 / 主页 / 多任务
   - 左侧快捷：音量−、音量+、通知栏、控制中心、截屏
   - 右侧快捷：画面设置、输入文字、锁屏、全屏、重连
5. 结束时在 App 点 **停止投屏** 或通知栏停止。

## 故障排查

- 页面底部「诊断信息」可查看：无线调试连接/配对状态、已保存端口、本机 IPv4、最近崩溃/系统退出记录，可一键复制。
- 手机 App 提示「等待 scrcpy 视频通道超时」：看诊断信息中的 ADB 状态；重新打开系统无线调试后回 App 点「连接」或重新配对。
- 若浏览器只支持 H.264 或 HEVC 不支持，页面自动改连 H.264；两种编码都提示不支持时请换新版 Chrome / Edge。
- 仅可信局域网使用：投屏期间同一网络内知道地址的设备都可查看并操作手机。

## 源码与许可

- `scrcpy-server 3.1`：Genymobile scrcpy（Apache-2.0）
- `libadb-android`：libadb-android / scrcpy-android（GPL-3.0-or-later OR Apache-2.0；含本工程为 Java 8 所做的最小兼容修改）
- SPAKE2：`spake2-android`（Apache-2.0）源码直接编译
- Conscrypt 2.6.1 native 库（Apache-2.0）、BouncyCastle 1.84（MIT 风格 Bouncy Castle License）
- 构建：`./build-apk.sh`（无 Gradle，JDK 17 + Android SDK build-tools 34.0.0）

## Windows 客户端（v1.2.0，强烈推荐）

> **客户端延迟与稳定度更高，电脑上有条件时优先使用客户端体验更好。** 浏览器入口保持不变，仅在需要零安装/临时控制时使用即可。

发布包：`dist/LanMirrorClient-v1.2.0-win64.zip`（GitHub Releases 同步提供，自包含无需安装 .NET）。解压后运行 `LanMirrorClient.exe`，输入手机页面显示的地址（如 `192.168.1.23:8080`）即可连接；手机端使用 v4.17.0 APK（后连接客户端也能收到音频编码配置）。

- 全新深色极简界面：顶部品牌 + 状态胶囊 + 地址框 + 编码选择 + 连接按钮；中间圆角投屏画框；底部矢量图标 Dock（返回 / 主页 / 任务 / 熄屏 / 声音 / 文字 / 全屏）；内置品牌应用图标
- 电脑端声音：客户端内置 AAC 解码 + SDL 低延迟音频输出，底部“声音/静音”一键切换
- 低延迟链路：`TCP_NODELAY` 自建轻量 WebSocket；操控事件驱动发送（按下/抬起优先、move 最新值合并、发送缓冲池化）；收包零拷贝 Memory 重载；自定义 `WM_APP` 消息替代每帧 `BeginInvoke`；SDL2 优先 D3D11 并关闭 vsync，只呈现最新帧
- 细节稳定性：窗口缩放/全屏切换立即重绘最后纹理；断线重连清空旧画面与统计；DWM 深色标题栏 / Win11 圆角；横竖屏自动适配窗口比例；鼠标滑出画框持续拖动
- 操作：左键触控、右键返回、中键主页、滚轮滑动、基础键盘与 Ctrl+V、文字输入框、熄屏/亮屏、F11 全屏；状态栏显示分辨率/FPS、解码耗时、收→显耗时、RTT、丢帧
- 技术栈：C# .NET 8 WinForms + SDL2 2.32.10 + FFmpeg 8.1（H.264/HEVC 低延迟单线程软解）+ FFmpeg.AutoGen
- v1.2.0 修复：全屏无效（窗口句柄被重建）、点底部按钮误触手机、电脑端无声音、画面句柄变化黑屏
- 限制：无 UHID 键盘、无 AV1；兼容模式仅可看画面，连续触控需手机增强模式
- 重新打包：`./build-client.sh 1.2.0`（需要 .NET 8 SDK；输出 `build/win-client/publish` 与 `dist/LanMirrorClient-v1.2.0-win64.zip`）
- 客户端说明：`client-windows/README.md`；随包附带 `使用说明.txt`
