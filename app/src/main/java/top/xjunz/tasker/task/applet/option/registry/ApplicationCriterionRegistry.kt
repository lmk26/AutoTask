/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.task.applet.option.registry

import android.content.ComponentName
import android.content.pm.ApplicationInfo
import androidx.annotation.StringRes
import top.xjunz.tasker.R
import top.xjunz.tasker.bridge.ActivityManagerBridge
import top.xjunz.tasker.bridge.PackageManagerBridge
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.AppletResult
import top.xjunz.tasker.engine.applet.criterion.collectionCriterion
import top.xjunz.tasker.engine.applet.criterion.equalCriterion
import top.xjunz.tasker.engine.applet.criterion.propertyCriterion
import top.xjunz.tasker.engine.applet.criterion.referenceValueCriterion
import top.xjunz.tasker.ktx.bold
import top.xjunz.tasker.ktx.foreColored
import top.xjunz.tasker.ktx.formatSpans
import top.xjunz.tasker.service.uiAutomatorBridge
import top.xjunz.tasker.task.applet.anno.AppletOrdinal
import top.xjunz.tasker.task.applet.criterion.DurationInCurrentCriterion
import top.xjunz.tasker.task.applet.criterion.TopActMatchesCriterion
import top.xjunz.tasker.task.applet.criterion.TopAppMatchesCriterion
import top.xjunz.tasker.task.applet.flow.ref.ComponentInfoWrapper
import top.xjunz.tasker.task.applet.option.AppletOption
import top.xjunz.tasker.task.applet.value.VariantArgType
import top.xjunz.tasker.ui.model.PackageInfoWrapper.Companion.wrapped
import top.xjunz.tasker.util.formatMinSecMills
import top.xjunz.tasker.engine.applet.criterion.booleanCriterion
import top.xjunz.tasker.service.currentService

/**
 * @author xjunz 2022/09/22
 */
class ApplicationCriterionRegistry(id: Int) : AppletOptionRegistry(id) {

    private fun invertibleApplicationOption(
        @StringRes name: Int, creator: () -> Applet
    ): AppletOption {
        return invertibleAppletOption(name, creator)
            .withRefArgument<ComponentInfoWrapper>(R.string.app, substitution = R.string.empty)
            .hasCompositeTitle()
    }

    @AppletOrdinal(0x00_00)
    val isCertainApp = invertibleApplicationOption(R.string.is_certain_app) {
        referenceValueCriterion<ComponentInfoWrapper, Any?> { target, value ->
            val pkg = when (value) {
                is String -> value
                is ComponentInfoWrapper -> value.packageName
                else -> null
            }
            AppletResult.resultOf(target.packageName) {
                it == pkg
            }
        }
    }.withBinaryArgument<ComponentInfoWrapper, String>(
        name = R.string.is_which_app,
        substitution = R.string.a_certain_app,
        VariantArgType.TEXT_PACKAGE_NAME,
    ).withSingleValueDescriber<String> {
        PackageManagerBridge.loadLabelOfPackage(it)
    }

    @AppletOrdinal(0x00_01)
    val appCollection = invertibleApplicationOption(R.string.in_app_collection) {
        collectionCriterion<ComponentInfoWrapper, String> {
            it.packageName
        }
    }.withValueArgument<String>(R.string.app_collection, VariantArgType.TEXT_PACKAGE_NAME, true)
        .withSingleValueDescriber<Collection<String>> { value ->
            if (value.size == 1) {
                PackageManagerBridge.loadLabelOfPackage(value.first())
            } else {
                R.string.format_pkg_collection_desc.formatSpans(
                    value.asSequence().filterIndexed { index, _ -> index <= 2 }.map { name ->
                        PackageManagerBridge.loadLabelOfPackage(name)
                    }.joinToString("、"), value.size.toString().bold()
                )
            }
        }

    @AppletOrdinal(0x00_02)
    val activityCollection = invertibleApplicationOption(R.string.in_activity_collection) {
        collectionCriterion<ComponentInfoWrapper, String> {
            it.getComponentName()?.flattenToShortString()
        }
    }.withValueArgument<String>(R.string.activity_collection, VariantArgType.TEXT_ACTIVITY, true)
        .withSingleValueDescriber<Collection<String>> {
            if (it.size == 1) {
                val comp = ComponentName.unflattenFromString(it.single())!!
                (PackageManagerBridge.loadPackageInfo(comp.packageName)
                    ?.wrapped()?.label?.toString()
                    ?: comp.packageName) + "/" + it.single().substringAfterLast('/')
            } else {
                R.string.format_act_collection_desc.formatSpans(it.size.toString().foreColored())
            }
        }.withTitleModifier("Activity")

