# 功能补齐方案（对照 v1.4.7r56）

> 基线：git `78953eb`。本方案按「先基础设施 → 再规则 → 最后界面」分批，每批可独立构建安装验证。
> 每条给出：补什么 / 放在哪个文件 / 用什么 ordinal。

---

## 0. 关键机制（动手前必读）

| 机制 | 说明 | 位置 |
|---|---|---|
| 完整 applet id | `registryId shl 16 or appletId` | `AppletOption.yield()` L304 |
| appletId 来源 | `option.appletId != -1` 时用它，否则 `字段名.hashCode() and 0xFFFF` | `AppletOptionRegistry.parseDeclaredOptions()` L37-38 |
| `@AppletOrdinal(0xNNNN)` 真实含义 | **不是 appletId，是 categoryId**：`categoryIndex = categoryId ushr 8`（决定归入哪个分类）、低字节 = 分类内排序 | `AppletOption.categoryIndex` L177 |
| 分类名 | 各注册表 `override val categoryNames: IntArray`，按下标取 | 各 Registry |
| 注册新规则组 | 加常量 → 建类 → 加入 `allRegistries` | `BootstrapOptionRegistry` L39-60 + `AppletOptionFactory` L95 |
| 引擎事件号 | 已用到 23 | `tasker-engine/.../runtime/Event.kt` |

**当前 registryId 分配表**（`BootstrapOptionRegistry.kt` L39-60）

```
条件类 0x00=Bootstrap  0x0F=Event  0x10=App  0x12=Time  0x13=Global
       0x14=Notification(已声明未使用!)  0x15=Text  0x16=UiObject
       0x17=Network   0x18=Image
动作类 0x50=Global  0x51=UiObject  0x52=Control  0x53=App  0x54=Text
       0x55=Gesture  0x56=ShellCmd  0x57=File  0x58=Vibration
流转类 0x60=UiObjectFlow
可用空位：0x19 0x1A 0x1B | 0x59 0x5A 0x5B 0x5C | 0x61
```

**各注册表 ordinal 已占用 / 建议新用位**

| 注册表 | 已占用 | 建议新用 |
|---|---|---|
| EventCriterion | 0x00-0x10（0x05 重复）0x19 0x1A 0x1D | 0x11, 0x1B 0x1C 0x1E 0x1F 0x20 0x21 0x22 |
| GlobalCriterion | 0x00, 0x10, 0x11 | 0x12 0x13 0x14 0x15 |
| NetworkCriterion | 0x01-0x04 | 0x00, 0x05 |
| TextCriterion | 0x00-0x04 | 0x05 0x06 |
| TimeCriterion | 0x00-0x09 | 0x0A 0x0B |
| UiObjectCriterion | 0x0000-0001 0x0100-0106 0x0200-0208 0x0300-0305 | 0x0400-040F（**新增分类**，见下） |
| UiObjectAction | 0x0001-0004 0x0101-0104 0x0110 0x0120-21 0x0130 0x0140 0x0148 0x0150-51 | 0x0111-011F, 0x0152-015F |
| ControlAction | 0x00-0x06 0x10 0x11 0x20(×2) | 0x07 0x08, 0x12-0x19, 0x21-0x2F, 0x30-0x3F, 0x40-0x4F |
| GlobalAction | 0x00-0x08 | 0x09 0x0A 0x0B 0x0C 0x0D 0x0E |
| ApplicationAction | 0x00-0x06 | 0x07 0x08 0x09 |
| TextAction | 0x00-0x03 | 0x04 0x05 |
| FileAction | 0x01-0x03 | 0x00, 0x04 0x05 0x06 0x07 |
| ShellCmd | 0x01 0x02 | 0x00, 0x03 |
| Vibration | 0x01 | 0x00, 0x02 |
| UiObjectFlow | 0 1 | 2 3 4 5 |
| Bootstrap | 0x00-0x0C 0x10-0x17 0x20-0x25 0x30 0x40-42 | 0x0D 0x0E, 0x18(已用) 0x19(已用), 0x26 0x27 0x28, 0x43(已用) 0x44(已用) 0x45(已用) 0x46(已用) |

**⚠️ 已发现的两个重复 ordinal（既有问题，顺手修）**

- `ControlActionRegistry.kt`：**0x0020 被用了两次** —— L102 `pauseUntilTomorrow` 与 L107 `pauseFor`。
  只影响菜单排序（categoryId 相同），不 crash。建议 `pauseFor` 改为 0x0023（见批次 5.1）。
- `EventCriterionRegistry.kt`：**0x0005 被用了两次** —— L74 `newWindow` 与 L152 `primaryClipChanged`。
  建议 primaryClipChanged 改为 0x0011。

**⚠️ UiObjectCriterionRegistry 分类结构**（`categoryNames` 只有 4 项，L338-339）

```
0x00xx = 类型 type        0x01xx = 文本 text
0x02xx = 属性 property    0x03xx = 位置 position
```

新增的层级类规则**没有可用分类**，必须给 `categoryNames` 加第 5 项（`R.string.hierarchy`），
新规则统一放 `0x04xx`。注意 L330-336 有一段**被注释掉的死代码**引用了不存在的
`@AppletCategory` / `ID_DEPTH` / `NotInvertibleAppletOption`（旧 API 残留），可直接删除。

**注意**：同一注册表内字段名必须唯一（appletId 由字段名 hash 决定）。

---

## 批次 1：新注册表骨架 + 新参数类型（基础设施，先行）

这一批只加空架子，不补规则，确保后面各批直接往里填。

### 1.1 新增 5 个注册表 ID（`BootstrapOptionRegistry.kt` L39-60 companion）

```kotlin
const val ID_HW_ACTION_REGISTRY = 0x59          // 硬件操作（音量/开关/WIFI/蓝牙/手电）
const val ID_MEDIA_ACTION_REGISTRY = 0x5A       // 媒体操作（播音乐/铃声）
const val ID_APPOPS_ACTION_REGISTRY = 0x5B      // 权限控制
const val ID_NOTIFICATION_ACTION_REGISTRY = 0x5C // 通知操作（弹窗/清通知）
const val ID_CONNECTION_CRITERION_REGISTRY = 0x19  // 连接状态条件
```

