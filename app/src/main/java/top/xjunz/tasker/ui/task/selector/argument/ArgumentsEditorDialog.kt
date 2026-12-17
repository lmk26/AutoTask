/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.task.selector.argument

import android.Manifest
import android.content.DialogInterface
import android.graphics.Bitmap
import android.graphics.Point
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.fragment.app.viewModels
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import top.xjunz.shared.ktx.casted
import top.xjunz.shared.trace.TraceFileLog
import top.xjunz.shared.trace.logcat
import top.xjunz.tasker.R
import top.xjunz.tasker.app
import top.xjunz.tasker.bridge.BluetoothLinkDecision
import top.xjunz.tasker.bridge.BluetoothLinkQuery
import top.xjunz.tasker.bridge.PackageManagerBridge
import top.xjunz.tasker.databinding.DialogArgumentsEditorBinding
import top.xjunz.tasker.databinding.ItemArgumentEditorBinding
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.StaticError
import top.xjunz.tasker.ktx.configInputType
import top.xjunz.tasker.ktx.doWhenCreated
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.italic
import top.xjunz.tasker.ktx.observeTransient
import top.xjunz.tasker.ktx.peekParentViewModel
import top.xjunz.tasker.ktx.setDrawableStart
import top.xjunz.tasker.ktx.setMaxLength
import top.xjunz.tasker.ktx.shake
import top.xjunz.tasker.ktx.show
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.ktx.text
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.ktx.underlined
import top.xjunz.tasker.task.applet.criterion.BoundsCriterion
import top.xjunz.tasker.task.applet.criterion.A11yAutoEnabler
import top.xjunz.tasker.task.applet.criterion.ImageCriterion
import top.xjunz.tasker.task.applet.option.AppletOption
import top.xjunz.tasker.task.applet.option.descriptor.ArgumentDescriptor
import top.xjunz.tasker.task.applet.option.descriptor.ValueDescriptor
import top.xjunz.tasker.task.applet.util.IntValueUtil
import top.xjunz.tasker.task.applet.value.LongDuration
import top.xjunz.tasker.task.applet.value.ScrollMetrics
import top.xjunz.tasker.task.applet.value.SwipeMetrics
import top.xjunz.tasker.task.applet.value.VariantArgType
import top.xjunz.tasker.task.gesture.SerializableInputEvent
import top.xjunz.tasker.task.inspector.FloatingInspector
import top.xjunz.tasker.task.inspector.InspectorMode
import top.xjunz.tasker.ui.base.BaseDialogFragment
import top.xjunz.tasker.ui.base.inlineAdapter
import top.xjunz.tasker.ui.common.TextEditorDialog
import top.xjunz.tasker.ui.main.EventCenter
import top.xjunz.tasker.ui.main.EventCenter.doOnEventReceived
import top.xjunz.tasker.ui.main.EventCenter.doOnEventRoutedWithValue
import top.xjunz.tasker.ui.task.editor.FlowEditorDialog
import top.xjunz.tasker.ui.task.editor.FlowEditorViewModel
import top.xjunz.tasker.ui.task.editor.ImageTemplateEditorDialog
import top.xjunz.tasker.ui.task.editor.VarargTextEditorDialog
import top.xjunz.tasker.ui.task.editor.VibrationPatternEditorDialog
import top.xjunz.tasker.ui.task.inspector.FloatingInspectorDialog
import top.xjunz.tasker.ui.task.showcase.TaskCreatorDialog
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener
import java.util.Collections

/**
 * @author xjunz 2022/11/22
 */
class ArgumentsEditorDialog : BaseDialogFragment<DialogArgumentsEditorBinding>() {

    companion object {

        /**
         * TEXT_YES_NO 参数的存储值，与 `R.array.yes_no_names` 一一对应。
         */
        private val YES_NO_VALUES = arrayOf("true", "false")
    }

    override val isFullScreen: Boolean = false

    private class InnerViewModel : ViewModel() {

        lateinit var option: AppletOption

        lateinit var applet: Applet

        lateinit var doOnCompletion: () -> Unit

        val onItemChanged = MutableLiveData<ValueDescriptor>()

        var updateGesture: ((List<SerializableInputEvent>) -> Unit)? = null