    @AppletOrdinal(0x00_03)
    val paneTitle = appletOption(R.string.with_pane_title) {
        equalCriterion<ComponentInfoWrapper, String> {
            it.paneTitle
        }
    }.withRefArgument<ComponentInfoWrapper>(R.string.app, substitution = R.string.empty)
        .hasCompositeTitle()
        .withValueArgument<String>(R.string.pane_title, VariantArgType.TEXT_PANE_TITLE)

    /**
     * Whether the window currently shown to the user is a *visible*, real window — as opposed to
     * no window at all (screen off / nothing focused) or only a system overlay.
     *
     * Field name must stay `isVisible`: the applet id is `fieldName.hashCode() and 0xFFFF`, and
     * the original app's task files use id `0x10/14312` for exactly this condition. Renaming the
     * property would orphan every imported task.
     *
     * Judged through `AccessibilityWindowInfo` because that is the only source that describes
     * windows rather than a single node. `isVisible` is read via its API-24+ getter rather than
     * the Kotlin property, since this module compiles against a different SDK surface than the
     * app (the property is not resolved there).
     */
    @AppletOrdinal(0x00_08)
    val isVisible = invertibleApplicationOption(R.string.visible_window) {
        booleanCriterion {
            val windows = currentService.queryAccessibilityWindows()
            windows?.any { window ->
                window.isActive &&
                        window.type != android.view.accessibility.AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY
            } == true
        }
    }

    // Top app / activity state
    @AppletOrdinal(0x00_04)
    val topAppMatches = invertibleAppletOption(R.string.top_app_matches) {
        TopAppMatchesCriterion()
    }.withValueArgument<String>(
        R.string.specified_app, VariantArgType.TEXT_PACKAGE_NAME
    ).withSingleValueDescriber<String> {
        PackageManagerBridge.loadLabelOfPackage(it)
    }

    @AppletOrdinal(0x00_05)
    val topActMatches = invertibleAppletOption(R.string.top_act_matches) {
        TopActMatchesCriterion()
    }.withValueArgument<String>(R.string.specified_activities, VariantArgType.TEXT_ACTIVITY)
        .withSingleValueDescriber<String> {
            val comp = ComponentName.unflattenFromString(it)?.shortClassName ?: it
            (PackageManagerBridge.loadPackageInfo(
                ComponentName.unflattenFromString(it)?.packageName ?: ""
            )?.wrapped()?.label?.toString() ?: "") + "/" + comp
        }.withTitleModifier("Activity")

    @AppletOrdinal(0x00_06)
    val durationInCurrentApp = appletOption(R.string.duration_in_current_app) {
        DurationInCurrentCriterion(useActivity = false)
    }.withValueArgument<Long>(R.string.duration, VariantArgType.INT_INTERVAL)
        .withSingleValueDescriber<Long> {
            formatMinSecMills(it).foreColored()
        }

    @AppletOrdinal(0x00_07)
    val durationInCurrentAct = appletOption(R.string.duration_in_current_act) {
        DurationInCurrentCriterion(useActivity = true)
    }.withValueArgument<Long>(R.string.duration, VariantArgType.INT_INTERVAL)
        .withSingleValueDescriber<Long> {
            formatMinSecMills(it).foreColored()
        }

    @AppletOrdinal(0x01_00)
    private val isSystem = invertibleApplicationOption(R.string.is_system_app) {
        propertyCriterion<ComponentInfoWrapper> {
            (it.packageInfo.applicationInfo?.flags ?: 0) and
                    (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
        }
    }

    @AppletOrdinal(0x01_01)
    private val isLauncher = invertibleApplicationOption(R.string.is_launcher) {
        propertyCriterion<ComponentInfoWrapper> {
            it.packageName == uiAutomatorBridge.launcherPackageName
        }
    }

    @AppletOrdinal(0x01_02)
    private val isRunning = invertibleApplicationOption(R.string.is_app_running) {
        propertyCriterion<ComponentInfoWrapper> {
            ActivityManagerBridge.isPackageRunning(it.packageName)
        }
    }

    @AppletOrdinal(0x01_03)
    private val isInRecents = invertibleApplicationOption(R.string.is_app_in_recents) {
        propertyCriterion<ComponentInfoWrapper> {
            ActivityManagerBridge.isPackageInRecents(it.packageName)
        }
    }

    override val categoryNames: IntArray =
        intArrayOf(R.string.component_info, R.string.property)

}