`0x14`（NotificationCriterion）已声明未实例化 —— 本批次已顺手启用，放"通知内容"条件。

### 1.2 建注册表类（`task/applet/option/registry/`）

新建 6 个文件，仿 `VibrationActionRegistry.kt` 的最简写法：

```
HwActionRegistry.kt              categoryNames = intArrayOf(R.string.hardware_operations)
MediaActionRegistry.kt           categoryNames = intArrayOf(R.string.media_operations)
AppOpsActionRegistry.kt          categoryNames = intArrayOf(R.string.app_ops_actions)
NotificationActionRegistry.kt    categoryNames = intArrayOf(R.string.notification_actions)
ConnectionCriterionRegistry.kt   categoryNames = intArrayOf(R.string.connection_criteria)
NotificationCriterionRegistry.kt categoryNames = intArrayOf(R.string.notification_criteria)
```

### 1.3 注册到工厂（`AppletOptionFactory.kt`）

- L95-119 `allRegistries` 数组追加：`hwActionRegistry, mediaActionRegistry, appOpsActionRegistry, notificationActionRegistry, connectionRegistry, notificationCriterionRegistry`
- 追加对应 `private val` 实例化

### 1.4 Bootstrap 暴露入口（`BootstrapOptionRegistry.kt` L200-268 区块）

仿 L268 `vibrationActions` 写法（`flowOptionWithId<PhantomFlow>(ID_XXX, R.string.xxx)`），追加：

```kotlin
@AppletOrdinal(0x0018) val connectionCriteria = ...
@AppletOrdinal(0x0019) val notificationCriteria = ...
@AppletOrdinal(0x0043) val hwActions = ...
@AppletOrdinal(0x0044) val mediaActions = ...
@AppletOrdinal(0x0045) val appOpsActions = ...
@AppletOrdinal(0x0046) val notificationActions = ...
```

> ✅ 已实施（2024-11-10）：实际采用 0x0018/0x0019（条件类，紧随 0x0010-0x0017）与
> 0x0043-0x0046（动作类，紧随 0x0040-0x0042），避免与既有 0x0026-0x0028 段产生歧义。

### 1.5 新 VariantArgType（`task/applet/value/VariantArgType.kt` L17-73）

> ⚠️ **编号必须按 raw type 区分**：`getRawType` 只取低 16 位，`when (variantValueType)` 按**完整值**分发。
> INT 系列已用 1-12、TEXT 系列已用 1-8，新增必须从 INT=13、TEXT=9 起，否则会与既有类型
> 相等、误触编辑器分支（如 N=1|INT 会等于 INT_COORDINATE 弹出坐标编辑器）。

| 常量 | 含义 |
|---|---|
| `INT_APP_OPS_MODE = 13 shl 16 or ARG_TYPE_INT` | 权限模式：允许/拒绝/忽略 |
| `INT_VOLUME_STREAM = 14 shl 16 or ARG_TYPE_INT` | 音量流类型（媒体/铃声/通知/语音通话） |
| `INT_VOLUME_PERCENT = 15 shl 16 or ARG_TYPE_INT` | 音量百分比（-100~100） |
| `INT_WIDGET_INDEXES = 16 shl 16 or ARG_TYPE_INT` | 控件索引路径（-1:2:3） |
| `INT_FILE_WRITE_MODE = 17 shl 16 or ARG_TYPE_INT` | 写入模式：覆盖/追加/清空再写 |
| `INT_LOOP_RETURN_TIMES = 18 shl 16 or ARG_TYPE_INT` | 循环返回次数 |
| `TEXT_WIDGET_RELATIVE = 9 shl 16 or ARG_TYPE_TEXT` | 控件相对位置（+1:-2） |
| `TEXT_AUDIO_FILE = 10 shl 16 or ARG_TYPE_TEXT` | 音频文件路径 |
| `TEXT_KEYWORDS = 11 shl 16 or ARG_TYPE_TEXT` | 关键词列表 |

同时**必须**在 `ui/task/selector/argument/ArgumentsEditorDialog.kt` 的 `when (arg.variantValueType)`（L164 起）加分支，否则点击参数无反应。`INT_APP_OPS_MODE`/`TEXT_AUDIO_FILE` 需要新对话框，见批次 6、10。

### 1.6 新字符串资源（`res/values/strings.xml`）

批量添加分类名与规则名，key 与新版保持一致以便对照：
`hardware_operations` `media_operations` `app_ops_actions` `notification_actions` `connection_criteria` 等。

**验证**：构建安装，任务编辑器点开各新分类，应显示空分类或分类标题。

---

## 批次 2：事件触发补齐（7 条）

### 2.1 引擎加事件号（`tasker-engine/src/main/java/top/xjunz/tasker/engine/runtime/Event.kt`）

已用 23，追加：

```kotlin
const val EVENT_ON_KEYGUARD_LOCKED = 24       // 设备锁定
const val EVENT_ON_POWER_CONNECTED = 25       // 开始充电
const val EVENT_ON_POWER_DISCONNECTED = 26    // 停止充电
const val EVENT_ON_BLUETOOTH_ANY_CONNECTED = 27 // 任意蓝牙连接
const val EVENT_ON_BLUETOOTH_ANY_DISCONNECTED = 28
```

并补 L115-130 的 name 映射。

### 2.2 派发端（`task/event/`）

| 事件 | 改哪个文件 | ✅ 实际实施 |
|---|---|---|
| `EVENT_ON_KEYGUARD_LOCKED` | `SystemEventDispatcher.kt`：**轮询路径**（看门狗模式，广播无可靠锁屏广播）。原实现只在"从锁定→解锁"时派发 DISMISSED，改为锁定/解锁**双向**派发 | ✅ 已改（`pollSystemState` 双向） |
| `EVENT_ON_POWER_CONNECTED/DISCONNECTED` | `SystemEventDispatcher.kt`：加 `ACTION_POWER_CONNECTED`/`DISCONNECTED` 广播 + filter；轮询路径加 `isCharging` 变化检测 | ✅ 已改 |
| `EVENT_ON_BLUETOOTH_ANY_*` | 特权进程 `ShizukuAutomatorService.onBluetoothDeviceConnected/Disconnected`：同一次回调**同时派发**指定事件 + ANY 事件（`dispatchEvents(event, anyEvent)`，vararg） | ✅ 已改 |

