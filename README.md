
# AutoTask

本仓库以 [chenyubo10665/AutoTask](https://github.com/chenyubo10665/AutoTask) 的 `v1.6.9.28-beta` 源码为基础，可直接用 Android Studio 打开仓库根目录。配置好 Android SDK 后，运行 `./gradlew assembleDebug` 即可构建调试版。未配置通用签名时，Debug 使用默认调试签名，Release 生成未签名的 APK。

[Android 16 迁移说明](docs/ANDROID16_MIGRATION.md) · [功能差距计划](docs/feature-gap-plan.md)

一款支持[Shizuku](https://github.com/RikkaApps/Shizuku)和辅助功能的**自动任务**工具，[点击下载体验最新版](https://fir.xcxwo.com/tasker)。

## 简介

本应用专注于帮助您执行自动任务，相比于其他同类产品，本应用具有以下特点：

- 支持多种启动模式（**Shizuku**和辅助功能）
- 支持自定义常驻任务任务和一次性任务
- 支持手势录制，审查布局树等
- 不需要刻意保活便可常驻后台（两种模式默认系统保活）
- 省电且占用系统资源较少（事件驱动+协程，执行长时间任务也不阻塞CPU）
- 代码开源，安全可信
- Material 3 风格UI，实用美观

## 截图

| <img src="/app/screenshots/Screenshot_light_1.png" alt="pic_main" style="zoom:25%;" /> | <img src="/app/screenshots/Screenshot_light_2.png" alt="pic_test" style="zoom:25%;" /> | <img src="/app/screenshots/Screenshot_night_1.png" style="zoom:25%;" /> | <img src="/app/screenshots/Screenshot_night_2.png" style="zoom:25%;" /> |
|----------------------------------------------------------------------------------------|----------------------------------------------------------------------------------------|-------------------------------------------------------------------------|-------------------------------------------------------------------------|

## 实现

### Shizuku模式

利用Shizuku授予特权，使用安卓内置的 [UiAutomation](https://cs.android.com/android/platform/superproject/+/master:frameworks/base/core/java/android/app/UiAutomation.java)框架用于任务执行，详见 [ShizukuAutomatorService](https://github.com/xjunz/AutoTask/blob/master/app/src/main/java/top/xjunz/tasker/service/ShizukuAutomatorService.kt)。

> **注: **因为安卓系统只能注册一个`UiAutomation`服务，所以当自动任务服务激活时，其他`UiAutomation`会注册失败。如果您有需要（如自动化测试、Thanox），请先停止自动任务服务。反之亦然。
### 辅助功能模式

使用辅助功能自带的API框架用于实现任务执行，详见[A11yAutomatorService](https://github.com/xjunz/AutoTask/blob/master/app/src/main/java/top/xjunz/tasker/service/A11yAutomatorService.kt)。

## 构建

Debug 和 Release 从 Gradle 用户目录的 `gradle.properties` 读取通用 PKCS12 签名配置。请使用密钥库的绝对路径。

```properties
common.signing.storeFile=xxx
common.signing.storePassword=xxx
common.signing.keyAlias=common
common.signing.keyPassword=xxx
```

## 注意事项

本项目仅供学习交流使用，禁止用于商业用途或非法用途！

## License

本应用基于[Apache-2.0 License](LICENSE)开源，请在开源协议约束范围内使用源代码 。

*Copyright 2023 XJUNZ*
