/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.ui.ai

import android.Manifest
import android.graphics.Color
import android.os.Bundle
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.StrikethroughSpan
import android.view.View
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.fragment.app.viewModels
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetDialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.api.ai.AiClient
import top.xjunz.tasker.api.ai.AiTaskContext
import top.xjunz.tasker.api.ai.AiTaskDiff
import top.xjunz.tasker.api.ai.AiTaskGenerator
import top.xjunz.tasker.api.ai.AiTaskPlan
import top.xjunz.tasker.api.ai.DiffLine
import top.xjunz.tasker.api.ai.AiConversationStore
import top.xjunz.tasker.api.ai.mcp.McpSession
import top.xjunz.tasker.databinding.SheetAiGenerateBinding
import top.xjunz.tasker.engine.task.XTask
import top.xjunz.tasker.ktx.show
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.ktx.textString
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.ktx.makeSimplePromptDialog
import top.xjunz.tasker.ui.base.BaseBottomSheetDialog
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener
import top.xjunz.tasker.util.LocalNetworkPermission

/**
 * AI 生成底部弹窗：读取当前任务规则与运行记录，向已配置的 OpenAI 兼容
 * 服务请求生成方案，展示可编辑概览，支持"不满意"反馈重新生成和"满意"应用。
 *
 * 应用时只替换任务标题与描述（可靠字段），规则以清单形式展示并写入描述，
 * 不触及运行时流程对象图，绝不破坏用户当前内容；应用后仍由用户手动保存。
 *
 * @author chenyubo10665 2026/11/01
 */
class AiGenerateSheet : BaseBottomSheetDialog<SheetAiGenerateBinding>() {

    class SheetState() {
        var lastPlan: AiTaskPlan? = null
        var history = listOf<AiClient.MessagePair>()
        var retries = 0
        var generating = false
        var originalRules: List<String> = emptyList()
        var job: Job? = null

        /** The title currently shown for [lastPlan], used as the edit baseline. */
        var planTitle: String = ""

        /** Whether the user has typed a title different from [planTitle]. */
        var planEdited: Boolean = false

        /** Tool session for this sheet; closed in onDestroyView. Null until first use. */
        var mcpSession: McpSession? = null

        /** "name → outcome" lines, kept for the optional conversation record. */
        val toolLog = mutableListOf<String>()

        /** The request text that produced [lastPlan], for the record. */
        var requestText: String = ""
    }

    /** Guards the close path so confirmation and discard never recurse. */
    private var closingOrDiscarding = false