> 关键约束：蓝牙事件只能从 **Shizuku 特权进程**派发（`BluetoothLinkReceiver` 收集 → binder 转发）。
> 不新增 AIDL 方法，直接在既有回调里双发即可。

### 2.3 注册表声明（`EventCriterionRegistry.kt`）

| 规则 | ordinal | 引擎事件 | 备注 | ✅ |
|---|---|---|---|---|
| `keyguardLocked` 设备锁定 | 0x001B | 24 | 我们只有"锁定解除" | ✅ |
| `powerConnected` 开始充电 | 0x001C | 25 | | ✅ |
| `powerDisconnected` 停止充电 | 0x001E | 26 | | ✅ |
| `anyBluetoothConnected` 任意蓝牙连接 | 0x001F | 27 | 对照新版 `on_bluetooth_turned_on`；`.withResult<String>(R.string.bluetooth_device_name)` | ✅ |
| `anyBluetoothDisconnected` 任意蓝牙断开 | 0x0020 | 28 | 同上 | ✅ |
| `toSpecifiedTime` 到指定时刻 | 0x0021 | 复用 `EVENT_ON_TICK` | 新类 `ToSpecifiedTimeFilter`：按分钟匹配，同分钟只触发一次 | ✅ |
| `whenNotificationExists` 通知已存在 | 0x0022 | 无（判定类） | **推迟到批次 7**（通知条件注册表 0x14 一并做，需要通知缓存基础设施） | ⏸ |

**关于 0x0005 重复**：`primaryClipChanged` **已被注释**（L151-154），当前 0x0005 只有 `newWindow`，**不需要修**。原计划此项作废。

### 2.4 新 Criterion 实现（`task/applet/criterion/`）

- `ToSpecifiedTimeFilter.kt`：✅ 已建。入参 `INT_TIME_OF_DAY`，从 TICK 事件取时刻，HH:mm 命中且该分钟未消费过 → 成功

> ⚠️ **实现注意**：`IntValueUtil.parseTime` 返回 `Array<Int>`（不是 IntArray），且 `Applet` 无 `reset()` 可覆写——消费标记用实例成员 `consumedMinutes`，每次任务运行时 applet 实例由 `yield()` 新建，天然重置。

### 2.5 事件参数增强（现有规则，随批次 11 一起做）

新版"应用安装/卸载"带 `added_app`/`removed_package`/`package_add_type`/`newly_installed` 结果。
改 `EventCriterionRegistry.kt` L129-138 的 `packageAdded`/`packageRemoved`，`.withResult<String>(R.string.added_app)`。

**验证**：设备恢复后 → 新建任务 → 各新事件（锁屏/充电/蓝牙/TICK 到点）各跑一遍。

---

## 批次 3：控件层级条件（最大的一块，12 条）

新版有一整套「父/子/相对位置」条件，直接影响自动化健壮性，优先级最高。

### 3.1 值类型（`task/applet/value/`）

> ✅ **已实施（替代方案）**：不建 `WidgetHierarchyRef.kt` 类，直接用批次 1 的 `TEXT_WIDGET_RELATIVE`
> 字符串参数（`+1:-2` 格式）+ 新解析工具 `task/applet/util/WidgetIndexUtil.kt`。
> 该工具实现 `parsePath`（分割 `:`）、`resolveFromRoot`（逐层导航）、`resolveParent`/`resolveChild`。



新建 `WidgetHierarchyRef.kt`（或用批次 1 的 `TEXT_WIDGET_RELATIVE`）：

```kotlin
class WidgetRelativeRef {   // "+1:-2" = 上 1 层父控件，再下第 2 个子控件
    val up: Int; val down: Int
}
```

### 3.2 条件作用域扩展（`UiObjectFlowRegistry.kt`）

**设计修正（重要）**：父/子/相对位置条件是「作用域容器」——需要切换 `target.source` 后再嵌套子规则，
与 `UiObjectMatches`/`ContainsUiObject` 同类，应放 **`UiObjectFlowRegistry`**（ordinal 2-5，
`withScopeRegistryId(ID_UI_OBJECT_CRITERION_REGISTRY)`）；简单判定（深度/父序号/子数量）才是
`UiObjectCriterionRegistry` 的 Criterion。

新建 `task/applet/flow/UiObjectHierarchyFlow.kt`（基类）：

```kotlin
abstract class UiObjectHierarchyFlow : ScopeFlow<UiObjectTarget>() {
    override fun initializeTarget(runtime: TaskRuntime) = UiObjectTarget()
    // 子类实现：从 source 导航到目标节点，set source 后跑子规则
    protected abstract fun navigate(source: AccessibilityNodeInfo): AccessibilityNodeInfo?
}
```

解析工具：`task/applet/util/WidgetIndexUtil.kt`：
`parseIndexes("-1:2:3"): List<Int>`（负数=向上第 N 父，正数=向下第 N 子）、`parseRelative("+1:-2")`。

### 3.3 新条件（`UiObjectFlowRegistry.kt` 容器 + `UiObjectCriterionRegistry.kt` 判定）

**A. 作用域容器**（`UiObjectFlowRegistry.kt`，ordinal 用 2-5）：

| 规则 | ordinal | 实现 | ✅ |
|---|---|---|---|
| `uiObjectParentMatches` 父控件满足 | 2 | `candidates = source.parent`，可逆 | ✅ |
| `uiObjectChildMatches` 存在子控件满足 | 3 | 遍历直接子，任一满足即真，可逆 | ✅ |
| `uiObjectChildAtIndexMatches` 第 N 个子控件满足 | 4 | `resolveChild(source, N)`，可逆 | ✅ |
| `itsRelativeWidgetMatches` 相对位置控件满足 | 5 | `TEXT_WIDGET_RELATIVE`，如 `+1:-2`，可逆 | ✅ |

