# 升级到 Android 16 (API 36) 迁移说明

本文件记录把 **自动任务 (AutoTask)** 从 `compileSdk/targetSdk 34` 迁移到
**Android 16 (API 36)** 所做的全部改动、原因，以及尚未完成/需要你在本机验证的部分。

> **关于「安卓 17」**：目前 Android 17 尚未发布稳定版。本迁移以 **Android 16 = API 36**
> 为稳定目标（Google Play 要求自 **2026 年 8 月 31 日** 起新提交与更新必须 target API 36+），
> 同时把工具链停在对 **API 36.1（Android 16 QPR2）** 也有支持的 AGP 8.13.x 上，
> 后续要升到 37 时只需改版本号 + 少量 `SDK_INT_FULL` 判断。

---

## 1. 工具链升级

| 项目 | 迁移前 | 迁移后 | 原因 |
|---|---|---|---|
| `compileSdk` | 34 | **36** | 目标 API |
| `targetSdk` | 34 | **36** | 目标 API |
| `minSdk` | 24 | 24（不变） | 无需改动 |
| build-tools | 默认 33.0.1 | **36.0.0** | 与 compileSdk 对齐 |
| AGP | 8.1.2 | **8.13.2** | API 36 要求 AGP ≥ 8.9.1；8.13.x 同时支持 36 与 36.1 |
| Gradle | 8.0 | **8.14.3** | AGP 8.13 要求 |
| Kotlin | 1.8.21 | **2.2.20** | K2 编译器；旧版本无法配合 AGP 8.13 |
| Java source/target | 18 | **17** | AGP 8.13 的 JDK 下限是 17，18 不是 LTS |
| NDK | 未指定 | **25.1.8937393 (r25b)** | 显式锁定，避免 AGP 8.13 默认拉取 NDK 27 |

### 依赖升级（API 36 / edge-to-edge 所需的版本下限）

| 依赖 | 迁移前 | 迁移后 |
|---|---|---|
| `androidx.core:core-ktx` | 1.12.0 | **1.17.0** |
| `androidx.appcompat:appcompat` | 1.6.1 | **1.7.1** |
| `androidx.activity:activity-ktx` | 1.8.0 | **1.11.0** |
| `androidx.fragment:fragment-ktx` | 1.6.1 | **1.8.9** |
| `androidx.lifecycle:*` | 2.6.2 | **2.9.4** |
| `com.google.android.material` | 1.10.0 | **1.13.0** |
| `kotlinx-coroutines` | 1.7.3 | **1.9.0** |
| `org.lsposed.hiddenapibypass` | 4.3 | **6.1** |

> `hiddenapibypass 4.3` 早于 Android 16；`6.1` 是当前版本，用于应对 Android 16 更新的
> 非 SDK 接口限制名单。

`android.enableJetifier` 已关闭：项目已无遗留 support-library 依赖，而 Jetifier 与
AGP 8.x 的 non-transitive R class 冲突。`android.experimental.legacyTransform.forceNonIncremental`
也已移除（AGP 8.13 不再支持）。

---

## 2. API 36 强制行为变更的代码适配

### 2.1 Edge-to-edge（**强制，无法退出**）

targetSdk 36 起 `android:windowOptOutEdgeToEdgeEnforcement` 被弃用且忽略，
`android:statusBarColor` / `android:navigationBarColor` 也失效。

已做的改动：

- `themes_custom.xml` 的 `Base` 样式：**移除** `statusBarColor` / `navigationBarColor`
  （保留 `windowLightStatusBar` / `windowLightNavigationBar` 控制图标明暗）。
- `MainActivity`：`WindowCompat.setDecorFitsSystemWindows(window, false)`
  → **`enableEdgeToEdge()`**（androidx.activity 1.8+ 提供，会自动处理两条系统栏的透明度与图标对比度）。
- `ktx/Views.kt` 的 `applySystemInsets()`：默认 inset 类型由 `systemBars()`
  改为 **`systemBars() or displayCutout()`** —— 全屏边到边后内容会顶到刘海/挖孔区域，
  必须一并留白。

`MainActivity` 中 appbar 与 bottomBar 原本就已通过 `applySystemInsets` 自行消费 inset，
因此布局无需再改。`OverlayToastBridge` 的悬浮窗本来就用
`fitInsetsTypes = systemBars() or displayCutout()`，符合新规范。

### 2.2 预测式返回（Predictive Back）

targetSdk 36 起预测式返回默认开启，`onBackPressed()` 不再被调用。
本项目**无需改动**：

- `AndroidManifest.xml` 已声明 `android:enableOnBackInvokedCallback="true"`。
- 弹窗返回逻辑走的是 `ComponentDialog.onBackPressedDispatcher.addCallback`
  （见 `BaseDialogFragment`），即官方推荐的新 API。
- 各 Fragment/Dialog 里的 `onBackPressed(): Boolean` 是**项目自定义方法**，
  不是被弃用的 `Activity.onBackPressed()`，不受影响。

### 2.3 其他

- `AndroidManifest.xml`：`tools:targetApi="tiramisu"`(33) → **`"36"`**。
- 修复原有 bug：`res/xml/automator_service.xml` 的 `settingsActivity` 指向了
  **不存在的类** `top.xjunz.tasker.main.MainActivity`，已改为实际的
  `top.xjunz.tasker.ui.main.MainActivity`（辅助功能设置入口原本会跳转失败）。