        fun checkForUnspecifiedArgument(): Int {
            option.arguments.forEachIndexed { which, arg ->
                // The image criterion's similarity/search scope are always
                // provided by the template editor; never flag them as
                // unspecified.
                val argName = arg.name.toString()
                if (applet is ImageCriterion &&
                    (arg.variantValueType == VariantArgType.INT_PERCENT ||
                        argName == R.string.search_area_mode.text.toString() ||
                        argName == R.string.search_area_region.text.toString() ||
                        argName == R.string.capture_delay.text.toString())
                ) {
                    return@forEachIndexed
                }
                val isValueSet = applet.values[which] != null
                if (arg.isValueOnly && !isValueSet) {
                    return which
                }
                val isReferenceSet = applet.references[which] != null
                if (arg.isReferenceOnly && !isReferenceSet) {
                    return which
                }
                if (arg.isTolerant && !isValueSet && !isReferenceSet) {
                    return which
                }
            }
            return -1
        }
    }

    private inline val option get() = vm.option

    private inline val applet get() = vm.applet

    private val vm by viewModels<InnerViewModel>()

    private lateinit var pvm: FlowEditorViewModel

    private val gvm get() = pvm.global

    /**
     * 待处理的 `BLUETOOTH_CONNECT` 申请回调（2.2.1 的按需申请）。
     *
     * 为什么需要它：权限申请是异步的，而「弹不弹已配对设备列表」那个决定要在结果回来
     * 之后才能做。`MainActivity` 那次启动期申请对本修复不够用——它把
     * `bluetoothPermissionRequested` 置 true 之后就再也不问了，用户误点一次「拒绝」
     * 就永久失去自动填充（这正是 2.2.1 的表现）。
     */
    private var bluetoothPermissionRequester: ((Boolean) -> Unit)? = null