> 这 4 个容器与 `UiObjectMatches` 一样嵌套 `UiObjectCriterionRegistry` 的子条件。
> ✅ 实现差异：基类用「候选节点序列 `candidates()` + 任一命中」统一单节点/遍历语义（`UiObjectHierarchyFlow.kt`），
> 反转 = 全部候选都不满足。注意：**该基类不是 `AppletResult` 的载体**，无 `reset()` 可覆写，勿仿写。

**B. 简单判定**（`UiObjectCriterionRegistry.kt`，`categoryNames` 加第 5 项 `R.string.hierarchy`，
新段 0x0400-0x040B）：

| 规则 | ordinal | 实现 | ✅ |
|---|---|---|---|
| `isChildIndexInParent` 是父控件第几个子控件 | 0x0400 | 求 `source` 在 `parent.getChild(i)` 中下标+1 | ✅ |
| `isDepthInRoot` 根布局深度 | 0x0401 | 沿 parent 上溯计数（**复活** L330-336 死代码 `depth`） | ✅ |
| `isExactChildCount` 子控件数量精确等于 | 0x0402 | `source.childCount == v` | ✅ |
| ~~`uiObjectIndexesInRoot` 索引定位~~ | 0x0403 | **推迟**（已有 `node_index_in_tree` 思路，编辑器/UX 成本高，结合索引动作一起做） | ⏸ |

**C. 对应动作**（`UiObjectActionRegistry.kt`）：

| 规则 | ordinal | ✅ |
|---|---|---|
| `getParentUiObject` 获取父控件 | 0x0152（`.withResult<UiObjectTarget>`） | ✅ |
| `getRelativeWidget` 获取相对位置控件 | 0x0153（`createProcessor` + `WidgetIndexUtil.resolveFromRoot`） | ✅ |
| ~~`clickUiObjectWithIndexes` 点击指定索引控件~~ | 0x0154 | ⏸（ken 等索引动作与 `uiObjectIndexesInRoot` 一起做） |
| ~~`getUiObjectByIndexes` 获取指定索引控件~~ | 0x0155 | ⏸ 同上 |
| `findUiObjectInCurrentWindow` 当前窗口查找 | `UiObjectFlowRegistry` ordinal 6（新类 `FindUiObjectInCurrentWindow`，根=当前窗口） | ✅ |

### 3.4 索引定位（⬇️ 推迟到「批次 12：索引定位」单独做）

| 规则 | ordinal |
|---|---|
| `uiObjectIndexesInRoot` 索引是（查找） | 0x0403 |
| `clickUiObjectWithIndexes` 点击指定索引控件 | UiObjectAction 0x0154 |
| `getUiObjectByIndexes` 获取指定索引控件 | UiObjectAction 0x0155 |

> `WidgetIndexUtil` 已就绪（`parsePath`/`resolveFromRoot`/`resolveParent`/`resolveChild`），
> 但索引定位需要整条链路（参数编辑器 + 根节点解析 + 测试），推迟单独成批。
> 推迟后 `INT_WIDGET_INDEXES` 也暂不被任何规则引用，仅作为常量保留。

### 3.5 搜索性能开关（⬇️ 推迟）

新版有 `opt_search_performance`（允许优化查找速度）与 `include_invisible_ui_object`（允许查找不可见控件）。
改动 `ContainsUiObject.findFirst` 的可见性过滤逻辑，需回归现有查找链路，随批次 3 验收后单独做。

**验证**（设备恢复后）：写一个任务，选 A 控件 → 子控件条件 → 父控件条件 → 相对位置，逐级确认命中。

---

## 批次 4：硬件操作（音量/开关，12 条）

### 4.1 新 Bridge（`bridge/`）

| 文件 | 内容 |
|---|---|
| `AudioManagerBridge.kt` | `getStreamVolume/setStreamVolume/adjustVolume`、`STREAM_*` 常量；仿 `BatteryManagerBridge.kt` |
| `WifiManagerBridge.kt` | `setWifiEnabled`（需 Shizuku，走 `PrivilegedUiAutomatorBridge` 反射） |
| `BluetoothManagerBridge.kt` | `setBluetoothEnabled`（Android 13+ 不支持，需用 `adb` 命令，对照新版 `failure_bluetooth_above_tiramisu`） |
| `CameraManagerBridge.kt` | `setFlashlightOn`（`PowerManager.set TorchMode`） |
| `ClipboardBridge`（已有） | 补 `getText/setText` 的 `Bridge` 抽象，当前 `ClipboardManagerBridge` 未走桥 |

### 4.2 规则（`HwActionRegistry.kt`）

| 规则 | ordinal | 参数 |
|---|---|---|
| `adjustVolumeByPercent` 调节音量百分比 | 0x0000 | `INT_VOLUME_PERCENT` + `INT_VOLUME_STREAM` |
| `setVolumeTo` 调节音量到 | 0x0001 | 同上 |
| `showVolumeAdjustUi` 弹出音量调节窗口 | 0x0002 | 无 |
| `switchOnWifi` 打开/关闭 WIFI | 0x0100 | 可取反，`.shizukuOnly()` |
| `switchOnBluetooth` 打开/关闭蓝牙 | 0x0101 | 可取反，`.shizukuOnly()`，`.restrictApiLevel(33)` 提示 |
| `switchOnFlashlight` 打开/关闭手电 | 0x0102 | 可取反 |
| `getVolumePercent` 音量百分比（条件） | 放 GlobalCriterion 0x12 | 结果 Int |

### 4.3 媒体操作（`MediaActionRegistry.kt`）

