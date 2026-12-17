/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option

import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.factory.AppletFactory
import top.xjunz.tasker.task.applet.option.registry.AppletOptionRegistry
import top.xjunz.tasker.task.applet.option.registry.AppOpsActionRegistry
import top.xjunz.tasker.task.applet.option.registry.ApplicationActionRegistry
import top.xjunz.tasker.task.applet.option.registry.ApplicationCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.BootstrapOptionRegistry
import top.xjunz.tasker.task.applet.option.registry.ConnectionCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.ControlActionRegistry
import top.xjunz.tasker.task.applet.option.registry.EventCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.FileActionRegistry
import top.xjunz.tasker.task.applet.option.registry.GestureActionRegistry
import top.xjunz.tasker.task.applet.option.registry.GlobalActionRegistry
import top.xjunz.tasker.task.applet.option.registry.GlobalCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.HwActionRegistry
import top.xjunz.tasker.task.applet.option.registry.ImageCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.MediaActionRegistry
import top.xjunz.tasker.task.applet.option.registry.NetworkCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.NotificationActionRegistry
import top.xjunz.tasker.task.applet.option.registry.NotificationCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.ShellCmdActionRegistry
import top.xjunz.tasker.task.applet.option.registry.TextActionRegistry
import top.xjunz.tasker.task.applet.option.registry.TextCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.TimeCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.UiObjectActionRegistry
import top.xjunz.tasker.task.applet.option.registry.UiObjectCriterionRegistry
import top.xjunz.tasker.task.applet.option.registry.UiObjectFlowRegistry
import top.xjunz.tasker.task.applet.option.registry.VibrationActionRegistry


/**
 * The factory manufacturing all registered [AppletOption]s.
 *
 * @author xjunz 2022/08/09
 */
object AppletOptionFactory : AppletFactory {

    @Volatile
    private var preloaded = false

    val flowRegistry = BootstrapOptionRegistry()

    val eventRegistry = EventCriterionRegistry(BootstrapOptionRegistry.ID_EVENT_FILTER_REGISTRY)

    val applicationRegistry =
        ApplicationCriterionRegistry(BootstrapOptionRegistry.ID_APP_CRITERION_REGISTRY)

    val uiObjectRegistry =
        UiObjectCriterionRegistry(BootstrapOptionRegistry.ID_UI_OBJECT_CRITERION_REGISTRY)

    private val timeRegistry =
        TimeCriterionRegistry(BootstrapOptionRegistry.ID_TIME_CRITERION_REGISTRY)

    private val globalInfoRegistry =
        GlobalCriterionRegistry(BootstrapOptionRegistry.ID_GLOBAL_CRITERION_REGISTRY)

    private val textRegistry =
        TextCriterionRegistry(BootstrapOptionRegistry.ID_TEXT_CRITERION_REGISTRY)

    private val networkRegistry =
        NetworkCriterionRegistry(BootstrapOptionRegistry.ID_NETWORK_CRITERION_REGISTRY)

    private val imageRegistry =
        ImageCriterionRegistry(BootstrapOptionRegistry.ID_IMAGE_CRITERION_REGISTRY)

    private val connectionRegistry =
        ConnectionCriterionRegistry(BootstrapOptionRegistry.ID_CONNECTION_CRITERION_REGISTRY)

    private val notificationCriterionRegistry =
        NotificationCriterionRegistry(BootstrapOptionRegistry.ID_NOTIFICATION_CRITERION_REGISTRY)

    private val globalActionRegistry =
        GlobalActionRegistry(BootstrapOptionRegistry.ID_GLOBAL_ACTION_REGISTRY)

    val uiObjectActionRegistry =
        UiObjectActionRegistry(BootstrapOptionRegistry.ID_UI_OBJECT_ACTION_REGISTRY)

    val gestureActionRegistry =
        GestureActionRegistry(BootstrapOptionRegistry.ID_GESTURE_ACTION_REGISTRY)

    private val textActionRegistry =
        TextActionRegistry(BootstrapOptionRegistry.ID_TEXT_ACTION_REGISTRY)

    private val appActionRegistry =
        ApplicationActionRegistry(BootstrapOptionRegistry.ID_APP_ACTION_REGISTRY)

    val controlActionRegistry =
        ControlActionRegistry(BootstrapOptionRegistry.ID_CONTROL_ACTION_REGISTRY)