    /**
     * 按需申请 `BLUETOOTH_CONNECT`（Android 12+）。
     *
     * 必须在 fragment 的 `onCreate` 之前注册（`registerForActivityResult` 的要求），
     * 所以用 `by lazy` 挂在字段上、由第一次调用触发注册 —— 它在本 fragment 的
     * `onCreateView` 之后才会被调用，满足时序约束。
     */
    private val bluetoothPermissionLauncher by lazy {
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            bluetoothPermissionRequester?.invoke(granted)
        }
    }

    private fun requestBluetoothConnectPermission() {
        runCatching {
            bluetoothPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
        }.onFailure {
            // 申请本身失败（极少数定制 ROM）：不能卡死，直接降级并说明原因。
            logcat("ArgumentsEditorDialog: BLUETOOTH_CONNECT request failed - ${it.message}")
            bluetoothPermissionRequester?.invoke(false)
            bluetoothPermissionRequester = null
        }
    }


    @Suppress("UNCHECKED_CAST")
    private fun showValueInputDialog(standalone: Boolean, which: Int, arg: ArgumentDescriptor) {
        TraceFileLog.log("ArgumentsEditorDialog: showValueInput arg.name=${arg.name} variantType=${arg.variantValueType} which=$which")
        val fragmentManager = if (standalone) parentFragmentManager else childFragmentManager

        fun updateValue(newValue: Any?) {
            gvm.referenceEditor.setValue(applet, which, newValue)
            if (standalone) {
                vm.doOnCompletion.invoke()
            } else {
                vm.onItemChanged.value = arg
            }
        }

        val value = applet.values[which]
        val title = option.loadUnspannedTitle(applet)

        fun showSimpleIntRangeEditor(
            limits: IntRange,
            defStart: Int? = null,
            defStop: Int? = null
        ) {
            if (arg.isCollection) {
                value as Collection<Int>?
                RangeEditorDialog().setRange(
                    value?.firstOrNull(), value?.lastOrNull(), defStart, defStop
                ).setType(Applet.ARG_TYPE_INT).setTitle(title).doOnCompletion { start, end ->
                    updateValue(listOf(start, end))
                }.setLimits(limits).show(fragmentManager)
            } else {
                value as Int?
                RangeEditorDialog().setRange(
                    value, null, defStart
                ).setType(Applet.ARG_TYPE_INT).setTitle(title).doOnCompletion { start, _ ->
                    updateValue(start)
                }.setLimits(limits).asUnary().setUnarySubtitle(arg.name)
                    .show(fragmentManager)
            }
        }

        when (arg.variantValueType) {
            VariantArgType.INT_COORDINATE -> {
                val point = value?.let {
                    IntValueUtil.parseXY(it.casted())
                }
                XYEditorDialog().init(arg.name, point) { x, y ->
                    updateValue(IntValueUtil.composeXY(x, y))
                }.show(fragmentManager)
            }

            VariantArgType.INT_INTERVAL -> {
                // Value may be a Long (e.g. DurationInCurrentCriterion) or
                // an Int, and both value and defaultValue can be null on a
                // fresh applet. Coerce safely to the Int the editor expects.
                val initial = (value ?: applet.defaultValue)?.let {
                    when (it) {
                        is Long -> it.toInt()
                        is Int -> it
                        else -> null
                    }
                } ?: 0
                TimeIntervalEditorDialog().init(arg.name, initial) {
                    updateValue(it)
                }.show(fragmentManager)
            }

            VariantArgType.INT_INTERVAL_XY -> {
                val point = value?.let {
                    IntValueUtil.parseXY(it.casted())
                }
                XYEditorDialog().init(arg.name, point ?: Point(500, 500)) { x, y ->
                    updateValue(IntValueUtil.composeXY(x, y))
                }.setVariantType(
                    VariantArgType.INT_INTERVAL_XY,
                    R.string.idle_threshold,
                    R.string.max_wait_for_idle_duration
                ).setHelp(option.helpText).show(fragmentManager)
            }

            VariantArgType.INT_ROTATION ->
                EnumSelectorDialog().setSingleSelectionMode()
                    .setSpanCount(2)
                    .setInitialSelections(value?.let { Collections.singleton(it as Int) })
                    .init(arg.name, R.array.rotations) {
                        updateValue(it.single())
                    }.show(fragmentManager)

            VariantArgType.INT_VOLUME_STREAM ->
                EnumSelectorDialog().setSingleSelectionMode()
                    .setSpanCount(2)
                    .setInitialSelections(value?.let { Collections.singleton(it as Int) })
                    .init(arg.name, R.array.volume_streams) {
                        updateValue(it.single())
                    }.show(fragmentManager)

            VariantArgType.INT_TIME_OF_DAY -> {
                if (arg.isCollection) {
                    value as Collection<Int>?
                    TimeRangeEditorDialog().setRange(
                        value?.firstOrNull(), value?.lastOrNull(),
                        0, IntValueUtil.composeTime(23, 59, 59)
                    ).setTitle(title).doOnCompletion { start, end ->
                        updateValue(listOf(start, end))
                    }.show(fragmentManager)
                } else {
                    value as Int?
                    TimeRangeEditorDialog().setRange(
                        value, null,
                        defStart = IntValueUtil.composeTime(8, 0, 0)
                    ).setTitle(title).doOnCompletion { start, _ ->
                        updateValue(start)
                    }.asUnary().setUnarySubtitle(arg.name).show(fragmentManager)
                }
            }

            VariantArgType.INT_DAY_OF_MONTH -> {
                val days = Array(31) { i ->
                    (i + 1).toString()
                }
                EnumSelectorDialog().init(title, days) {
                    updateValue(it)
                }.setSingleSelectionMode().setSpanCount(4).setInitialSelections(value?.casted()).show(fragmentManager)
            }

            VariantArgType.INT_MONTH ->
                EnumSelectorDialog().init(title, R.array.months) {
                    updateValue(it)
                }.setInitialSelections(value?.casted()).show(fragmentManager)

            VariantArgType.INT_DAY_OF_WEEK ->
                EnumSelectorDialog().init(title, R.array.days_of_week) {
                    updateValue(it)
                }.setInitialSelections(value?.casted()).show(fragmentManager)

            VariantArgType.INT_HOUR_OF_DAY -> showSimpleIntRangeEditor(0..23)

            VariantArgType.INT_MIN_OR_SEC -> showSimpleIntRangeEditor(0..59, 30, 30)

            VariantArgType.INT_PERCENT -> showSimpleIntRangeEditor(0..100)

            VariantArgType.INT_APP_OPS_MODE ->
                EnumSelectorDialog().setSingleSelectionMode()
                    .setInitialSelections(
                        value?.let { Collections.singleton(it as Int) }
                    )
                    .init(arg.name, R.array.app_ops_modes) {
                        updateValue(it.single())
                    }.show(fragmentManager)

            VariantArgType.INT_FILE_WRITE_MODE ->
                EnumSelectorDialog().setSingleSelectionMode()
                    .setInitialSelections(
                        value?.let { Collections.singleton(it as Int) }
                    )
                    .init(arg.name, R.array.file_write_modes) {
                        updateValue(it.single())
                    }.show(fragmentManager)

            VariantArgType.INT_CHARGING_TYPE ->
                EnumSelectorDialog().setSingleSelectionMode()
                    // Two columns: 「交流充电（AC）」 does not fit in a third of the width and was
                    // being clipped, the same way the battery direction labels were.
                    .setSpanCount(2)
                    .setInitialSelections(
                        value?.let { Collections.singleton(it as Int) }
                    )
                    .init(arg.name, R.array.charging_types) {
                        updateValue(it.single())
                    }.show(fragmentManager)

            VariantArgType.INT_BATTERY_CHANGE_DIRECTION ->
                EnumSelectorDialog().setSingleSelectionMode()
                    .setSpanCount(2)
                    .setInitialSelections(
                        value?.let { Collections.singleton(it as Int) }
                    )
                    .init(arg.name, R.array.battery_capacity_change_directions) {
                        updateValue(it.single())
                    }.show(fragmentManager)

            VariantArgType.INT_QUANTITY -> showSimpleIntRangeEditor(0..999)

            VariantArgType.LONG_TIME -> {
                if (arg.isCollection) {
                    value as Collection<Long>?
                    DateTimeRangeEditorDialog().setRange(
                        value?.firstOrNull(), value?.lastOrNull(),
                        System.currentTimeMillis(), System.currentTimeMillis()
                    ).setType(Applet.ARG_TYPE_LONG).setTitle(title)
                        .doOnCompletion { start, end ->
                            updateValue(listOf(start, end))
                        }.show(fragmentManager)
                } else {
                    value as Long?
                    DateTimeRangeEditorDialog().setRange(
                        value, null, defStart = System.currentTimeMillis()
                    ).setType(Applet.ARG_TYPE_LONG).setTitle(title)
                        .doOnCompletion { start, _ ->
                            updateValue(start)
                        }.asUnary().setUnarySubtitle(arg.name).show(fragmentManager)
                }
            }

            VariantArgType.BITS_SWIPE ->
                BitsValueEditorDialog().init(arg.name, value as? Long, SwipeMetrics.COMPOSER) {
                    updateValue(it)
                }.setEnums(0, R.array.swipe_directions)
                    .setHints(R.array.swipe_metrics_hints)
                    .show(fragmentManager)

            VariantArgType.BITS_SCROLL ->
                BitsValueEditorDialog().init(
                    arg.name,
                    (value as? Long) ?: ScrollMetrics.COMPOSER.compose(3, 50),
                    ScrollMetrics.COMPOSER
                ) {
                    updateValue(it)
                }.setEnums(0, R.array.swipe_directions)
                    .setHints(R.array.scroll_metrics_hints)
                    .show(fragmentManager)

            VariantArgType.BITS_LONG_DURATION ->
                BitsValueEditorDialog().init(
                    arg.name, (value as? Long) ?: LongDuration.COMPOSER.compose(1, 0, 0, 0),
                    LongDuration.COMPOSER
                ) {
                    updateValue(it)
                }.setHints(R.array.long_duration_units)
                    .show(fragmentManager)

            VariantArgType.BITS_BOUNDS ->
                DistanceEditorDialog().setArguments(title) {
                    updateValue(it)
                }.setDistance(value?.casted())
                    .setDirection((applet as BoundsCriterion<*>).direction)
                    .show(fragmentManager)


            VariantArgType.TEXT_OPTIONAL_PACKAGE -> {
                val apps = runCatching {
                    PackageManagerBridge.loadAllPackages().asSequence()
                        .filter { it.applicationInfo != null }
                        .filter { pkg ->
                            runCatching {
                                PackageManagerBridge.getLaunchIntentFor(pkg.packageName) != null
                            }.getOrDefault(false)
                        }
                        .map { pkg ->
                            val label = pkg.applicationInfo?.loadLabel(
                                top.xjunz.tasker.app.packageManager
                            ).toString()
                            label to pkg.packageName
                        }
                        .sortedBy { it.first }
                        .toList()
                }.getOrDefault(emptyList())
                TextEditorDialog().configEditText { et ->
                    et.configInputType(String::class.java, true)
                    et.setSingleLine(true)
                }.setDropDownData(
                    apps.map { it.first }.toTypedArray(),
                    apps.map { it.second }.toTypedArray()
                ).setAllowEmptyInput()
                    .setHint(R.string.tip_optional.str)
                    .init(title, value?.toString()) init@{
                        val text = it.trim()
                        if (text.isNullOrEmpty()) {
                            updateValue(null)
                        } else {
                            updateValue(text)
                        }
                        return@init null
                    }.show(fragmentManager)
            }

            VariantArgType.TEXT_PACKAGE_NAME -> {
                val singleSelection = !arg.isCollection
                val pkgs: Collection<String>? = if (singleSelection) value?.let {
                    Collections.singleton(it as String)
                } else value?.casted()
                ComponentSelectorDialog().setSelectedPackages(pkgs ?: emptyList())
                    .doOnCompleted {
                        updateValue(if (singleSelection) it.single() else it)
                    }
                    .setSingleSelection(singleSelection)
                    .setTitle(title)
                    .show(fragmentManager)
            }

            VariantArgType.TEXT_ACTIVITY -> {
                val singleSelection = !arg.isCollection
                val comps: Collection<String>? = if (singleSelection) value?.let {
                    Collections.singleton(it as String)
                } else value?.casted()
                ComponentSelectorDialog().setTitle(title)
                    .setSelectedActivities(comps ?: emptyList())
                    .doOnCompleted {
                        updateValue(if (singleSelection) it.single() else it)
                    }
                    .setSingleSelection(singleSelection)
                    .setMode(ComponentSelectorDialog.MODE_ACTIVITY)
                    .show(fragmentManager)
            }

            VariantArgType.TEXT_GESTURES -> {
                val events: List<SerializableInputEvent> = value?.casted() ?: emptyList()
                toast(R.string.tip_turn_on_gesture_recorder)
                FloatingInspectorDialog().setMode(InspectorMode.GESTURE_RECORDER).doOnSucceeded {
                    if (events.isNotEmpty()) {
                        EventCenter.sendEvent(FloatingInspector.EVENT_REQUEST_EDIT_GESTURES, events)
                    }
                    vm.updateGesture = {
                        updateValue(it)
                    }
                }.show(childFragmentManager)
            }

            VariantArgType.TEXT_FORMAT ->
                VarargTextEditorDialog().init(arg.name, applet, arg) { format, referents ->
                    updateValue(format)
                    gvm.referenceEditor.setVarargReferences(applet, referents)
                }.show(fragmentManager)

            VariantArgType.TEXT_VIBRATION_PATTERN -> {
                VibrationPatternEditorDialog().init(value?.casted(), arg.name) {
                    updateValue(it)
                }.show(fragmentManager)
            }

            VariantArgType.TEXT_IMAGE -> {
                TraceFileLog.log("ArgumentsEditorDialog: TEXT_IMAGE branch, applet=${applet::class.java.simpleName}")
                val criterion = applet as? ImageCriterion
                TraceFileLog.log("ArgumentsEditorDialog: criterion cast ok=${criterion != null}")
                val current = criterion?.values?.get(0)?.toString()
                val currentSimilarity = (criterion?.values?.get(1) as? Int) ?: 70
                val currentSearchMode = (criterion?.values?.get(2) as? Int) ?: 0
                val currentSearchRegion = criterion?.values?.get(3)?.toString()
                val currentDelayMs = (criterion?.values?.get(4) as? Int) ?: 100
                val currentTimeoutMs = (criterion?.values?.get(5) as? Int) ?: 3000
                ImageTemplateEditorDialog.showEditor(
                    fragmentManager, this, current, currentSimilarity,
                    currentSearchMode, currentSearchRegion, currentDelayMs, currentTimeoutMs
                ) { templateBase64, similarity, searchMode, searchRegion, delayMs, timeoutMs ->
                    // Store template (0), similarity (1), search mode (2),
                    // search region (3), delay (4), timeout (5) as values.
                    val value = if (templateBase64.isEmpty()) null else templateBase64
                    criterion?.values = if (value == null) {
                        emptyMap()
                    } else {
                        mapOf(
                            0 to value,
                            1 to similarity,
                            2 to searchMode,
                            3 to (searchRegion ?: ""),
                            4 to delayMs,
                            5 to timeoutMs
                        )
                    }
                    updateValue(value)
                }
            }

            VariantArgType.TEXT_YES_NO -> {
                val initial = value?.toString()?.let { stored ->
                    val index = YES_NO_VALUES.indexOf(stored)
                    if (index >= 0) Collections.singleton(index) else null
                }
                EnumSelectorDialog().setSingleSelectionMode()
                    .setSpanCount(2)
                    .setInitialSelections(initial)
                    .init(arg.name, R.array.yes_no_names) { selections ->
                        updateValue(YES_NO_VALUES[selections.single()])
                    }.show(fragmentManager)
            }

            /*
             * 2.2.1：「当前连接的蓝牙设备名称是」的参数编辑器。
             *
             * 原版点「添加」会弹出已配对设备列表让用户挑，移植版直接把参数丢给了通用
             * 文本框，于是必须手输设备名。
             *
             * ## 真因（2026-12-12 核实，与「特权进程归属校验」无关）
             *
             * 这段代码跑在 **App 进程**，`BluetoothAdapter.getBondedDevices()` 在这里
             * 是完全可用的 —— 只要 App 自己被授予了运行时权限 `BLUETOOTH_CONNECT`。
             * 而 `MainActivity.ensureBluetoothPermissions()` 的实现有两个漏洞：
             *
             *  1. 它只在 `initViews()` 里问一次，并且**先**把
             *     `Preferences.bluetoothPermissionRequested = true` 再 launch，
             *     于是一次拒绝（甚至一次误点）就永久沉默，再也不会问；
             *  2. 它只问 `BLUETOOTH_CONNECT`，而本机是 Android 17 / targetSdk 36，
             *     权限组里 `BLUETOOTH_SCAN` 也可能被一并拒绝；这里只关心 CONNECT。
             *
             * 所以用户看到的就是「点添加 → 一个空文本框」。修复分两半：
             *  - **按需申请**：真正要用列表的这一刻（也就是这里）检查权限，
             *    没有就当场申请，而不是依赖启动时那一次被吞掉的询问；
             *  - **降级不许静默**：无论最后是没权限、平台拒绝，还是确实没配对过设备，
             *    都给出**具体原因**，不再让用户对着空文本框猜。
             */
            VariantArgType.TEXT_BLUETOOTH_NAME -> {
                fun showTextEditor() {
                    TextEditorDialog().configEditText { et ->
                        et.configInputType(String::class.java, false)
                        et.setSingleLine(true)
                    }.init(title, value?.toString()) init@{ input ->
                        updateValue(arg.parseValueFromInput(input) ?: return@init
                            R.string.error_mal_format.str)
                        return@init null
                    }.setHint(if (arg.isAnonymous) null else arg.name)
                        .setCaption(R.string.tip_paired_bluetooth_device.str)
                        .show(fragmentManager)
                }

                /**
                 * 拿到已配对列表就弹选择器，否则降级成文本框并**说明原因**。
                 *
                 * 之所以做成一个内部函数而不是直接内联：权限申请是异步的，
                 * 授予后要再走一遍同一条路径，不想把这段逻辑复制两份。
                 */
                fun presentPickerOrDegrade() {
                    val paired = runCatching {
                        BluetoothLinkQuery.queryBondedDeviceNames()
                    }.getOrNull()
                    if (BluetoothLinkDecision.shouldOfferPairedDevicePicker(paired)) {
                        BluetoothDeviceSelectorDialog().init(
                            title = title,
                            devices = paired!!,
                            selected = value?.toString(),
                            onDeviceSelected = { device -> updateValue(device) },
                            onManualInputRequested = { showTextEditor() }
                        ).show(fragmentManager)
                        return
                    }
                    // 降级：这是 2.2.1 的关键——必须把原因说出来。
                    val permissionGranted = BluetoothLinkQuery.hasConnectPermission()
                    when (BluetoothLinkDecision.pickerDegradeReason(paired, permissionGranted)) {
                        BluetoothLinkDecision.PickerDegradeReason.PERMISSION_MISSING ->
                            toast(R.string.bt_picker_degrade_permission)
                        BluetoothLinkDecision.PickerDegradeReason.PLATFORM_REFUSED ->
                            toast(R.string.bt_picker_degrade_platform)
                        BluetoothLinkDecision.PickerDegradeReason.NO_BONDED_DEVICE ->
                            toast(R.string.bt_picker_degrade_empty)
                        // null 表示其实有列表可弹，走不到这里。
                        null -> Unit
                    }
                    showTextEditor()
                }

                // 按需申请：真正需要列表的这一刻才检查，绕开「启动时问过一次就永久沉默」。
                val needsPermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                        !BluetoothLinkQuery.hasConnectPermission()

                if (!needsPermission) {
                    presentPickerOrDegrade()
                } else {
                    // 申请结果回调：无论授予与否都要继续，授予了就弹列表，
                    // 没授予就降级并提示原因（绝不静默）。
                    bluetoothPermissionRequester = { granted ->
                        bluetoothPermissionRequester = null
                        if (granted) {
                            presentPickerOrDegrade()
                        } else {
                            toast(R.string.bt_picker_permission_denied)
                            showTextEditor()
                        }
                    }
                    requestBluetoothConnectPermission()
                }
            }

            else ->
                TextEditorDialog().configEditText { et ->
                    et.configInputType(arg.valueType, true)
                    et.maxLines = 10
                }.setVariantType(arg.variantValueType)
                    .init(title, value?.toString()) init@{
                        updateValue(
                            arg.parseValueFromInput(it) ?: return@init R.string.error_mal_format.str
                        )
                        return@init null
                    }.setHint(if (arg.isAnonymous) null else arg.name)
                    .show(fragmentManager)
        }
    }

    private fun showReferenceSelectorDialog(
        standalone: Boolean,
        whichArg: Int,
        arg: ArgumentDescriptor,
        id: String?
    ) {
        val fragmentManager = if (standalone) {
            parentFragmentManager
        } else {
            childFragmentManager
        }
        FlowEditorDialog().init(pvm.task, gvm.root, true, gvm)
            .setArgumentToSelect(applet, arg, id)
            .doOnArgumentSelected { referent ->
                gvm.referenceEditor.setReference(applet, whichArg, referent)
                if (standalone) {
                    vm.doOnCompletion.invoke()
                } else {
                    vm.onItemChanged.value = arg
                }
            }.show(fragmentManager)
    }

    private val adapter by lazy {
        inlineAdapter(option.arguments, ItemArgumentEditorBinding::class.java, {
            binding.btnRefer.setNoDoubleClickListener {
                val pos = bindingAdapterPosition
                showReferenceSelectorDialog(
                    false,
                    pos,
                    option.arguments[pos],
                    applet.references[pos]
                )
            }
            binding.btnSpecify.setNoDoubleClickListener {
                showValueInputDialog(false, bindingAdapterPosition, option.arguments[bindingAdapterPosition])
            }
            binding.etValue.setNoDoubleClickListener {
                val position = bindingAdapterPosition
                if (applet.values.containsKey(position)) {
                    binding.btnSpecify.performClick()
                    return@setNoDoubleClickListener
                }
                val arg = option.arguments[position]
                val ref = applet.references.getValue(position)
                TextEditorDialog().setCaption(R.string.prompt_set_referent.text).configEditText {
                    it.setMaxLength(Applet.MAX_REFERENCE_ID_LENGTH)
                }.init(R.string.edit_referent_name.text, ref) {
                    if (it == ref) return@init null
                    if (!gvm.isReferentLegalForSelections(it)) {
                        return@init R.string.error_tag_exists.text
                    }
                    // This applet may not be attached to the root
                    gvm.referenceEditor.renameReference(applet, position, it)
                    gvm.renameReferentInRoot(Collections.singleton(ref), it)
                    vm.onItemChanged.value = arg
                    return@init null
                }.show(childFragmentManager)
            }
        }) { binding, pos, arg ->
            // The image criterion's similarity/search scope are configured
            // inside the template editor; their rows here are redundant and
            // clicking them would crash, so hide them entirely.
            val argName = arg.name.toString()
            val isHiddenImageArg =
                applet is ImageCriterion &&
                    (arg.variantValueType == VariantArgType.INT_PERCENT ||
                        argName == R.string.search_area_mode.text.toString() ||
                        argName == R.string.search_area_region.text.toString() ||
                        argName == R.string.capture_delay.text.toString())
            binding.root.isVisible = !isHiddenImageArg
            if (isHiddenImageArg) return@inlineAdapter
            binding.tilValue.hint = arg.name
            binding.etValue.isEnabled = true
            val value = applet.values[pos]
            if (!arg.isValueOnly && applet.references.containsKey(pos)) {
                val referent = applet.references.getValue(pos)
                // Not value only and the reference is available
                binding.etValue.setText(referent.underlined().foreColored().italic())
                binding.etValue.setDrawableStart(R.drawable.ic_baseline_link_24)
            } else if (!arg.isReferenceOnly && value != null) {
                // Not reference only and the value is available
                // TODO: More elegant way to show description of multi-arg applets
                binding.etValue.setText(
                    when {
                        applet.argumentTypes.size == 1 -> option.describe(applet)
                        arg.variantValueType == VariantArgType.TEXT_IMAGE -> describeImageValue(value)
                        else -> value.toString()
                    }
                )
                binding.etValue.setDrawableStart(R.drawable.ic_text_fields_24px)
            } else {
                binding.etValue.setText(R.string.unspecified.text.italic())
                binding.etValue.setDrawableStart(View.NO_ID)
                binding.etValue.isEnabled = false
            }
            binding.btnRefer.isVisible = !arg.isValueOnly
            binding.btnSpecify.isVisible = !arg.isReferenceOnly
        }
    }

    override fun onCancel(dialog: DialogInterface) {
        super.onCancel(dialog)
        gvm.referenceEditor.revokeAll()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        pvm = peekParentViewModel<FlowEditorDialog, FlowEditorViewModel>()
        if (vm.option.arguments.size == 1) {
            val singleArg = vm.option.arguments.single()
            if (singleArg.isReferenceOnly) {
                showReferenceSelectorDialog(true, 0, option.arguments[0], applet.references[0])
                dismiss()
                return null
            } else if (singleArg.isValueOnly) {
                showValueInputDialog(true, 0, option.arguments[0])
                dismiss()
                return null
            }
        }
        return super.onCreateView(inflater, container, savedInstanceState)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.rvArgument.adapter = adapter
        binding.tvTitle.text = option.loadUnspannedTitle(applet)
        binding.tvHelp.isVisible = option.helpText != null
        binding.tvHelp.text = option.helpText
        binding.btnCancel.setOnClickListener {
            gvm.referenceEditor.revokeAll()
            dismiss()
        }
        binding.btnComplete.setNoDoubleClickListener {
            val illegal = vm.checkForUnspecifiedArgument()
            if (illegal == -1) {
                vm.doOnCompletion()
                pvm.clearStaticErrorIfNeeded(vm.applet, StaticError.PROMPT_RESET_REFERENCE)
                gvm.referenceEditor.getReferenceChangedApplets().forEach {
                    gvm.onAppletChanged.value = it
                }
                gvm.referenceEditor.reset()
                dismiss()
            } else {
                binding.rvArgument.findViewHolderForAdapterPosition(illegal)?.itemView?.shake()
                toast(R.string.error_unspecified.format(option.arguments[illegal].name))
            }
        }
        observeTransient(vm.onItemChanged) {
            adapter.notifyItemChanged(option.arguments.indexOf(it), true)
        }
        doOnEventRoutedWithValue<List<SerializableInputEvent>>(FloatingInspector.EVENT_GESTURES_RECORDED) {
            if (vm.updateGesture == null) {
                val index = vm.option.arguments.indexOfFirst { descriptor ->
                    descriptor.variantValueType == VariantArgType.TEXT_GESTURES
                }
                if (index >= 0) {
                    gvm.referenceEditor.setValue(applet, index, it)
                    vm.onItemChanged.value = vm.option.arguments[index]
                    toast(R.string.gestures_updated)
                }
            } else {
                vm.updateGesture?.invoke(it)
                toast(R.string.gestures_updated)
            }
        }
        when (TaskCreatorDialog.REQUESTED_QUICK_TASK_CREATOR) {
            TaskCreatorDialog.QUICK_TASK_CREATOR_GESTURE_RECORDER -> {
                showValueInputDialog(false, 0, option.arguments[0])
                TaskCreatorDialog.REQUESTED_QUICK_TASK_CREATOR = -1
            }

            TaskCreatorDialog.QUICK_TASK_CREATOR_CLICK_AUTOMATION -> {
                showValueInputDialog(false, 0, option.arguments[0])
                TaskCreatorDialog.REQUESTED_QUICK_TASK_CREATOR = -1
            }
        }
    }

    fun setAppletOption(applet: Applet, option: AppletOption) = doWhenCreated {
        vm.option = option
        vm.applet = applet
    }

    /**
     * Describes a base64 template image by its decoded size instead of
     * dumping the raw data string, which is meaningless to users.
     */
    private fun describeImageValue(value: Any): CharSequence {
        val base64 = value as? String ?: return R.string.template_image.text
        return runCatching {
            val bytes = android.util.Base64.decode(base64.trim(), android.util.Base64.DEFAULT)
            val opts = android.graphics.BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }
            android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            R.string.format_template_image_summary.format(
                "${opts.outWidth}x${opts.outHeight}",
                (applet.values[1] as? Int) ?: 70
            )
        }.getOrElse {
            R.string.template_image.text
        }
    }

    fun doOnCompletion(block: () -> Unit) = doWhenCreated {
        vm.doOnCompletion = block
    }
}