- 悬浮窗使用 `TYPE_ACCESSIBILITY_OVERLAY`，不受 Android 16 对
  `TYPE_APPLICATION_OVERLAY` / SYSTEM_ALERT_WINDOW 的限制影响。
- 未使用被弃用的 `announceForAccessibility` / `TYPE_ANNOUNCEMENT`。

---

## 3. 升级过程中暴露并修复的真实兼容问题

这些不是「随手改改」，而是升级后编译/运行会直接失败的：

| 文件 | 问题 | 处理 |
|---|---|---|
| `ui/model/PackageInfoWrapper.kt` | **API 36 SDK 把 `PackageInfo.applicationInfo` 标注为可空** | 加 `requireNotNull` 统一解包 |
| `util/ApplicationIconLoader.kt` | 同上 | `?: return null` |
| `task/.../ApplicationCriterionRegistry.kt` | 同上 | 空值判断 |
| `ui/main/ColorScheme.kt` | Material 1.13 **移除** `R.attr.colorPrimary` / `colorError` 等 | 改为按名字解析主题属性（`String.attrId`），避免依赖库内部符号 |
| `ktx/PopupMenu.kt` | Material 1.13 移除 `R.id.title` | 改用 `androidx.appcompat.R.id.title` |
| `ui/widget/PopupListMenu.kt` | `popupMenuStyle` / `textAppearanceLargePopupMenu` 从 Material 移到 AppCompat | 改用 `androidx.appcompat.R.attr.*` |
| `task/.../AppletOption.kt`、`BoundsCriterion.kt`、`NumberRangeCriterion.kt` | Kotlin 2.x 下 **`inline val` 构造参数报错**（"Inline property cannot have a backing field"） | 去掉多余的 `inline` |
| `ktx/Resources.kt` | 新增 `String.attrId` 扩展 | 配套改动 |

`kotlin-kapt` **必须保留**：即使没有声明任何 `kapt(...)` 依赖，只要开启
`dataBinding`，`*BindingImpl` 类就是经由 kapt stub 流程生成的。移除它会导致
data binding 找不到自定义 `@BindingAdapter`（报
`Cannot find a setter for <TextView linkable>`）。

---

## 4. 验证情况（重要）

已验证：

- ✅ `:app` 及全部 6 个库模块 **编译通过**（`BUILD SUCCESSFUL`）。
- ✅ **22 个单元测试全部通过**（0 失败 / 0 错误）。
- ✅ 原生 `:ssl` 模块的 4 个 C/C++ 源文件（`apkprotect.cpp`、`md5.cpp`、`aes.c`、`base64.c`）
  用 NDK r25b 的 clang 直接编译**全部通过**（仅有若干警告，均为原有代码风格问题）。

未能在本机完成：

- ❌ **完整 `assembleDebug`（打包 APK）**。原因：`:ssl` 模块依赖 CMake+ninja，
  而本机沙箱禁止进程启动子进程，ninja 一执行构建边就会挂起（已用最小 ninja
  工程复现确认是环境限制，不是工程问题）。**请在 Android Studio 中执行一次
  `assembleDebug` 完成最终确认。**
- ❌ **`lint`**。同样在分析阶段被沙箱卡住，未跑完。

### 2 个本机环境问题（可能同样影响你）

1. **TLS 信任链损坏**：本机 Schannel 与 Java 均报 `SEC_E_NO_CREDENTIALS` /
   `PKIX path building failed`。根因是 `repo.maven.apache.org` 已换用新的
   Let's Encrypt 根证书 `Root YE`，而 JDK 内置的 150 个根证书里没有它。
   我通过构建补丁信任库解决。若你本机也遇到下载依赖失败，需要：
   ```powershell
   # 把 Root YE / ISRG Root X2 导入 JDK 的 cacerts（需要管理员权限）
   keytool -importcert -noprompt -trustcacerts -alias rootye `
     -file Root_YE.pem -keystore "$env:JAVA_HOME\lib\security\cacerts" -storepass changeit
   ```
2. **`~/.gradle` 与 `~/.android` 不可写**：需把 `GRADLE_USER_HOME` /
   `ANDROID_USER_HOME` 指向可写目录。

---

## 5. 后续可选事项

- **升级到 Android 17 (API 37)**：把 `compile_sdk_version` / `target_sdk_version`
  改为 37，并把 AGP 升到 9.2+（要求 Gradle 9.4.1+）。
- **⚠️ 注意 `SDK_INT_FULL`**：`Build.VERSION.SDK_INT` 在 36.0 与 36.1 上都是 **36**，
  无法区分小版本。若将来要针对某个 QPR 才有的 API 做判断，必须用
  `Build.VERSION.SDK_INT_FULL`，否则 `if (SDK_INT >= 36)` 在 36.0 设备上恒为真会导致崩溃。
- **大屏**：targetSdk 36 在最小宽度 ≥ 600dp 的设备上会忽略
  `screenOrientation` / `resizeableActivity` 等限制。目前仍可通过
  `android.window.PROPERTY_COMPAT_ALLOW_RESTRICTED_RESIZABILITY=true` 临时豁免，
  但该开关在 **API 37 将被移除**，建议尽早适配平板的自由窗口。
- **16 KB 页面大小**：这是 Google Play 针对 **targetSdk 35+** 的要求（2025-11-01 起），
  与本次迁移无关。本项目有原生 `.so`，建议用 NDK r27+ 并以
  `-Wl,-z,max-page-size=16384` 重新链接。
- **R8 Full Mode**：AGP 8.5 起默认开启，release 构建建议重新验证一次混淆结果。