| 规则 | ordinal | 实现 |
|---|---|---|
| `playSound` 播放短音频 | 0x0000 | 新建 `action/SoundPlayer.kt` 用 `SoundPool` |
| `playMusic` 播放长音频 | 0x0001 | 用 `MediaPlayer` |
| `playSystemRingtone` 播放系统铃声 | 0x0002 | 新建 `RingtoneBridge.kt`（`RingtoneManager`） |
| `stopAllAudios` 停止所有音频 | 0x0100 | 静态集合持有 player，统一释放 |
| `waitForPlayCompletion` 等待播放完成 | 0x0101 | 复用结果引用 |

音频文件选择器：新建 `ui/task/selector/argument/AudioFileEditorDialog.kt`，接 `TEXT_AUDIO_FILE`。

**验证**：音量规则在 Shizuku 与辅助功能两种模式下分别测试；Android 13+ 蓝牙规则确认降级提示。

---

## 批次 5：任务控制 / 系统条件补齐（14 条）

### 5.1 任务控制（`ControlActionRegistry.kt`）

> 现有分类：0x00xx=流程控制、0x001x=任务控制、0x002x=暂停。

| 规则 | ordinal | 实现要点 |
|---|---|---|
| `returnTimes` 返回 N 次 | 0x0007 | 结果：`INT_LOOP_RETURN_TIMES` |
| `loopInfinitely` 无限循环 | 0x0008 | `.withScopeRegistryId(ID_BOOTSTRAP_REGISTRY)` |
| `pauseUntilNextAppEnter` 在本应用只执行一次 | 0x0021 | 新建 `action/PauseUntilNextEnter.kt`，用运行时缓存的 pkg 变化 |
| `pauseUntilNextActEnter` 在本页面只执行一次 | 0x0022 | 同上，key = pkg/activity |
| `switchToPreviousApp` 返回上一个应用 | 0x0030 | `ActivityManagerBridge` 查最近任务（新分类「应用切换」） |
| `tryMoveToFront` 尝试移到前台 | 0x0031 | `.shizukuOnly()` |
| `crashService` 使服务崩溃 | 0x0040 | 调试用，`.withTitleModifier(R.string.rule_untouchable)` |
| `clearAllRules` 清空所有规则 | 0x0041 | 仅编辑器内可用 |
| `delayBeforeGestures` 手势前延迟 | 加到 GestureActionRegistry | |

**顺手修重复**：`pauseFor` 与 `pauseUntilTomorrow` 同为 0x0020，把 `pauseFor` 改为 0x0023
（categoryId 只影响菜单排序，改动无兼容风险）。最终占用：
0x0020=pauseUntilTomorrow、0x0021=pauseUntilNextAppEnter、0x0022=pauseUntilNextActEnter、
0x0023=pauseFor。

### 5.2 系统条件（`GlobalCriterionRegistry.kt`）

| 规则 | ordinal |
|---|---|
| `isScreenOn` 设备未熄屏 | 0x0012 |
| `isKeyguardLocked` 设备已锁定 | 0x0013 |
| `currentCapacity` 当前电量 | 0x0014 |
| `batteryPowerType` 充电类型 | 0x0015 |

### 5.3 应用/页面条件（`ApplicationCriterionRegistry.kt`）

> 现有：0x0000-0x0003（isCertainApp / appCollection / activityCollection / paneTitle）。

| 规则 | ordinal |
|---|---|
| `topAppMatches` 当前应用是 | 0x0004 |
| `topActMatches` 当前页面是 | 0x0005 |
| `durationInCurrentApp` 在本应用停留时长 | 0x0006 |
| `durationInCurrentAct` 在本页面停留时长 | 0x0007 |
| `isInRunningTasks` 在最近任务中 | 0x0008 |
| `isInRunningProcesses` 正在运行 | 0x0009 |
| `isWindowVisible` 存在可见窗口 | 0x000A |

### 5.4 连接条件（`ConnectionCriterionRegistry.kt`，批次 1 已建）

| 规则 | ordinal |
|---|---|
| `anyBluetoothConnected` 已连接蓝牙设备 | 0x0000 |
| `connectedBluetoothNameIs` 当前连接的蓝牙名称是 | 0x0001 |
| `wifiSsid` WIFI 名称（从 Network 迁入，保留旧的做兼容） | 0x0002 |

### 5.5 时间增强（`TimeCriterionRegistry.kt`）

| 规则 | ordinal |
|---|---|
| `randomInRange` 时间范围内随机取值 | 0x000A |
| `granularity` 触发频率（秒/分/时） | 加为现有 `timeChanged` 事件参数 |

**验证**：每条系统条件各建一个最小任务实测；`pauseUntilNextAppEnter` 重点测重复进入应用场景。

---

## 批次 6：权限控制 AppOps（整组，22 条）

### 6.1 数据层

新建 `task/applet/value/AppOpsMode.kt`：`ALLOW / DENY / IGNORE`。

新建 `bridge/AppOpsManagerBridge.kt`：`setMode(pkg, op, uid, mode)`、`checkOpNoThrow`。
Shizuku 模式下用反射调 `AppOpsManager.setMode`。

### 6.2 规则（`AppOpsRegistry.kt`）

统一用工厂方法生成，避免 22 个重复字段：

```kotlin
private fun opAction(op: Int, name: Int, @ArrayRes presets: Int): AppletOption
```

| 规则 | op 常量 |
|---|---|
| `opAlertWindow` 悬浮窗 | `OP_SYSTEM_ALERT_WINDOW` |
| `opCamera` / `opBodySensor` / `opRecordVoice` | |
| `opFineLocation` / `opCoarseLocation` | |
| `opPlayAudio` / `opReadStorage` / `opWriteStorage` | |
| `opReadContacts` / `opReadClipboard` / `opWriteClipboard` | |
| `opReadPhoneState` / `opQueryPkgs` / `opRunInBack` | |
| `opSettings` | `OP_WRITE_SETTINGS` |
| `configOpsFor` 为某应用配置权限（容器规则） | 0x0100 |
| `showPermissionBoard` 弹出权限控制面板 | 0x0101 |

分类用 `categoryNames = intArrayOf(R.string.app_ops_actions)`。