    private val localNetworkPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                generate()
            } else {
                showError(R.string.ai_local_network_permission_denied.str)
            }
        }

    private val stateHolder by viewModels<SheetViewModel>()
    private val state: SheetState get() = stateHolder.state

    class SheetViewModel : ViewModel() {
        val state = SheetState()
    }

    lateinit var task: XTask
    var readRules: () -> String = { "" }
    var onApply: ((String, String) -> Unit)? = null

    fun init(task: XTask, readRules: () -> String = { AiTaskContext.taskRules(task.requireFlow()) }): AiGenerateSheet {
        this.task = task
        this.readRules = readRules
        return this
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.swRecords.isChecked = Preferences.aiAllowRunningRecords
        binding.swKeepRecord.isChecked = Preferences.aiKeepRecords
        binding.swKeepRecord.setOnCheckedChangeListener { _, checked ->
            Preferences.aiKeepRecords = checked
        }
        binding.swTools.isChecked = Preferences.aiAllowTools
        binding.swTools.setOnCheckedChangeListener { _, checked ->
            Preferences.aiAllowTools = checked
        }
        binding.btnGenerate.setNoDoubleClickListener { generate() }
        binding.btnCancelGenerate.setNoDoubleClickListener { cancelGenerate() }
        binding.btnNotSatisfied.setNoDoubleClickListener { toggleFeedback() }
        binding.btnRegenerate.setNoDoubleClickListener { regenerate() }
        binding.btnSatisfied.setNoDoubleClickListener { apply() }
        // Track title edits so closing the sheet can tell "nothing to discard"
        // apart from "the user typed something they would lose".
        binding.etResultTitle.doAfterTextChanged { editable ->
            val text = editable?.toString().orEmpty().trim()
            state.planEdited = state.lastPlan != null && text != state.planTitle
            updateClosePolicy()
        }
        // A generated plan is *never* applied implicitly: it reaches the editor
        // only through apply() (the "satisfied" button). Every other close path
        // merely discards what is on screen, so with no edits the sheet closes
        // silently, and with a hand-typed title the user is asked first.
        //
        // Back key: ComponentDialog routes it through an OnBackPressedDispatcher
        // whose fallback calls Dialog.onBackPressed() -> cancel(). Installing a
        // callback of our own is the supported way to intercept it.
        //
        // Drag-down and outside tap: these dismiss the sheet inside the platform
        // (BottomSheetBehavior's hidden state -> BottomSheetDialog.cancel()), too
        // late to intercept, so they are disabled structurally while edits exist
        // rather than pretending to undo something that already happened.
        val sheetDialog = dialog as BottomSheetDialog
        sheetDialog.onBackPressedDispatcher.addCallback(
            this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    // Consumed either way: ask, or close for real.
                    if (!onClosing()) dismiss()
                }
            }
        )
    }

    /**
     * While the user has typed something they would lose, make every gesture
     * that discards silently unavailable; the back key still asks, so the sheet
     * stays closable.
     */
    private fun updateClosePolicy() {
        val sheetDialog = dialog as? BottomSheetDialog ?: return
        val guarded = state.planEdited && !closingOrDiscarding
        sheetDialog.behavior.isHideable = !guarded
        sheetDialog.setCanceledOnTouchOutside(!guarded)
    }

    /**
     * Returns true when this call handled the close request itself.
     *
     * A close with nothing typed is allowed through; a close that would drop a
     * hand-typed title is turned into a confirmation instead.
     */
    private fun onClosing(): Boolean {
        if (state.planEdited && !closingOrDiscarding) {
            confirmDiscard()
            return true
        }
        closingOrDiscarding = true
        return false
    }

    /** Asks before throwing away a title the user typed by hand. */
    private fun confirmDiscard() {
        // Re-open every silent close path while the prompt is up, so the sheet
        // can actually be dismissed if the user confirms.
        closingOrDiscarding = true
        updateClosePolicy()
        requireContext().makeSimplePromptDialog(msg = R.string.ai_discard_confirm) {
            // Confirmed: the on-screen plan is dropped, nothing is applied.
            dismiss()
        }.setOnCancelListener {
            // Cancelled: the plan and the typed title survive untouched.
            closingOrDiscarding = false
            updateClosePolicy()
        }.show()
    }

    override fun onDestroyView() {
        // Closing the sheet (back key, drag down, close button) must not leave
        // a request running whose result could later overwrite the editor.
        state.job?.cancel()
        state.job = null
        // Tools follow the request lifetime: once the sheet is gone there is no
        // user to approve a call, so the session must not stay usable.
        state.mcpSession?.close()
        state.mcpSession = null
        super.onDestroyView()
    }

    private fun currentClient(): AiClient? {
        val key = Preferences.aiApiKey ?: return null
        return AiClient(Preferences.aiApiUrl ?: R.string.ai_api_url_default.str, key)
    }

    private fun showLoading(show: Boolean) {
        state.generating = show
        binding.rowProgress.isVisible = show
        binding.btnGenerate.isVisible = !show
        binding.btnNotSatisfied.isEnabled = !show
        binding.btnSatisfied.isEnabled = !show
    }

    private fun cancelGenerate() {
        state.job?.cancel()
        state.job = null
        showLoading(false)
        toast(R.string.cancelled)
    }

    /** The current task's readable rule lines, used as the diff baseline. */
    private fun captureOriginalRules(): List<String> {
        val text = try { readRules() } catch (e: Exception) {
            AiTaskContext.taskRules(task.requireFlow())
        }
        return text.lines()
            .map { it.trim() }
            .filter { it.startsWith("- ") }
            .map { it.removePrefix("- ").trim() }
            .filter { it.isNotEmpty() }
    }

    private fun generate() {
        val client = currentClient()
        if (client == null) {
            showConfigPrompt()
            return
        }
        val url = Preferences.aiApiUrl ?: R.string.ai_api_url_default.str
        if (LocalNetworkPermission.needsRequest(requireContext(), url)) {
            localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
            return
        }
        val request = binding.etRequest.textString
        state.requestText = request
        state.toolLog.clear()
        showLoading(true)
        binding.tvError.isVisible = false
        val includeRecords = binding.swRecords.isChecked && Preferences.aiAllowRunningRecords
        val records = if (includeRecords) AiTaskContext.runningRecords(task) else ""
        val rules = try { readRules() } catch (e: Exception) { AiTaskContext.taskRules(task.requireFlow()) }
        val userPrompt = AiTaskGenerator.userPrompt(task.metadata.title, rules, records, request)
        val thinking = Preferences.aiThinkingLevel
        val model = Preferences.aiModel?.takeIf { it.isNotBlank() }
            ?: R.string.ai_default_model.str
        val history = state.history
        if (state.originalRules.isEmpty()) {
            state.originalRules = captureOriginalRules()
        }
        // Tools live for the sheet's lifetime and are closed in onDestroyView,
        // so a "regenerate" round reuses the same approvals instead of asking
        // all over again.
        val wantsTools = binding.swTools.isChecked
        state.job = stateHolder.viewModelScope.launch {
            val session = if (wantsTools) mcpSession() else null
            if (wantsTools && session != null && !session.isAutomationAvailable()) {
                showError(R.string.ai_tools_service_off.str)
                showLoading(false)
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (session != null) {
                        client.chatWithTools(
                            system = AiTaskGenerator.systemPrompt(toolsEnabled = true),
                            user = userPrompt,
                            model = model,
                            thinking = thinking,
                            toolsJson = session.openAiTools(),
                            maxRounds = AiClient.MAX_TOOL_ROUNDS
                        ) { name, args ->
                            val outcome = session.callTool(name, args)
                            state.toolLog += "$name → " + outcome.lineSequence().first().take(120)
                            outcome
                        }
                    } else {
                        client.chat(AiTaskGenerator.systemPrompt(), history, userPrompt, thinking, model)
                    }
                }
            }
            // The session is owned by the sheet, not by this single request:
            // it is closed in onDestroyView. Closing it here would kill the
            // "regenerate" flow, which is still the same user and the same
            // task, and would re-prompt for permissions the user already gave.
            showLoading(false)
            result.onSuccess { raw ->
                val plan = AiTaskGenerator.parse(raw)
                if (plan == null) {
                    showError(R.string.ai_format_error.str)
                } else {
                    state.lastPlan = plan
                    showResult(plan)
                }
            }.onFailure { e ->
                if (e is CancellationException) return@onFailure
                showError(errorMessage(e))
            }
        }
    }

    /**
     * One MCP session per sheet, reused across regenerate rounds so a tool the
     * user approved once is not re-prompted for the same generation, but
     * [close]d together with the sheet.
     */
    private suspend fun mcpSession(): McpSession {
        state.mcpSession?.let { return it }
        val created = McpSession(requireActivity())
        created.initialize()
        state.mcpSession = created
        return created
    }

    private fun errorMessage(e: Throwable): String {
        if (e is AiClient.AiException) {
            return when (e.kind) {
                AiClient.Failure.AUTH -> R.string.ai_auth_error.str
                AiClient.Failure.QUOTA -> R.string.ai_quota_error.str
                AiClient.Failure.TIMEOUT, AiClient.Failure.NETWORK -> R.string.ai_network_error.str
                AiClient.Failure.FORMAT -> R.string.ai_format_error.str
                else -> R.string.ai_generate_retry.str
            }
        }
        return R.string.ai_network_error.str
    }

    private fun showError(msg: String) {
        binding.tvError.isVisible = true
        binding.tvError.text = msg
    }

    private fun regenerate() {
        val plan = state.lastPlan ?: return
        val fb = binding.etFeedback.textString.trim()
        state.history = state.history + listOf(
            AiClient.MessagePair(
                user = "用户反馈：" + (if (fb.isNotEmpty()) fb else "请重新生成更合适的方案") + "\n上一轮：" + (plan.rawText),
                assistant = plan.rawText
            )
        )
        if (fb.isEmpty() && state.retries == 0) {
            // second-guess: still regenerate
        }
        state.retries++
        binding.rowFeedback.isVisible = false
        binding.etFeedback.text?.clear()
        generate()
    }

    private fun toggleFeedback() {
        if (state.retries >= MAX_FEEDBACK_ROUNDS) {
            toast(R.string.ai_feedback_hint)
            return
        }
        binding.rowFeedback.isVisible = !binding.rowFeedback.isVisible
    }

    private fun showResult(plan: AiTaskPlan) {
        binding.cardResult.isVisible = true
        // A fresh plan resets the edit baseline: whatever was typed against the
        // previous plan must not count as an edit of this one.
        val baseline = plan.title.ifBlank { task.metadata.title }
        state.planTitle = baseline
        state.planEdited = false
        binding.etResultTitle.setText(baseline)
        if (plan.description.isNotBlank()) {
            binding.tvResultDesc.isVisible = true
            binding.tvResultDesc.text = plan.description
        } else {
            binding.tvResultDesc.isVisible = false
        }
        binding.tvResultRules.text = plan.rules.joinToString("\n") { it }

        val lines = AiTaskDiff.diff(state.originalRules, plan.rules)
        if (lines.isEmpty()) {
            binding.tvDiffHeading.isVisible = false
            binding.tvResultDiff.isVisible = false
        } else {
            binding.tvDiffHeading.isVisible = true
            binding.tvResultDiff.isVisible = true
            binding.tvResultDiff.text = buildDiffSpanned(lines)
        }

        binding.btnNotSatisfied.isVisible = true
        binding.btnSatisfied.isVisible = true
    }

    /**
     * Renders the diff with coloured accents: green for additions, red for
     * removals and the theme's secondary colour for unchanged lines.
     */
    private fun buildDiffSpanned(lines: List<DiffLine>): CharSequence {
        val sb = SpannableStringBuilder()
        lines.forEachIndexed { i, line ->
            if (i > 0) sb.append('\n')
            val prefix = AiTaskDiff.marker(line.kind)
            sb.append(prefix)
            val start = sb.length
            sb.append(line.text)
            val color = when (line.kind) {
                DiffLine.Kind.ADDED -> ADDED_COLOR
                DiffLine.Kind.REMOVED -> REMOVED_COLOR
                DiffLine.Kind.UNCHANGED -> UNCHANGED_COLOR
            }
            sb.setSpan(
                ForegroundColorSpan(color), 0, sb.length,
                Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            if (line.kind == DiffLine.Kind.REMOVED) {
                sb.setSpan(
                    StrikethroughSpan(), start, sb.length,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
        }
        return sb
    }

    private fun apply() {
        val plan = state.lastPlan ?: return
        val edited = binding.etResultTitle.textString.trim()
        val title = edited.ifBlank { plan.title.ifBlank { task.metadata.title } }
        val desc = buildString {
            if (plan.description.isNotBlank()) {
                append("# AI 方案\n")
                append(plan.description)
                append("\n\n")
            }
            if (plan.rules.isNotEmpty()) {
                append("# 规则清单\n")
                plan.rules.forEachIndexed { i, r -> append("${i + 1}. $r\n") }
            }
        }.trim()
        // Snapshot before the rewrite so a bad AI result is reversible. This
        // is the moment the user's own version is about to be replaced.
        if (Preferences.taskBackupPolicy != top.xjunz.tasker.task.storage.BackupPolicy.NEVER) {
            try {
                top.xjunz.tasker.task.storage.TaskBackupStore.backup(
                    task, top.xjunz.tasker.task.storage.BackupPolicy.label(
                        top.xjunz.tasker.task.storage.BackupPolicy.AI_ONLY
                    )
                )
            } catch (_: Throwable) {}
        }
        if (binding.swKeepRecord.isChecked) {
            try {
                AiConversationStore.add(
                    AiConversationStore.Entry(
                        id = java.util.UUID.randomUUID().toString(),
                        timestamp = System.currentTimeMillis(),
                        taskTitle = task.metadata.title,
                        userRequest = state.requestText,
                        planTitle = title,
                        summary = plan.summary.orEmpty(),
                        toolLog = state.toolLog.toList()
                    )
                )
            } catch (_: Throwable) {}
        }
        onApply?.invoke(title, desc)
        toast(R.string.ai_apply_success)
        dismiss()
    }

    private fun showConfigPrompt() {
        android.app.AlertDialog.Builder(requireContext())
            .setTitle(R.string.ai_configure_service)
            .setMessage(R.string.ai_prompt_not_configured)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.ai_go_configure) { _, _ ->
                AiConfigDialog().show(childFragmentManager)
            }
            .show()
    }

    companion object {
        private const val MAX_FEEDBACK_ROUNDS = 3

        // Diff accent colours (kept explicit so they stay readable in both
        // light and dark themes).
        private val ADDED_COLOR = Color.parseColor("#1B7F3B")
        private val REMOVED_COLOR = Color.parseColor("#B3261E")
        private val UNCHANGED_COLOR = Color.parseColor("#6F6F6F")
    }
}