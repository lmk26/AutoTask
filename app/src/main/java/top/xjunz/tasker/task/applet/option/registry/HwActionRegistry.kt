/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import top.xjunz.tasker.R
import top.xjunz.tasker.bridge.AudioManagerBridge
import top.xjunz.tasker.bridge.HwToggleBridge
import top.xjunz.tasker.bridge.PackageManagerBridge
import top.xjunz.tasker.ktx.array
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * Hardware operations: volume control & wifi/bluetooth/flashlight toggles.
 *
 * @author xjunz 2024/11/10
 */
class HwActionRegistry(id: Int) : AppletOptionRegistry(id) {

    override val categoryNames: IntArray
        get() = intArrayOf(R.string.quick_create, R.string.hardware_operations)

    private val volumeStreams by lazy {
        R.array.volume_streams.array
    }

    private fun volumeStreamDescriber(stream: Int): String {
        return volumeStreams.getOrElse(stream) { stream.toString() }.toString()
    }

    @AppletOrdinal(0x0000)
    val setVolumeTo = appletOption(R.string.adjust_volume) {
        top.xjunz.tasker.engine.applet.action.doubleArgsAction<Int, Int> { stream, percent, _ ->
            if (stream == null || percent == null) return@doubleArgsAction false
            AudioManagerBridge.setVolumePercent(stream, percent)
        }
    }.withValueArgument<Int>(R.string.audio_stream_type, VariantArgType.INT_VOLUME_STREAM)
        .withValueArgument<Int>(R.string.volume_percent, VariantArgType.INT_PERCENT)
        .withValuesDescriber { _, values ->
            val stream = values[0] as? Int
            val percent = values[1] as? Int ?: return@withValuesDescriber null
            if (stream == null) {
                R.string.adjust_volume.str
            } else {
                R.string.format_adjust_volume_co.format(
                    volumeStreamDescriber(stream).foreColored(), percent.toString().foreColored()
                )
            }
        }

    @AppletOrdinal(0x0001)
    val showVolumeAdjustUi = appletOption(R.string.show_volume_adjust_ui) {
        top.xjunz.tasker.engine.applet.action.emptyArgAction {
            AudioManagerBridge.showVolumeAdjust(AudioManagerBridge.STREAM_MEDIA)
            true
        }
    }

    @AppletOrdinal(0x0100)
    val switchOnWifi = invertibleAppletOption(R.string.switch_on_wifi) {
        top.xjunz.tasker.engine.applet.action.emptyArgAction { runtime ->
            HwToggleBridge.setWifiEnabled(!runtime.currentApplet.isInverted)
        }
    }.shizukuOnly()

    @AppletOrdinal(0x0101)
    val switchOnBluetooth = invertibleAppletOption(R.string.switch_on_bluetooth) {
        top.xjunz.tasker.engine.applet.action.emptyArgAction { runtime ->
            HwToggleBridge.setBluetoothEnabled(!runtime.currentApplet.isInverted)
        }
    }.shizukuOnly().restrictApiLevel(Build.VERSION_CODES.TIRAMISU)

    @AppletOrdinal(0x0102)
    val switchOnFlashLight = invertibleAppletOption(R.string.switch_on_flash_light) {
        top.xjunz.tasker.engine.applet.action.emptyArgAction { runtime ->
            setTorchMode(!runtime.currentApplet.isInverted)
        }
    }

    @AppletOrdinal(0x0103)
    val cleanBackgroud = appletOption(R.string.clean_background) {
        // A5: the second argument ("protect the app currently in use") is optional on purpose.
        // `optionalDoubleArgsAction` reads it with getOrNull, so a task saved before this
        // argument existed (values map has key 0 only) still runs instead of throwing
        // IndexOutOfBoundsException / "Argument 1 is not specified!".
        top.xjunz.tasker.engine.applet.action.optionalDoubleArgsAction<Any?, String> { arg, protectCurrent, _ ->
            // arg is the whitelist (a collection of selected apps, may be
            // null when empty). Each element is a ComponentInfoWrapper (from
            // the app picker) or a raw package-name String.
            val whitelist = when (arg) {
                null -> HashSet<String>()
                is Collection<*> -> arg.filterNotNull().mapTo(HashSet()) {
                    if (it is ComponentInfoWrapper) it.packageName else it.toString()
                }
                is ComponentInfoWrapper -> hashSetOf(arg.packageName)
                else -> hashSetOf(arg.toString())
            }
            // A5: never force-stop the app the user is looking at right now. This is read at
            // execution time (not配置时), because the foreground app when the task fires is what
            // actually matters. When the argument is absent (every task saved before A5) the
            // default is "protect": killing the app the user is in is what this fix is about,
            // and it is never what the user meant. A missing/unreadable foreground package
            // degrades to "protect nothing", i.e. exactly the pre-A5 behaviour.
            if (shouldProtectCurrentApp(protectCurrent)) {
                HwToggleBridge.currentForegroundPackage()?.let { whitelist.add(it) }
            }
            HwToggleBridge.killBackground(whitelist)
        }
    }.withBinaryArgument<ComponentInfoWrapper, String>(
        R.string.clean_background_exclude_apps,
        variantValueType = VariantArgType.TEXT_PACKAGE_NAME,
        isCollection = true
    ).withValueArgument<String>(
        // Value-only yes/no, same shape (and same editor) as 「启动应用」的「尝试移动到前台」.
        R.string.clean_background_protect_current_app,
        VariantArgType.TEXT_YES_NO
    ).withValuesDescriber { _, values ->
        val excluded = when (val v = values[0]) {
            null -> emptyList()
            is Collection<*> -> v.filterNotNull()
            else -> listOf(v)
        }.map {
            val pkg = if (it is ComponentInfoWrapper) it.packageName else it.toString()
            PackageManagerBridge.loadLabelOfPackage(pkg).toString()
        }
        val protectCurrent = shouldProtectCurrentApp(values[1] as? String)
        when {
            excluded.isEmpty() && !protectCurrent -> null
            excluded.isEmpty() -> R.string.clean_background_protect_current_app.str
            !protectCurrent -> excluded.joinToString("、")
            else -> excluded.joinToString("、") + " + " +
                    R.string.clean_background_protect_current_app.str
        }
    }.hasCompositeTitle().shizukuOnly()

    companion object {

        /**
         * 是否要保护当前前台应用。
         *
         * `null`（老任务里根本没有这个参数）按「保护」处理：会杀掉用户正在使用的应用正是本次
         * 要修的问题，而它从来不是用户的意图。只有用户显式选择「否」才关闭。
         */
        fun shouldProtectCurrentApp(value: String?): Boolean {
            return value == null || isAffirmative(value)
        }
    }

    private fun setTorchMode(enabled: Boolean): Boolean {
        return if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            false
        } else {
            runCatching {
                val cameraManager = top.xjunz.tasker.bridge.ContextBridge.getContext()
                    .getSystemService(CameraManager::class.java)
                val id = cameraManager.cameraIdList.firstOrNull { id ->
                    cameraManager.getCameraCharacteristics(id)
                        .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: return false
                cameraManager.setTorchMode(id, enabled)
                true
            }.getOrDefault(false)
        }
    }
}