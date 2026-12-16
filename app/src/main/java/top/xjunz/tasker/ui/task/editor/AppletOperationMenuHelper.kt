/*
 * Copyright (c) 2022 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.task.editor

import android.view.Gravity
import android.view.View
import androidx.appcompat.widget.PopupMenu
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.engine.applet.base.Applet
import top.xjunz.tasker.engine.applet.base.ControlFlow
import top.xjunz.tasker.engine.applet.base.Flow
import top.xjunz.tasker.engine.applet.base.StaticError
import top.xjunz.tasker.engine.applet.clipboard.AppletClipboardCodec
import top.xjunz.tasker.engine.applet.clipboard.AppletClipboardPaster
import top.xjunz.tasker.engine.applet.clipboard.AppletRuleInspector
import top.xjunz.tasker.engine.applet.clipboard.AppletSelectionSupport
import top.xjunz.tasker.engine.applet.clipboard.RuleClipboard
import top.xjunz.tasker.engine.applet.clipboard.RuleClipboardMode
import top.xjunz.tasker.engine.applet.clipboard.RuleTestGate
import top.xjunz.tasker.engine.applet.clipboard.RuleTestMode
import top.xjunz.tasker.engine.applet.clipboard.RuleTestRunner
import top.xjunz.tasker.engine.applet.util.isContainer
import top.xjunz.tasker.engine.applet.util.isDescendantOf
import top.xjunz.tasker.ktx.configHeaderTitle
import top.xjunz.tasker.ktx.configInputType
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.indexOf
import top.xjunz.tasker.ktx.show
import top.xjunz.tasker.ktx.text
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.task.applet.option.AppletOptionFactory
import top.xjunz.tasker.service.serviceController
import top.xjunz.tasker.ui.common.PreferenceHelpDialog
import top.xjunz.tasker.ui.common.TextEditorDialog
import top.xjunz.tasker.ui.demo.DragToMoveDemo
import top.xjunz.tasker.ui.demo.LongClickToSelectDemo
import top.xjunz.tasker.ui.demo.SwipeToRemoveDemo
import top.xjunz.tasker.ui.task.selector.AppletOptionClickHandler
import top.xjunz.tasker.ui.task.selector.AppletSelectorDialog
import top.xjunz.tasker.ui.widget.PopupListMenu
import java.util.Collections

/**
 * @author xjunz 2022/11/08
 */