    private val shellCmdActionRegistry =
        ShellCmdActionRegistry(BootstrapOptionRegistry.ID_SHELL_CMD_ACTION_REGISTRY)

    private val fileActionRegistry =
        FileActionRegistry(BootstrapOptionRegistry.ID_FILE_ACTION_REGISTRY)

    private val vibrationActionRegistry =
        VibrationActionRegistry(BootstrapOptionRegistry.ID_VIBRATION_ACTION_REGISTRY)

    private val hwActionRegistry =
        HwActionRegistry(BootstrapOptionRegistry.ID_HW_ACTION_REGISTRY)

    private val mediaActionRegistry =
        MediaActionRegistry(BootstrapOptionRegistry.ID_MEDIA_ACTION_REGISTRY)

    private val appOpsActionRegistry =
        AppOpsActionRegistry(BootstrapOptionRegistry.ID_APPOPS_ACTION_REGISTRY)

    private val notificationActionRegistry =
        NotificationActionRegistry(BootstrapOptionRegistry.ID_NOTIFICATION_ACTION_REGISTRY)

    val uiObjectFlowRegistry =
        UiObjectFlowRegistry(BootstrapOptionRegistry.ID_UI_OBJECT_FLOW_REGISTRY)

    private val allRegistries = arrayOf(
        /* meta */
        flowRegistry,
        /* criterion */
        eventRegistry,
        applicationRegistry,
        uiObjectRegistry,
        timeRegistry,
        globalInfoRegistry,
        textRegistry,
        networkRegistry,
        imageRegistry,
        connectionRegistry,
        notificationCriterionRegistry,
        /* action */
        controlActionRegistry,
        globalActionRegistry,
        uiObjectActionRegistry,
        gestureActionRegistry,
        textActionRegistry,
        appActionRegistry,
        shellCmdActionRegistry,
        fileActionRegistry,
        vibrationActionRegistry,
        hwActionRegistry,
        mediaActionRegistry,
        appOpsActionRegistry,
        notificationActionRegistry,
        /* control */
        uiObjectFlowRegistry,
    )

    fun requireOption(applet: Applet): AppletOption {
        return requireNotNull(findOption(applet)) {
            "Option for applet[$applet] not found!"
        }
    }

    fun findOption(applet: Applet): AppletOption? {
        return requireRegistryById(applet.registryId).findAppletOptionById(applet.appletId)
    }

    /**
     * Look an option up by its full applet id (registry id in the high 8 bits, applet id in the
     * low 16 bits), returning `null` instead of throwing when the registry or the option is
     * missing.
     *
     * [createAppletById] throws on unknown ids (`.first { }` on an empty list), which is the right
     * behaviour for our own files but fatal when importing tasks written by a different build.
     * The importer needs to probe ids without catching exceptions.
     */
    fun findOptionSafely(id: Int): AppletOption? {
        return runCatching {
            preloadIfNeeded()
            val registryId = id ushr 16 and 0xFF
            val appletId = id and 0xFFFF
            val registry = allRegistries.firstOrNull { it.id == registryId } ?: return@runCatching null
            registry.findAppletOptionById(appletId)
        }.getOrNull()
    }

    override fun createAppletById(id: Int, compatMode: Boolean): Applet {
        val registryId = id ushr 16
        val originId = id and 0xFFFF
        var appletId = originId
        if (compatMode) appletId = AppletFactoryUpdateHelper.checkUpdate(registryId, originId)
        val ret = requireRegistryById(registryId).createAppletFromId(appletId)
        if (originId != appletId) {
            ret.obsoletedId = originId
        }
        return ret
    }

    @Synchronized
    fun preloadIfNeeded() {
        if (!preloaded) {
            allRegistries.forEach {
                it.parseDeclaredOptions()
            }
            preloaded = true
        }
    }

    fun resetAll() {
        allRegistries.forEach {
            it.reset()
        }
    }

    /**
     * Registry option is the applet option for a registry. Because a registry stores options of
     * a flow, registry option also means the option of the flow.
     *
     * @param registryId id of the registry, see [Applet.registryId].
     */
    fun requireRegistryOption(registryId: Int): AppletOption {
        return flowRegistry.findAppletOptionById(registryId)!!
    }

    fun requireRegistryById(registryId: Int): AppletOptionRegistry {
        return allRegistries.first {
            it.id == registryId
        }
    }
}

