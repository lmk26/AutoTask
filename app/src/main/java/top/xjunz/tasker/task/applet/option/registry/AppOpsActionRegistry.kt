/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import top.xjunz.tasker.R
import top.xjunz.tasker.bridge.AppOpsBridge
import top.xjunz.tasker.bridge.PackageManagerBridge
import top.xjunz.tasker.engine.applet.action.createAction
import top.xjunz.tasker.ktx.array
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper
import top.xjunz.tasker.task.applet.option.AppletOption
import top.xjunz.tasker.task.applet.value.VariantArgType

/**
 * AppOps permission control: granting/denying per-app permissions via the
 * `appops` shell command in the privileged process.
 *
 * Each rule takes two arguments: the target app and an authorization mode
 * selected from [R.array.app_ops_modes] (do not modify / default / allow /
 * deny / ignore / foreground only).
 *
 * @author xjunz 2024/11/10
 */
class AppOpsActionRegistry(id: Int) : AppletOptionRegistry(id) {

    override val categoryNames: IntArray
        get() = intArrayOf(R.string.app_ops_actions, R.string.quick_create)

    private val appOpsModes by lazy {
        R.array.app_ops_modes.array
    }

    private fun pkgOf(value: Any?): String? {
        return when (value) {
            is ComponentInfoWrapper -> value.packageName
            is String -> value
            else -> null
        }
    }

    private fun opAction(op: String, title: Int): AppletOption {
        return appletOption(title) {
            createAction { args, runtime ->
                val pkg = pkgOf(args[0])
                val mode = args[1] as? Int ?: AppOpsBridge.MODE_ALLOW
                if (pkg == null) {
                    false
                } else {
                    AppOpsBridge.setMode(pkg, op, mode)
                }
            }
        }.withBinaryArgument<ComponentInfoWrapper, String>(
            R.string.specified_app,
            substitution = R.string.empty,
            variantValueType = VariantArgType.TEXT_PACKAGE_NAME
        ).withValueArgument<Int>(
            R.string.appops_mode,
            VariantArgType.INT_APP_OPS_MODE
        ).withValuesDescriber { _, values ->
            val pkg = values[0] as? String
            val mode = values[1] as? Int ?: AppOpsBridge.MODE_ALLOW
            val label = appOpsModes.getOrNull(mode) ?: "?"
            if (pkg == null) {
                R.string.format_set_appops_for_app.format("", label)
            } else {
                R.string.format_set_appops_for_app.format(
                    PackageManagerBridge.loadLabelOfPackage(pkg), label.foreColored()
                )
            }
        }.shizukuOnly()
    }

    @AppletOrdinal(0x0000)
    val opAlertWindow = opAction("SYSTEM_ALERT_WINDOW", R.string.op_alert_window)

    @AppletOrdinal(0x0001)
    val opCamera = opAction("CAMERA", R.string.op_camera)

    @AppletOrdinal(0x0002)
    val opBodySensor = opAction("BODY_SENSORS", R.string.op_body_sensor)

    @AppletOrdinal(0x0003)
    val opRecordVoice = opAction("RECORD_AUDIO", R.string.op_record_voice)

    @AppletOrdinal(0x0004)
    val opFineLocation = opAction("FINE_LOCATION", R.string.op_fine_location)

    @AppletOrdinal(0x0005)
    val opCoarseLocation = opAction("COARSE_LOCATION", R.string.op_coarse_location)

    @AppletOrdinal(0x0006)
    val opPlayAudio = opAction("PLAY_AUDIO", R.string.op_play_audio)

    @AppletOrdinal(0x0007)
    val opReadContacts = opAction("READ_CONTACTS", R.string.op_read_contacts)

    @AppletOrdinal(0x0008)
    val opReadPhoneState = opAction("READ_PHONE_STATE", R.string.op_read_phone_state)

    @AppletOrdinal(0x0009)
    val opReadClipboard = opAction("READ_CLIPBOARD", R.string.op_read_clipboard)

    @AppletOrdinal(0x000A)
    val opWriteClipboard = opAction("WRITE_CLIPBOARD", R.string.op_write_clipboard)

    @AppletOrdinal(0x000B)
    val opQueryPkgs = opAction("QUERY_ALL_PACKAGES", R.string.op_query_pkgs)

    @AppletOrdinal(0x000C)
    val opRunInBack = opAction("RUN_IN_BACKGROUND", R.string.op_run_in_back)

    @AppletOrdinal(0x000D)
    val opSettings = opAction("WRITE_SETTINGS", R.string.op_settings)

    @AppletOrdinal(0x000E)
    val opReadStorage = opAction("READ_EXTERNAL_STORAGE", R.string.op_read_storage)

    @AppletOrdinal(0x000F)
    val opWriteStorage = opAction("WRITE_EXTERNAL_STORAGE", R.string.op_write_storage)
}