class AppletOperationMenuHelper(
    private val viewModel: FlowEditorViewModel,
    private val fm: FragmentManager,
    private val hostContext: android.content.Context,
) {

    private val factory = AppletOptionFactory

    private val optionOnClickListener by lazy {
        AppletOptionClickHandler(fm)
    }

    /**
     * The view the most recent menu was anchored to. `triggerMenuItem` is also called from
     * non-view paths (e.g. the save-time error jump) with a null anchor, so the paste panel needs a
     * remembered fallback to open against.
     */
    private var lastAnchor: View? = null

    /** The mode a copy would use right now. Read per action, so a settings change applies at once. */
    private val copyMode: RuleClipboardMode
        get() = RuleClipboardMode.fromValue(Preferences.ruleCopyMode)

    /**
     * The mode the *测试规则* action would use right now. Read per action, so a settings change
     * applies at once.
     */
    private val testMode: RuleTestMode
        get() = RuleTestMode.fromValue(Preferences.ruleTestMode)

    fun createBatchMenu(anchor: View, applets: List<Applet>): PopupMenu {
        lastAnchor = anchor
        val popup = PopupListMenu(anchor.context, anchor, Gravity.END)
        popup.inflate(R.menu.applet_batch_operation)
        val menu = popup.menu
        if (applets.size < 2) {
            menu.removeItem(R.id.item_merge)
        }
        // "全选" only makes sense while there is something left to select in the current flow.
        if (selectablePeersOf(applets).isEmpty()) {
            menu.removeItem(R.id.item_select_all)
        }
        popup.setOnMenuItemClickListener {
            return@setOnMenuItemClickListener onBatchMenuItemClick(applets, it.itemId, it.title)
        }
        return popup
    }

    fun createStandaloneMenu(anchor: View, applet: Applet): PopupMenu {
        lastAnchor = anchor
        val popup = PopupListMenu(
            anchor.context, anchor, Gravity.END, 0, R.style.FlowEditorPopupMenuStyle
        )
        val menu = popup.menu
        val parent = applet.requireParent()
        popup.inflate(R.menu.applet_operation)
        if (parent.minSize > 0) {
            if (applet.isEnabled && parent.count { it.isEnabled } <= parent.minSize + 1) {
                menu.removeItem(R.id.item_toggle_ability)
            }
        }
        // Not container
        if (!applet.isContainer) {
            menu.removeItem(R.id.item_split)
        }
        // Not invertible
        if (!applet.isInvertible) {
            menu.removeItem(R.id.item_invert)
        }
        // Toggle condition only makes sense for peer rules under a flow
        if (applet is ControlFlow || applet.index == 0 || applet.parent == null) {
            menu.removeItem(R.id.item_toggle_condition)
        }
        val option = factory.requireOption(applet)
        // Not editable
        if (option.arguments.isEmpty()) {
            menu.removeItem(R.id.item_edit)
        }
        // Not removable
        if (applet.requiredIndex != -1) {
            menu.removeItem(R.id.item_replace_with)
            menu.removeItem(R.id.item_remove)
            menu.removeItem(R.id.item_move)
            // Disabled item is regarded as removed, so remove ability toggle
            menu.removeItem(R.id.item_toggle_ability)
        }
        // Not movable
        if (applet is ControlFlow || applet.parent?.size == 1) {
            menu.removeItem(R.id.item_move)
        }
        // Not child addable
        if (applet !is Flow || applet.size == applet.maxSize) {
            menu.removeItem(R.id.item_add_inside)
        }
        if (!Preferences.showDragToMoveTip) {
            menu.removeItem(R.id.item_move)
        }
        if (!Preferences.showSwipeToRemoveTip) {
            menu.removeItem(R.id.item_remove)
        }
        if (!Preferences.showLongClickToSelectTip) {
            menu.removeItem(R.id.item_select)
        }
        if (applet !is Flow || applet.maxSize == 0) {
            menu.removeGroup(R.id.group_more)
        }
        if (applet is ControlFlow) {
            if (factory.flowRegistry.getPeerOptions(applet, true).isEmpty()) {
                menu.removeItem(R.id.item_add_before)
            }
            if (factory.flowRegistry.getPeerOptions(applet, false).isEmpty()) {
                menu.removeItem(R.id.item_add_after)
            }
        }
        if (parent.size == parent.maxSize) {
            menu.removeGroup(R.id.group_insertion)
        }
        // Copy always applies. Paste is a single entry that opens a 3-item position panel
        // (前面/后面/内部), so there is nothing to prune per position here — it is only hidden
        // when the clipboard holds nothing usable.
        if (!RuleClipboard.canPaste(copyMode)) {
            menu.removeGroup(R.id.group_paste)
        }
        if (applet.comment != null) {
            menu.findItem(R.id.item_add_comment).title = R.string.edit_comment.text
        }
        if (!applet.isEnabled) {
            menu.findItem(R.id.item_toggle_ability)?.title = R.string.enable.text
        }
        popup.setOnMenuItemClickListener {
            triggerMenuItem(anchor, applet, it.itemId, it.title)
        }
        return popup
    }

    /**
     * Peers of the current selection that are not selected yet. Multi-selection is restricted to a
     * single parent (see `FlowEditorViewModel.multiSelect`), and "全选" must respect that; the rule
     * itself lives in the engine so it is covered by the JVM suite.
     */
    private fun selectablePeersOf(applets: List<Applet>): List<Applet> =
        AppletSelectionSupport.selectablePeers(applets)

    private fun onBatchMenuItemClick(
        applets: Iterable<Applet>,
        id: Int,
        title: CharSequence?
    ): Boolean {
        when (id) {
            R.id.item_merge -> if (viewModel.selections.size < 2) {
                toast(R.string.error_merge_single_applet)
            } else {
                viewModel.showMergeConfirmation.value = true
            }

            R.id.item_enable, R.id.item_disable -> applets.forEach {
                if (it.requiredIndex != -1) return@forEach
                it.isEnabled = id == R.id.item_enable
                if (it is Flow) {
                    viewModel.notifyFlowAbilityChanged(it)
                } else {
                    viewModel.onAppletChanged.value = it
                }
            }

            R.id.item_invert -> applets.forEach {
                if (it.isInvertible) {
                    it.toggleInversion()
                    viewModel.onAppletChanged.value = it
                }
            }

            R.id.item_toggle_condition -> applets.forEach {
                if (it.index > 0) {
                    it.toggleRelation()
                    viewModel.onAppletChanged.value = it
                }
            }

            R.id.item_rule_info -> {
                val single = applets.singleOrNull()
                if (single != null) {
                    val option = factory.requireOption(single)
                    RuleInfoDialog().init(option.rawTitle ?: "", option).show(fm)
                }
            }

            R.id.item_remove ->
                PreferenceHelpDialog().init(R.string.tip, R.string.tip_swipe_to_remove) {
                    Preferences.showSwipeToRemoveTip = !it
                }.setDemonstration {
                    SwipeToRemoveDemo(it)
                }.show(fm)

            R.id.item_select_all -> selectAllPeers(applets)

            R.id.item_copy -> copySelection(applets)

            R.id.item_test -> testSelection(applets)

            R.id.item_add_comment -> {
                val defText = applets.map { it.comment }.distinct()
                TextEditorDialog().init(title, defText.singleOrNull()) { comment ->
                    applets.forEach {
                        if (comment.isEmpty()) it.comment = null else it.comment = comment
                        viewModel.onAppletChanged.value = it
                    }
                    return@init null
                }.setAllowEmptyInput().configEditText {
                    it.configInputType(String::class.java, true)
                    it.maxLines = 10
                }.show(fm)
            }

            else -> return false
        }
        return true
    }

    /**
     * Select every remaining peer of the current selection's parent.
     *
     * Deliberately expressed as "add the missing peers" rather than "select the whole flow": a
     * multi-selection may only contain one parent's children, and the editor's own
     * `multiSelect` guard would otherwise reject or corrupt the selection.
     */
    private fun selectAllPeers(applets: Iterable<Applet>) {
        val selected = applets.toList()
        if (selected.isEmpty()) return
        val peers = selectablePeersOf(selected)
        if (peers.isEmpty()) {
            toast(R.string.tip_already_all_selected)
            return
        }
        peers.forEach { viewModel.toggleMultiSelection(it) }
        viewModel.notifyFlowChanged()
    }

    private fun copySelection(applets: Iterable<Applet>) {
        val list = applets.toList()
        if (list.isEmpty()) return
        when (val outcome = RuleClipboard.copy(list, copyMode)) {
            is RuleClipboard.CopyOutcome.Success -> {
                if (outcome.mode == RuleClipboardMode.CLIPBOARD) {
                    toast(R.string.format_copied_rules_to_clipboard.format(outcome.count))
                } else {
                    toast(R.string.format_copied_rules.format(outcome.count))
                }
            }

            is RuleClipboard.CopyOutcome.ClipboardUnavailable -> {
                // Never claim the payload is shareable when it is not.
                toast(R.string.copy_rules_clipboard_unavailable)
            }
        }
    }

    /**
     * *测试规则* for the selection.
     *
     * The mode is a user setting ([Preferences.ruleTestMode]) because the closed-source original
     * really runs the selection: a "test" that only inspects structure cannot tell the user whether
     * a rule actually works against the current screen. The static check stays available as an
     * opt-in instead of being the only behaviour.
     */
    private fun testSelection(applets: Iterable<Applet>) {
        val list = applets.toList()
        if (list.isEmpty()) return
        when (testMode) {
            RuleTestMode.STATIC -> inspectSelection(list)
            RuleTestMode.EXECUTE -> confirmAndExecuteSelection(list)
        }
    }

    /**
     * Static check of the selection: never touches the screen. This is exactly the behaviour the
     * action had before real execution existed, kept for [RuleTestMode.STATIC].
     */
    private fun inspectSelection(list: List<Applet>) {
        val report = AppletRuleInspector.inspect(list, viewModel.flow)
        if (report.isHealthy) {
            toast(R.string.test_rules_healthy.format(report.checked))
            return
        }
        val text = buildString {
            report.issues.take(MAX_TEST_ISSUES).forEach { issue ->
                if (isNotEmpty()) append('\n')
                val name = factory.findOption(issue.owner)?.rawTitle?.toString() ?: ""
                append("「$name」")
                when (issue.code) {
                    AppletRuleInspector.CODE_DANGLING_REFERENCE,
                    StaticError.ERR_INVALID_REFERENCE ->
                        append(R.string.test_rules_invalid_reference.format(issue.arg ?: ""))

                    StaticError.ERR_FLOW_NO_ELEMENT ->
                        append(R.string.test_rules_empty_flow.text)

                    else -> append(R.string.test_rules_other_issue.format(issue.code))
                }
                // Reveal the offending rule so the message is actionable.
                viewModel.onAppletChanged.value = issue.owner
            }
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(hostContext)
            .setTitle(R.string.test_rules)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * Really run the selection.
     *
     * Confirmation is asked **every time** rather than once: a one-off consent cannot cover a later
     * run, because what is on screen changes between runs and some actions are irreversible. The
     * dialog also states the unsaved-edits behaviour — the run uses the live editor tree, which is
     * intentional: the user is testing what they just wrote, not what was last saved.
     */
    private fun confirmAndExecuteSelection(list: List<Applet>) {
        if (RuleTestGate.isRunning) {
            toast(R.string.test_rules_busy)
            return
        }
        if (!serviceController.isServiceRunning) {
            // Without a live automation service the actions cannot reach the device; say so
            // instead of starting a run that is bound to fail half way.
            toast(R.string.test_rules_service_missing)
            return
        }
        val plan = when (val composed = RuleTestRunner.compose(list, factory, referentPreamble())) {
            is RuleTestRunner.ComposeResult.Failure -> {
                val reason = when (composed.reason) {
                    RuleTestRunner.Reason.SELECTION_IS_ROOT -> R.string.test_rules_reason_root
                    RuleTestRunner.Reason.DETACHED -> R.string.test_rules_reason_detached
                    else -> R.string.test_rules_reason_empty
                }
                toast(R.string.test_rules_cannot_compose.format(reason.text))
                return
            }

            is RuleTestRunner.ComposeResult.Ready -> composed.plan
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(hostContext)
            .setTitle(R.string.test_rules_confirm_title.format(plan.entries.size))
            .setMessage(R.string.test_rules_confirm_message)
            .setNegativeButton(R.string.cancel) { _, _ ->
                toast(R.string.test_rules_cancelled)
            }
            .setPositiveButton(R.string.test_rules_confirm_go) { _, _ ->
                executeSelection(plan)
            }
            .show()
    }

    /**
     * The task's global referent provider — `PreloadFlow`, which is `requiredIndex == 0` and
     * `maxSize == 0`.
     *
     * It is cloned into the synthetic test flow so references like "current top app" resolve the
     * way they do in a real run. It only publishes referents; it never acts on the screen, so it
     * cannot fire an action the user did not select.
     */
    private fun referentPreamble(): List<Applet> {
        val root = runCatching { viewModel.task.requireFlow() }.getOrNull() ?: return emptyList()
        return root.filter { it.requiredIndex == 0 && it is Flow && it.maxSize == 0 }
    }

    /**
     * Hand the plan to the existing one-shot machinery on a background dispatcher, keep a visible
     * running state, and always release the single-flight gate.
     */
    private fun executeSelection(plan: RuleTestRunner.Plan) {
        toast(R.string.test_rules_running.format(plan.entries.size))
        viewModel.viewModelScope.launch {
            val outcome = try {
                // The engine call blocks until the flow finishes: never on the main thread.
                withContext(Dispatchers.Default) { RuleTestRunner.run(this, plan) }
            } catch (ce: CancellationException) {
                // The editor went away mid-run; the runtime cancels and recycles itself.
                null
            } catch (t: Throwable) {
                RuleTestRunner.Outcome(false, emptyList(), t)
            }
            if (outcome == null) {
                // Either the run was cancelled with the editor or the single-flight gate was held
                // by a concurrent run; RuleTestRunner never leaves the gate locked in that case.
                if (RuleTestGate.isRunning) toast(R.string.test_rules_busy)
            } else {
                showTestOutcome(outcome)
            }
        }
    }

    private fun showTestOutcome(outcome: RuleTestRunner.Outcome) {
        // Read once: smart casts do not cross the module boundary.
        val escaped = outcome.error
        val failures = outcome.outcomes.filter { it.status == RuleTestRunner.Status.FAILURE }
        val skipped = outcome.outcomes.count { it.status == RuleTestRunner.Status.SKIPPED }
        // Reveal the first failing rule, exactly like the static check reveals the offending one.
        failures.firstOrNull()?.let { viewModel.onAppletChanged.value = it.source }
        if (escaped == null && failures.isEmpty()) {
            val message = R.string.test_rules_success.format(outcome.outcomes.size) +
                    if (skipped > 0) "\n" + R.string.test_rules_skipped.format(skipped) else ""
            toast(message)
            return
        }
        val text = buildString {
            if (escaped != null) {
                append(
                    R.string.test_rules_error.format(
                        "${escaped?.javaClass?.simpleName}: ${escaped?.message}"
                    )
                )
            }
            if (failures.isNotEmpty()) {
                if (isNotEmpty()) append("\n\n")
                val lines = failures.take(MAX_TEST_ISSUES).joinToString("\n") { failure ->
                    val name = factory.findOption(failure.source)?.rawTitle?.toString() ?: ""
                    val detail = failure.detail?.replace('\n', ' ')?.take(MAX_TEST_DETAIL) ?: ""
                    if (detail.isEmpty()) "「$name」" else "「$name」$detail"
                }
                append(
                    R.string.test_rules_failed.format(outcome.outcomes.size, failures.size, lines)
                )
            }
            if (skipped > 0) {
                if (isNotEmpty()) append('\n')
                append(R.string.test_rules_skipped.format(skipped))
            }
        }
        com.google.android.material.dialog.MaterialAlertDialogBuilder(hostContext)
            .setTitle(R.string.test_rules)
            .setMessage(text)
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    fun triggerMenuItem(
        anchor: View?,
        applet: Applet,
        id: Int,
        title: CharSequence? = null,
    ): Boolean {
        if (id == 0) return false
        if (onBatchMenuItemClick(Collections.singleton(applet), id, title)) return true
        when (id) {
            R.id.item_open_in_new -> {
                val dialog = FlowEditorDialog().init(
                    viewModel.task,
                    applet as Flow,
                    viewModel.isReadyOnly,
                    viewModel.global
                ).doOnResult { cancelled, origin ->
                    if (applet.isEmpty() && applet.isContainer) {
                        // If all children in a container is removed, remove the container as well
                        applet.requireParent().remove(applet)
                        viewModel.updateChildrenIndexesIfNeeded(applet.requireParent())
                    } else {
                        if (cancelled) {
                            applet.clear()
                            applet.addAll(origin)
                        } else {
                            if (origin.isEmpty() && applet.isNotEmpty()) {
                                viewModel.clearStaticErrorIfNeeded(
                                    applet, StaticError.PROMPT_ADD_INSIDE
                                )
                                viewModel.onAppletChanged.value = applet
                            } else if (origin.size != applet.size) {
                                viewModel.onAppletChanged.value = applet
                            }
                        }
                    }
                    viewModel.notifyFlowChanged()
                }.doSplit {
                    viewModel.splitContainerFlow(applet)
                }
                if (viewModel.staticError?.victim?.isDescendantOf(applet) == true) {
                    dialog.setStaticError(viewModel.staticError)
                }
                if (viewModel.isSelectingReferent) {
                    dialog.doOnArgumentSelected(viewModel.doOnArgSelected)
                    dialog.setArgumentToSelect(
                        viewModel.referentAnchor, viewModel.referentDescriptor, null
                    )
                }
                if (viewModel.isInTrackMode) {
                    dialog.setTrackMode()
                }
                dialog.show(fm)
            }

            R.id.item_split -> viewModel.splitContainerFlow(applet as Flow)
            R.id.item_edit -> optionOnClickListener.onClick(applet) {
                viewModel.onAppletChanged.value = applet
            }

            R.id.item_toggle_ability -> {
                applet.toggleAbility()
                if (applet is Flow) {
                    viewModel.notifyFlowAbilityChanged(applet)
                } else {
                    viewModel.onAppletChanged.value = applet
                }
            }

            R.id.item_move -> PreferenceHelpDialog().init(R.string.tip, R.string.tip_drag_to_move) {
                Preferences.showDragToMoveTip = !it
            }.setDemonstration {
                DragToMoveDemo(it)
            }.show(fm)

            R.id.item_select -> PreferenceHelpDialog().init(
                R.string.tip, R.string.tip_long_click_to_select
            ) {
                Preferences.showLongClickToSelectTip = !it
            }.setDemonstration {
                LongClickToSelectDemo(it)
            }.show(fm)

            R.id.item_add_inside -> {
                val flow = applet as Flow
                if (flow.size == flow.maxSize) {
                    toast(R.string.format_error_reach_max_applet_size.format(flow.maxSize))
                    return true
                }
                AppletSelectorDialog().init(flow) {
                    viewModel.addInside(flow, it)
                }.show(fm)
            }

            R.id.item_replace_with ->
                AppletSelectorDialog().init(applet.requireParent(), true) {
                    check(it.size == 1)
                    viewModel.replaceWith(applet, it.single())
                }.setInitialSelectionRegistryId(applet.registryId).show(fm)

            R.id.item_add_before, R.id.item_add_after -> {
                val addBefore = id == R.id.item_add_before
                if (applet is ControlFlow) {
                    val popup = PopupMenu(
                        anchor!!.context, anchor, Gravity.END, 0, R.style.FlowEditorPopupMenuStyle
                    )
                    popup.menu.add(title)
                    val options = viewModel.factory.flowRegistry.getPeerOptions(applet, addBefore)
                    options.forEach {
                        popup.menu.add(it.rawTitle)
                    }
                    val listener = PopupMenu.OnMenuItemClickListener {
                        val index = popup.menu.indexOf(it) - 1
                        if (index >= 0) {
                            val yielded = options[index].yield()
                            if (addBefore) {
                                viewModel.addBefore(applet, Collections.singletonList(yielded))
                            } else {
                                viewModel.addAfter(applet, Collections.singletonList(yielded))
                            }
                        }
                        true
                    }
                    if (options.size == 1) {
                        listener.onMenuItemClick(popup.menu.getItem(1))
                    } else {
                        popup.setOnMenuItemClickListener(listener)
                        popup.show()
                        popup.configHeaderTitle()
                    }
                } else {
                    val flow = applet.requireParent()
                    if (flow.size == flow.maxSize) {
                        toast(R.string.format_error_reach_max_applet_size.format(flow.maxSize))
                        return true
                    }
                    AppletSelectorDialog().init(flow) { peers ->
                        if (addBefore) {
                            viewModel.addBefore(applet, peers)
                        } else {
                            viewModel.addAfter(applet, peers)
                        }
                    }.show(fm)
                }
            }

            R.id.item_paste -> showPasteMenu(anchor, applet)
        }
        return true
    }

    // ---- rule paste -------------------------------------------------------------------------

    /**
     * The three paste positions, shown in their own panel exactly like "添加规则" splits into
     * 前面/后面/内部. Illegal positions are dropped up-front so the panel never offers an action
     * that would only fail afterwards.
     */
    private fun showPasteMenu(anchor: View?, applet: Applet) {
        val parent = applet.parent
        val view = anchor ?: lastAnchor ?: return
        val popup = PopupListMenu(
            view.context, view, Gravity.END, 0, R.style.FlowEditorPopupMenuStyle
        )
        popup.inflate(R.menu.applet_paste_operation)
        val menu = popup.menu
        if (parent == null || parent.size >= parent.maxSize) {
            menu.removeItem(R.id.item_paste_before)
            menu.removeItem(R.id.item_paste_after)
        }
        if (applet !is Flow || applet.maxSize == 0 || applet.size >= applet.maxSize) {
            menu.removeItem(R.id.item_paste_inside)
        }
        if (menu.size() == 0) {
            // Every position is full: say so instead of showing an empty panel.
            toast(R.string.paste_rules_reach_max_size.format(parent?.maxSize ?: 0))
            return
        }
        popup.setOnMenuItemClickListener {
            pasteInto(applet, it.itemId)
            true
        }
        popup.show()
    }

    private fun pasteInto(target: Applet, menuId: Int) {
        val position = when (menuId) {
            R.id.item_paste_before -> AppletClipboardPaster.Position.BEFORE
            R.id.item_paste_after -> AppletClipboardPaster.Position.AFTER
            else -> AppletClipboardPaster.Position.INSIDE
        }
        when (val outcome = RuleClipboard.paste(copyMode, factory)) {
            is RuleClipboard.PasteOutcome.Success -> {
                val result = AppletClipboardPaster.paste(
                    outcome.applets, target, position, factory, viewModel.flow
                )
                when (result) {
                    is AppletClipboardPaster.Result.Success -> {
                        // Reveal and select what was pasted so the user can see where it landed.
                        viewModel.clearSelections()
                        viewModel.notifyFlowChanged()
                        result.inserted.forEach {
                            viewModel.onAppletChanged.value = it
                        }
                        toast(R.string.format_pasted_rules.format(result.inserted.size))
                        if (result.unresolvedReferences.isNotEmpty()) {
                            // Never leave a rule silently pointing at a name this task lacks.
                            toast(
                                R.string.paste_rules_unresolved_reference.format(
                                    result.unresolvedReferences.joinToString(", ")
                                )
                            )
                        }
                    }

                    is AppletClipboardPaster.Result.Failure -> showPasteFailure(result)
                }
            }

            is RuleClipboard.PasteOutcome.Failure -> showPasteFailure(outcome)
        }
    }

    private fun showPasteFailure(failure: AppletClipboardPaster.Result.Failure) {
        when (failure.reason) {
            AppletClipboardPaster.Reason.CAPACITY_EXCEEDED ->
                toast(R.string.paste_rules_reach_max_size.format(failure.limit))

            AppletClipboardPaster.Reason.TOO_DEEP -> toast(R.string.paste_rules_too_deep)
            AppletClipboardPaster.Reason.TARGET_NOT_CONTAINER ->
                toast(R.string.paste_rules_not_container)

            AppletClipboardPaster.Reason.CONTAINER_NOT_ADDABLE,
            AppletClipboardPaster.Reason.TARGET_DETACHED,
            AppletClipboardPaster.Reason.BROKEN_TREE -> toast(R.string.paste_rules_not_container)

            AppletClipboardPaster.Reason.EMPTY_PAYLOAD -> toast(R.string.paste_rules_empty)
        }
    }

    private fun showPasteFailure(failure: RuleClipboard.PasteOutcome.Failure) {
        val message = when (failure.reason) {
            AppletClipboardCodec.Reason.EMPTY -> R.string.paste_rules_empty
            AppletClipboardCodec.Reason.UNRECOGNIZED -> R.string.paste_rules_unrecognized
            AppletClipboardCodec.Reason.MALFORMED -> R.string.paste_rules_malformed
            AppletClipboardCodec.Reason.CHECKSUM_MISMATCH -> R.string.paste_rules_truncated
            AppletClipboardCodec.Reason.UNSUPPORTED_VERSION ->
                R.string.paste_rules_unsupported_version

            AppletClipboardCodec.Reason.OVERSIZED -> R.string.paste_rules_oversized
            AppletClipboardCodec.Reason.BROKEN_BODY -> R.string.paste_rules_broken
            AppletClipboardCodec.Reason.UNKNOWN_APPLET_TYPE -> R.string.paste_rules_unknown_applet
        }
        toast(message)
    }

    private companion object {
        const val MAX_TEST_ISSUES = 5

        /** How much of a failure detail is shown per rule; a stack trace is useless in a dialog. */
        const val MAX_TEST_DETAIL = 160
    }
}
