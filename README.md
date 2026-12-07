# 光传 · LightRelay 1.7

Android 8.0 及以上。两部手机各装一份，打开飞行模式即可使用。文件字节编码进动态二维码，由屏幕和后置摄像头传输。APK 使用相机和安装相关权限。

界面采用 Material 3 Expressive。模式按钮选中态使用动态主题的 Secondary Container，未选中态使用 Surface Container High。二维码颜色由编码协议决定。

## 下载

从本仓库的 Releases 下载与版本对应的 APK。Android 8.0（API 26）及以上可安装。

## 使用

1. 接收端进入「接收」，选黑白或彩色，与发送端保持一致，然后点「启动相机」。两种模式进入同一接收页，支持暂停、继续、切换镜头、重置取景和清空进度。
2. 发送端选择待传内容，在同一页选黑白或彩色，然后点「开始播放」。
3. 让二维码尽量占满接收端取景框，并保留四边白边。接收完成后可另存文件、复制文本或安装应用。黑白模式使用 SHA-256 校验。
4. 彩色发送点「暂停」会停在当前帧，点「全屏」可放大条码。点「退出全屏」或按系统返回键回到发送页。黑白发送暂停也会停在当前帧。接收端也可独立暂停或重开后继续扫码。切换发送内容时，在接收端清除上一笔接收进度。

| 入口 | 内容 |
| --- | --- |
| 文件 | 单文件保留原名，多选打包 ZIP |
| 媒体 | 选择本地图片、视频及音频，保留原始文件字节 |
| 剪贴板 | UTF-8 文本，或剪贴板中附带可读内容 URI 的文件 |
| 文件夹 | ZIP 保留目录层级和空目录，接收后可解压 |
| 应用 | 列出有桌面入口的已安装应用。单包为 APK，分包为 APKS。接收端发起系统安装确认 |

应用传输范围为安装包。应用私有数据、账号和设置不包含在内。分包能否安装取决于接收手机的架构、Android 版本、签名和所需配置分包。文件夹可选范围由 Android 系统文件选择器决定。

黑白单次传输上限 128 MiB。彩色单文件上限 31 MiB，包含压缩开销的协议长度另有限制。黑白模式默认 5 帧/秒，彩色模式默认 10 帧/秒。彩色模式的实际速度受照明、相机分辨率、显示尺寸和 Android System WebView 能力影响。

## CIMBAR 高速传输

发送页的「彩色」使用 CIMBAR，默认 B 码型。选好文件、媒体、剪贴板、文件夹或应用包后，点「开始播放」即开始编码。接收页选择「彩色」后点「启动相机」，自动识别四种 CIMBAR 码型。
| 码型 | 画幅 | 每帧有效喷泉数据约值 | 场景 |
| --- | --- | ---: | --- |
| B | 1024×1024 | 7,428 B | 默认，兼顾速度和识别 |
| Bu | 736×637 | 3,204 B | 较低分辨率，小画面 |
| Bm | 1024×720 | 5,076 B | 矩形画幅 |
| 4C | 1024×1024 | 7,440 B | 与旧 CIMBAR 编码器互传 |

容量按 libcimbar v0.6.9 参数计算，已扣除纠错和喷泉块头。实际文件吞吐还取决于压缩率、冗余量、对焦、显示与解码设备。

CIMBAR 使用 AirScan-QR 的 Web 交互和官方 libcimbar v0.6.9 WASM，在 Android 本地 WebView 中运行。暂停保留解码器状态，重新打开接收页面会重放已写入本地的编码帧。重开后继续扫同一路发送流。需要交替接收不同发送流时，先点「清空接收进度」。发送页的「已播 N 帧」仅表示屏幕已播放的帧数。WebView 或 WebGL 支持较弱的设备可选择黑白模式。

普通光传采集到的块按编号直接写到对应位置，顺序有缺口也会继续接受后续块。新版还短暂缓存先于文件头收到的帧，并在后续数据到达时重试已缓存的补偿帧。收发两端都可保留当前传输，重开后使用同一个发送项目继续。

## 传输格式

参考 OneSend 的动态视觉传输，以及 AirScan-QR 的高密度彩色码、冗余传输和按序暂停交互。AirScan-QR 采用 libcimbar 和喷泉码。黑白模式使用 LRQ 协议。彩色模式使用 CIMBAR 协议，可与 AirScan-QR 互传。

- 黑白延续 LRQ1，可与旧版光传的黑白模式互传。
- 数据包带传输 ID、块序号和 CRC32。控制包携带文件名、大小、类型和 SHA-256。接收端按偏移写盘、去重，完整通过 SHA-256 后才启用导出。文件名和内容通过二维码明文传输，SHA-256 用于完整性校验。
- 光传使用 ZXing 3.5.3。许可及通知见 `third_party/`。

## 构建

使用 Android Studio 打开此目录，安装 Android SDK 35 和 JDK 17。也可以运行 `./gradlew assembleDebug`（Windows 使用 `gradlew.bat assembleDebug`）。生成文件位于 `app/build/outputs/apk/debug/`。自行构建的 APK 需用同一签名才能覆盖安装已有版本。

Linux 或 macOS 可使用 `build-apk.sh` 构建并签名。设置 `APK_KEYSTORE` 和 `APK_KEY_ALIAS`，默认使用 Android SDK 中的 Build Tools 35.0.0，也可设置 `ANDROID_BUILD_TOOLS`。可将 APK 输出路径作为参数传入。

## 验证

将 `ZXING_JAR` 指向 ZXing 3.5.3 的 core JAR 后运行 `./test-optical.sh`，检查黑白和彩色编码、模拟 NV21 摄像头、解码和落盘。测试覆盖乱序、漏读后的重播、旧版接收的数据恢复、重复、续扫、写盘失败重试、校验失败和空文件。

运行 `./gradlew :app:lintRelease :app:testDebugUnitTest` 执行 Android 静态检查和界面测试。CIMBAR Web 测试位于 `tests/test_cimbar.py` 和 `tests/test_cimbar_ui.py`，使用 Python Playwright 和 Chromium。实机测试可开启飞行模式并关闭 Wi-Fi 和蓝牙，分别扫描文本、照片和应用包，再比较导出的文件字节。

## 上游与第三方许可

- [AirScan-QR](https://github.com/topcss/AirScan-QR) 提供彩色模式的 Web 界面和交互基础。原作者 Jack/topcss，MIT 许可见 `third_party/cimbar/MIT-AirScan-QR.txt`。
- [libcimbar v0.6.9](https://github.com/sz3/libcimbar/tree/v0.6.9) 提供 CIMBAR 编解码器。MPL 2.0 许可、对应源码和发布资源链接见 `third_party/cimbar/`。
- [ZXing](https://github.com/zxing/zxing) 提供二维码编解码。Apache 2.0 许可及通知见 `third_party/`。