### 6.3 参数编辑器

新建 `ui/task/selector/argument/AppOpsModeEditorDialog.kt`（单选：允许/拒绝/忽略），接 `INT_APP_OPS_MODE`。

**验证**：在 Shizuku 模式下配置某应用"拒绝录音"，实际录音验证失败。

---

## 批次 7：通知操作 + 气泡交互（整组，11 条）

### 7.1 通知操作（`NotificationActionRegistry.kt`）

| 规则 | ordinal |
|---|---|
| `postNotification` 弹出状态栏通知 | 0x0000 |
| `clearAllNotifications` 移除本应用通知 | 0x0100 |
| `notificationTitle` / `notificationContent` 参数 | 作为 0x0000 的入参 |

实现需前台服务 notificationId 管理，参照现有服务通知。

### 7.2 通知条件（启用闲置的 `0x14` 注册表）

新建 `NotificationCriterionRegistry.kt`（id=`ID_NOTIFICATION_CRITERION_REGISTRY`）：
`notificationTitleIs` 0x0000、`notificationContentIs` 0x0001、`notificationOwnerAppIs` 0x0002。
数据源：现有 `EventFilter` 通知事件缓存（`NotificationReferent`）。

### 7.3 气泡交互（`ControlActionRegistry.kt` + 新 Overlay）

| 规则 | ordinal | 说明 |
|---|---|---|
| `waitForUserByBubble` 弹气泡等确认 | 0x0020 | 容器规则，内部含子规则 |
| `makePrompt` 弹出文本提示 | 0x0021 | |
| `timeoutAsSuccess` 超时视为确认 | 0x0022 | 子规则 |
| `doOnBubbleConfirmed` 确认后执行 | 0x0023 | 子规则 |
| `doOnBubbleCancelled` 取消后执行 | 0x0024 | 子规则 |

新建 `task/inspector/overlay/ConfirmBubbleOverlay.kt`，**复用现有 `ExpandedBubbleOverlay.kt` 的 WindowManager 悬浮窗基础设施**（`task/inspector/overlay/` 下已有 4 个 overlay 可参考）。

### 7.4 解锁手势（`HwActionRegistry.kt`）

| 规则 | ordinal |
|---|---|
| `performUnlockGestures` 使用手势解锁 | 0x0103 | 复用 `FloatingInspectorDialog(GESTURE_RECORDER)` 录制 |

**验证**：气泡规则需长按悬浮助手触发测试；通知规则注意 Android 13 通知权限。

---

## 批次 8：文件与剪贴板补齐（10 条）

### 8.1 文件操作（`FileActionRegistry.kt`）

| 规则 | ordinal | 实现 |
|---|---|---|
| `writeToFile` 写入文件 | 0x0004 | 参数 `TEXT_FILE_PATH` + `INT_FILE_WRITE_MODE` |
| `clearAndWrite` 清空然后写入 | 0x0005 | |
| `appendWrite` 追加写入 | 0x0006 | |
| `readFileLines` 按行读取 | 0x0007 | 结果：`current_line` |
| `iterateDirectory` 遍历文件夹 | 0x0008 | 容器规则，结果 `current_file_path` |
| `maxIterationDepth` 最大遍历深度 | 0x0009 | 参数 |

新建 `action/FileAction.kt` 扩充（现有只有 delete/copy/move），或拆出 `action/FileWriter.kt`、`action/FileIterator.kt`。

### 8.2 剪贴板（`TextActionRegistry.kt`）

| 规则 | ordinal |
|---|---|
| `getTextFromClipboard` 获取剪贴板文本 | 0x0004 | `.withResult<String>` |
| `copyToClipboard` 复制到剪贴板 | 0x0005 | |

同时把 `ClipboardManagerBridge` 改为走 Bridge 抽象（支持 Shizuku 读剪贴板）。

### 8.3 文本条件增强（`TextCriterionRegistry.kt`）

| 规则 | ordinal |
|---|---|
| `containsMatchesRegex` 包含文本满足正则 | 0x0005 |
| `keywordRule` 关键词规则（多个关键词） | 0x0006 |

### 8.4 Shell 增强（`ShellCmdActionRegistry.kt`）

| 规则 | ordinal |
|---|---|
| `shellEnv` Shell 环境（结果：执行后输出） | 0x0003 |

**验证**：写入→读取→遍历一轮闭环；`iterateDirectory` 测深层目录与权限拒绝路径。

---

## 批次 9：规则组织能力（6 条）

| 功能 | 位置 | ordinal |
|---|---|---|
| `isRuleSet` / `rule_set` 规则组 | `UiObjectFlowRegistry.kt` 新增 `ruleSetFlow` | `4` |
| `keywordRule` 子/父/同级规则 | 同 `UiObjectFlowRegistry.kt` | `5` |
| `toggleCondition` 切换条件 | `BootstrapOptionRegistry.kt` | 0x000D |
| `currentLoop` 当前循环（结果引用） | `ControlActionRegistry.repeatFlow` 加 `.withResult` | — |
| `currentRepeatCount` 当前循环次数 | 同上 | — |
| `returnTimes` 返回次数 | 批次 5 已列 | — |

> `UiObjectFlowRegistry` 的 ordinal 是**十进制**（现有 `@AppletOrdinal(0)`、`(1)`），新增从 `2` 起。

规则组实现要点：`UiObjectFlowRegistry` 已有 `withScopeRegistryId` 机制（见 `UiObjectActionRegistry.clickIfExits` L88），照抄即可嵌套同类规则。

**验证**：规则组内嵌 If + 循环，确认作用域限制生效（组内只能选组内规则）。

---

## 批次 10：界面功能（8 项）

### 10.1 任务仓库（优先级最高）

新建 `ui/task/repo/` 包：
```
TaskRepoFragment.kt          三标签：在线任务 / 本地任务 / 待导入
TaskRepoViewModel.kt         拉取远程任务列表
PendingImportTaskAdapter.kt  待导入列表 + 批量勾选
TaskImporter.kt              导入/覆盖/作为新任务
```
入口加在 `MainActivity` 的导航菜单（对照新版 `task_repo`、`tap_to_add_tasks`）。
需后端任务列表 URL —— **此项需用户提供仓库地址，或先只做本地导入**。

