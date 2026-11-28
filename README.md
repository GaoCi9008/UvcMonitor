# UVC 监视器（UVC Monitor）

免费、开源的 Android UVC 采集卡监视器：把 USB 视频采集卡（HDMI → USB）接上手机或平板，即可全屏查看画面。

无广告、无内购、无任何付费功能。

![预览截图](docs/screenshot.jpg)

## 功能

- 1080p / 1440p 等分辨率实时预览（OpenGL 渲染）
- 分辨率切换（原地重协商，不销毁设备，避免黑屏）
- 帧率选择：自动 / 60 / 50 / 30 / 25 / 15 FPS，采集卡不支持时会提示
- 画面比例：原始比例 / 全屏裁剪 / 拉伸填满
- 画面旋转 90° / 180° / 270°
- 亮度、对比度、饱和度、色相调节，一键恢复默认
- 一键截图，保存到相册 `Pictures/UvcMonitor`
- 深色 / 浅色 / 跟随系统主题
- 预览时自动保持屏幕常亮
- 无视频信号提示与自动恢复

## 兼容性

- Android 8.0（API 26）及以上，需要支持 USB Host（OTG）
- Android 14+ 必须授予相机权限才能访问 UVC 设备
- 实测设备：一加 OPD2407（Android 16）+ HIGIBIS UHC07（MACROSILICON MS2130 方案）

## 安装

从 [Releases](https://github.com/GaoCi9008/UvcMonitor/releases) 下载 APK 安装即可。

首次连接采集卡时，系统会弹出 USB 设备授权，请选择“允许”；Android 14+ 还需允许相机权限。

## 构建

环境要求：JDK 17、Android SDK 34、Gradle 8.9（仓库自带 Wrapper）。

在项目根目录创建 `local.properties`：

```properties
sdk.dir=/path/to/Android/Sdk
```

然后编译：

```bash
./gradlew :app:assembleDebug
```

生成的 APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

> 请使用 `:app:assembleDebug`。直接执行 `assemble` 会尝试打包库模块的 AAR，而 `libausbc/libs/libnative-3.2.9.aar` 这类本地 AAR 依赖会导致该任务失败。

## 已修复的典型问题

- Android 14+ `PendingIntent` 必须使用 `FLAG_IMMUTABLE`
- Android 13+ 动态注册广播必须声明 `RECEIVER_EXPORTED`
- Android 14+ UVC 设备强制要求 `CAMERA` 运行时权限
- 切换分辨率黑屏：改为原地重新协商，不再销毁重开设备
- 切换分辨率后 `SurfaceTexture` 缓冲尺寸不同步导致花屏/黑屏
- 切换帧率/分辨率后长时间无画面：增加帧心跳看门狗与自动恢复
- 拔插采集卡后用户选择的分辨率和帧率丢失
- 切换主题不即时生效
- 通知栏/锁屏导致窗口失焦后画面异常

## 已知限制

- 部分采集卡（如 MS2130）会忽略 UVC 帧间隔请求，帧率始终跟随 HDMI 信号源，App 会检测并提示“不支持”
- 无 HDMI 信号时采集卡可能持续输出约 1 FPS 的黑帧；App 在多次自动恢复失败后会提示“无视频信号，请检查 HDMI 信号源是否开机”，信号恢复后自动出画面

## 许可证

本项目以 **GNU General Public License v3.0（GPL-3.0）** 发布，完整文本见 [LICENSE](LICENSE)。

> `libausbc` / `libuvc` / `libuvccommon` 中的部分代码来自 Apache-2.0 协议的 AndroidUSBCamera，并包含 BSD-3 等第三方组件。这些文件的原始版权头与许可声明必须保留；GPL-3.0 与上述协议兼容，组合作品整体按 GPL-3.0 分发。

## 第三方组件

- [AndroidUSBCamera](https://github.com/jiangdongguo/AndroidUSBCamera)（Apache-2.0），本项目的 `libausbc` / `libuvc` / `libuvccommon` 基于其源码并做了本地修复
- 原生层包含 libuvc（BSD-3-Clause）、libjpeg-turbo（IJG / BSD-3-Clause / zlib）、rapidjson（MIT）等第三方代码，版权与许可信息见 `libuvc/src/main/jni` 内各目录
