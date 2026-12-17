# AutoTask

一款支持 **Root**、[Shizuku](https://github.com/RikkaApps/Shizuku) 和辅助功能的 Android **自动任务**工具。

最新版本与各版本更新日志请前往 [GitHub Releases](https://github.com/lmk26/AutoTask/releases) 查看，问题反馈请提交至 [Issues](https://github.com/lmk26/AutoTask/issues)。

## 项目来源与致谢

本项目基于以下开源项目进行二次开发与维护，谨向原作者及社区维护者致谢：

- 原项目：[xjunz/AutoTask](https://github.com/xjunz/AutoTask)（原作者 `xjunz`）
- 社区维护版：[chenyubo10665/AutoTask](https://github.com/chenyubo10665/AutoTask)（基于其 `v1.6.9.28-beta` 源码继续开发）

## 主要新增与改进

- **新增 Root 运行模式**：基于 `libsu` 守护服务直接运行特权自动化引擎，无需依赖 Shizuku，支持开机自启及覆盖安装后自动恢复服务。
- **修复重启与重装稳定性问题**：修复设备重启或应用重装后无障碍权限丢失、服务自动停止以及任务未自动生效的问题。
- **兼容旧版任务导入**：支持直接导入并转换原版 `.xtsk` 格式任务文件。

## 特性

- 支持三种工作模式：**Root**、**Shizuku** 和 **辅助功能**
- 支持自定义常驻任务和单次任务
- 支持手势录制、布局树审查等能力
- 事件驱动 + 协程执行，省电且占用系统资源较少
- Material 3 风格 UI，代码开源

## 截图

| <img src="app/screenshots/Screenshot_light_1.png" alt="pic_main" style="zoom:25%;" /> | <img src="app/screenshots/Screenshot_light_2.png" alt="pic_test" style="zoom:25%;" /> | <img src="app/screenshots/Screenshot_night_1.png" alt="pic_night_1" style="zoom:25%;" /> | <img src="app/screenshots/Screenshot_night_2.png" alt="pic_night_2" style="zoom:25%;" /> |
|---|---|---|---|

## 运行模式说明

### Root / Shizuku 模式

通过 Root 守护进程或 Shizuku 授予特权，使用 Android 内置的 [UiAutomation](https://cs.android.com/android/platform/superproject/+/master:frameworks/base/core/java/android/app/UiAutomation.java) 框架执行任务，详见 [RootAutomatorDaemonService](app/src/main/java/top/xjunz/tasker/service/RootAutomatorDaemonService.kt) 与 [ShizukuAutomatorService](app/src/main/java/top/xjunz/tasker/service/ShizukuAutomatorService.kt)。

> **注**：Android 系统同一时间只能注册一个 `UiAutomation` 服务，当自动任务特权服务激活时，其他依赖 `UiAutomation` 的工具（如自动化测试、Thanox 等）会注册失败；如需使用其他工具，请先停止本应用服务，反之亦然。

### 辅助功能模式

使用系统无障碍服务 API 执行任务，无需 Root 或 Shizuku，详见 [A11yAutomatorService](app/src/main/java/top/xjunz/tasker/service/A11yAutomatorService.kt)。

## 构建

配置好 Android SDK 后，在仓库根目录执行：

```bash
./gradlew assembleDebug
```

未配置发布签名时，Debug 构建使用默认调试签名，Release 构建生成未签名 APK。

## 注意事项

本项目仅供学习交流使用，禁止用于商业用途或非法用途。

## License

本项目遵循原项目的 [Apache License 2.0](LICENSE) 开源协议，保留原有版权声明并在上述上游项目基础上进行了修改。使用、修改或再分发本仓库源代码请遵守 Apache-2.0 协议条款。

- *Copyright (c) 2022-2023 xjunz*
- *Copyright (c) 2026 chenyubo10665*
- *Modifications Copyright (c) 2026 lmk26*