### 10.2 批量操作

改 `ui/task/showcase/` 下的任务列表页（三个 Fragment 共用 `BaseTaskShowcaseFragment.kt`）：
- `BaseTaskShowcaseFragment.kt`：长按进入多选 → 顶部批量工具条
- `EnabledTaskFragment.kt` / `ResidentTaskFragment.kt` / `OneshotTaskFragment.kt`：接入批量工具条
- `activate_all_tasks` / `deactivate_all_tasks` / `delete_selected` / `collapse_this_task`
- 菜单已存在：`res/menu/applet_batch_operation.xml`

### 10.3 规则详情面板

新建 `ui/task/editor/RuleInfoSheet.kt`（底部抽屉）：
显示 `rule_name` / `rule_arguments` / `rule_results` / `rule_cpu_intensive` / `invertible` / `reference_only` / `min_api_level`。
数据全部来自现有 `AppletOption`（`arguments`、`results`、`minApiLevel`、`isInvertible`），**无需改引擎**。
入口：`AppletOperationMenuHelper.kt` 菜单加 `item_rule_info`（改 `res/menu/applet_operation.xml`）。

### 10.4 失败检测机制

这是新版一大块架构差异，需要引擎配合：
- `expect_success` / `expect_failure`：给 `Applet` 加标记，`tasker-engine/.../base/Applet.kt`
- `if_succeeded` / `if_failed`：`BootstrapOptionRegistry` 新增两个 flow（0x000D、0x000E），替代我们现有的隐式 `isAnd`/`isOr`
- `otherwise`：现有 `_else` 已覆盖
- 失败文案：`res/values/strings.xml` 加 `failure_*` 系列 20+ 条

**此块工作量最大，建议单独开一个批次做，先跑通 3 条规则再推广。**

### 10.5 复制/粘贴

> ⚠️ 用户已明确回退此功能，**本方案不包含**。若未来重做，位置：`FlowEditorViewModel` 加 `clipboard` 字段 + `AppletOperationMenuHelper` 加 4 个菜单项。

### 10.6 教程 / 更新日志 / 捐赠

纯 UI，无引擎改动：
```
ui/main/TutorialFragment.kt    新手引导，改 AboutFragment 入口
ui/main/UpdateLogFragment.kt   更新日志，资源内置 markdown
ui/main/DonateFragment.kt      捐赠 + 公众号二维码
```
入口统一加在 `ui/main/AboutFragment.kt`（现有版本信息/隐私政策入口同处）。

### 10.7 主题色 + 精简模式

> ⚠️ 本项目**没有独立的 SettingsFragment** —— 设置类开关分散在 `ui/main/MainActivity.kt`（权限/电池优化 L167-186）、`AboutFragment.kt` 和 `MainOption.kt`（设置项菜单枚举）。新增开关需先在 `MainOption.kt` 加枚举项，再接分发逻辑。

- `theme_colors`：仿 Material 主题切换（现有 `res/values/themes_custom.xml`、`ui/main/ColorScheme.kt` 已有基础）
- `streamline_mode`：`MainOption` 加开关 + `SharedPreferences`，规则列表按 `rule_cpu_intensive` 过滤隐藏

### 10.8 帮助文案体系

`res/values/strings.xml` 批量补 `help_*`（14 条）、`rationale_*`（5 条）、`tip_*`（30+ 条）。
挂载点：`AppletOption.helpText` 已有支持（`withHelperText`），补规则时顺手填。

---

## 批次 11：杂项收尾

| 功能 | 位置 |
|---|---|
| `hide_from_recents` 从最近任务隐藏 | `MainOption.kt` 加开关 + manifest meta-data |
| `test_rules` 测试规则 | `ui/task/editor/AppletOperationMenuHelper.kt` 加菜单项 + `res/menu/applet_operation.xml` |
| `task_author` 任务作者 | 任务导出/导入格式加字段，`TaskInfo` 数据类 |
| `anonymous_statistics` 开关 | 现有 AppCenter 集成处加开关判断 |
| `wait_for_completion` 等待单次任务完成 | 单次任务启动处（`ui/task/showcase/OneshotTaskFragment.kt`）加参数 |
| `try_move_to_front` 帮助文案 | `help_move_to_front` |
| `auto_dismiss_when` 事件自动关闭 | 常驻任务调度器 `task/runtime/ResidentTaskScheduler.kt` 加参数 |

---

## 建议实施顺序

```
批次 1  基础设施骨架        ← 必做，约 0.5 天
批次 3  控件层级条件        ← 价值最高，约 2-3 天
批次 4  硬件/媒体操作       ← 实现简单收益高，约 1 天
批次 2  事件触发          ← 约 1 天
批次 5  任务控制/系统条件    ← 约 1.5 天
批次 8  文件/剪贴板         ← 约 1 天
批次 7  通知+气泡          ← 约 2 天
批次 6  AppOps 权限控制    ← 约 1.5 天
批次 9  规则组织能力       ← 约 1 天
批次 10.1/10.2/10.3 界面    ← 约 2 天
批次 10.4 失败检测        ← 单独一批，约 2-3 天
批次 10.6/10.7/11 收尾    ← 约 1 天
```

**每批次完成后必须**：`assembleDebug` → 安装 → 建最小任务实测 → git 提交。

---

## 风险与注意事项

1. **appletId 冲突**：字段名 hash 冲突会直接 crash（`parseDeclaredOptions` L39 `check`）。加规则后跑一遍任务编辑器全量点开校验。
2. **`@AppletOrdinal` 是分类 id 不是规则 id**：改错会让规则进错分类或排序错乱，但不会 crash。
3. **新 VariantArgType 必须同步加编辑器分支**，否则用户点了参数无反应，且无日志。
4. **Bridge 必须在特权进程**：WIFI/蓝牙开关、AppOps 都只能 Shizuku 模式，要加 `.shizukuOnly()` + `failure_shizuku_only` 提示。
5. **Android 13+ 蓝牙开关限制**：普通应用无法开关蓝牙，需降级为 ADB 命令并给出提示文案。
6. **通知规则需通知权限**：Android 13 起运行时权限，任务运行时检查。
7. **规则详情/失败检测会触碰引擎模块**（`tasker-engine`），改动需同时验证两个模块构建。
8. **本方案不含复制粘贴**（用户已回退，不要重做）。
9. **新增 ordinal 高字节 = 新分类，必须同步扩 `categoryNames`**：`categorizedOptions` 用
   `categoryNames.getOrNull(categoryIndex)` 取名（`AppletOptionRegistry` L82），越界只会
   静默少一个分类标题、不 crash，但规则会挤在一起看不出分组。批次 3 的 0x04xx 必须配
   `R.string.hierarchy`。
10. **两个注册表用十进制 ordinal**：`UiObjectFlowRegistry`（`@AppletOrdinal(0)`/`(1)`）与
    `ControlActionRegistry` 混用 `0x00_00` 下划线写法，新增时务必沿用同文件风格。
11. **UiObjectCriterionRegistry L330-336 是死代码**：引用了不存在的 `@AppletCategory`、
    `ID_DEPTH`、`NotInvertibleAppletOption`（旧 API 残留，已注释），做批次 3 时顺手删掉。

---

## 实施记录（2024-11-10 追加）

### ✅ 已完成并安装实测

| 批次 | 内容 | 备注 |
|---|---|---|
| 1 | 骨架：6 注册表类 + 5 新 ID + 9 新 VariantArgType + Bootstrap 入口 | 已实测 |
| 2 | 事件触发 6 条：锁屏/充电/任意蓝牙/到指定时刻 | 编译+安装 |
| 3 | 层级条件：父/子/第N子/相对位置 + 深度/序号/数量 + 获取父/相对控件 + 窗口查找 | 编译+安装 |
| 4 | 硬件：音量/音量UI + WIFI/蓝牙/手电 + 音效/音乐/铃声 | 编译+安装 |
| 5 | 条件：未熄屏/已锁定/音量 + 蓝牙连接/名称 + 当前应用/页面/停留时长 | 编译+安装 |
| 6 | 权限控制：16 条 AppOps + 授权模式选择器（含 EnumSelector 单选高亮 bug 修复） | 已实测 |
| 7 | 通知：弹通知/清通知 + 通知已存在/标题/内容 | 编译+安装 |
| 功能补齐-1 | 文件写(3模式)/按行读/遍历 + 剪贴板获取 + 文本正则/关键词 + Shell 输出 | 已装 |
| 功能补齐-2 | 任务控制：返回次数/无限循环/暂停至下次进入(应用+页面)/切回/前台/时间随机 | 已装 |
| 功能补齐-3 | 控件索引定位：点击/获取指定索引控件 | 已装 |
| 功能补齐-4 | 规则组织：规则组(ContainerFlow)/切换条件(菜单项) | 已装 |
| 功能补齐-5 | 规则详情面板 RuleInfoDialog + 菜单项 | 已装 |

### ⏸ 暂停不做（用户决定，2024-11-10）

| 项 | 原计划批次 | 说明 |
|---|---|---|
| 气泡交互（等待确认/确认取消/超时/文本提示） | 批次 7.3 | 已按用户要求跳过，**代码已回退**（ConfirmBubbleBridge/BubbleActions/3 处 service 改动全部撤销，构建已验证干净） |
| 解锁手势（perform_unlock_gestures） | 批次 7.4 | 未开始 |
| 查找不可见控件 / 搜索性能开关 | 批次 3.5 | 未开始 |
| 失败检测机制（成功后/失败后条件） | 批次 10.4 | 未开始，⚠️ 架构级改 `tasker-engine` |
| 任务仓库 / 在线任务 | 批次 10.1 | 用户明确不做 |
| 复制/粘贴 | 批次 10.5 | 用户已回退，不要重做 |
| 批量操作/教程/主题色/捐赠/更新日志/帮助文案 | 批次 10/11 | 纯 UI 打磨，非功能项 |

### 🔄 恢复进度时的起点

从「解锁手势」或「查找不可见控件」继续（两者相对独立、风险低）；
「失败检测机制」需要单独开批触碰引擎模块。

### ✅ 手动触发（2024-11-10，编译通过待设备实测）

**功能**：新增「手动触发」触发事件——在指定应用内显示常驻悬浮球（样式仿悬浮助手气泡：40dp 圆形、
colorPrimary 底、可拖动），点击悬浮球派发 `EVENT_ON_MANUAL_TRIGGER` 驱动任务执行。

**实现落点**：
- 事件号 `EVENT_ON_MANUAL_TRIGGER = 29`（`tasker-engine/.../Event.kt`）
- 过滤器 `criterion/ManualTriggerFilter.kt`：匹配事件 + 指定包名
- 注册表 `EventCriterionRegistry.manualTrigger`（ordinal 0x0023，值=包名，可空=任意应用）
- 悬浮球 `task/applet/overlay/ManualTriggerBubbleOverlay.kt` + `res/layout/overlay_manual_trigger_bubble.xml`
  （窗口类型仿 `OverlayToastBridge`，app/特权进程均可显示）
- 管理器 `task/runtime/ManualTriggerManager.kt`：监听 `EVENT_ON_PACKAGE_ENTERED` 显示/隐藏悬浮球；
  点击 → `eventDispatcher.dispatchEvents(EVENT_ON_MANUAL_TRIGGER, pkg)` → ResidentTaskScheduler 唤醒任务
- 接入 `AutomatorService` 接口 + A11y/Shizuku 双进程实现

**验证方式（设备恢复后）**：新建常驻任务 → 触发条件选「手动触发」指定应用 → 进入该应用 → 应出现悬浮球
→ 点击 → 任务执行。重点测：指定应用内显示/退出隐藏、拖动、Shizuku 模式（悬浮窗权限）。
