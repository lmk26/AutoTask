/*
 * Copyright (c) 2026 chenyubo10665. All rights reserved.
 */

package top.xjunz.tasker.ui.ai

import android.Manifest
import android.os.Bundle
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.api.ai.AiClient
import top.xjunz.tasker.databinding.DialogAiConfigBinding
import top.xjunz.tasker.ktx.format
import top.xjunz.tasker.ktx.str
import top.xjunz.tasker.ktx.textString
import top.xjunz.tasker.ktx.toast
import top.xjunz.tasker.ui.base.BaseDialogFragment
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener
import top.xjunz.tasker.util.LocalNetworkPermission

/**
 * AI 配置页：设置 > 更多(第4页) > AI 配置。
 *
 * 模型列表与思考强度都跟着服务端走：填好接口地址与 Key 后，模型下拉栏由
 * `/models` 拉取的云端结果填充；思考强度的可选档位再由「当前选中模型」是否
 * 支持推理决定。两个控件都是下拉栏，避免让用户去猜一个不存在的模型名。
 *
 * @author chenyubo10665 2026/11/01
 */
class AiConfigDialog : BaseDialogFragment<DialogAiConfigBinding>() {

    override val isFullScreen: Boolean = false

    /** 保存成功后回调，供调用方刷新列表里的「已配置/未配置」状态。 */
    var onSaved: (() -> Unit)? = null

    /** 云端拉到的模型；空表示还没拉过或拉取失败。 */
    private var models: List<AiClient.AiModel> = emptyList()

    /** 最近一次拉取失败的原因，便于贴到测试结果那一行里说清楚。 */
    private var lastQueryError: String? = null

    private var pendingLocalNetworkAction: (() -> Unit)? = null

    private val localNetworkPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val action = pendingLocalNetworkAction
            pendingLocalNetworkAction = null
            if (granted) {
                action?.invoke()
            } else {
                showStatus(R.string.ai_local_network_permission_denied.str)
            }
        }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.tvTitle.text = R.string.ai_configure_service.str
        binding.etApiUrl.setText(Preferences.aiApiUrl ?: R.string.ai_api_url_default.str)
        binding.etApiKey.setText(Preferences.aiApiKey ?: "")
        binding.ckAllowRecords.isChecked = Preferences.aiAllowRunningRecords

        // 模型：AutoCompleteTextView + 下拉，既能选也能手打（有些代理不返回 /models）
        binding.etModel.setOnClickListener { binding.etModel.showDropDown() }
        binding.etModel.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus && models.isNotEmpty()) binding.etModel.showDropDown()
        }
        binding.etModel.setOnItemClickListener { _, _, position, _ ->
            selectModel(models.getOrNull(position)?.id.orEmpty())
        }
        binding.etModel.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) {
                refreshThinkingOptions(s?.toString().orEmpty().trim())
            }
        })

        // 思考强度：下拉栏，档位随模型能力变化
        binding.actThinking.onItemClickListener =
            AdapterView.OnItemClickListener { _, _, position, _ ->
                pendingThinking = thinkingLevels().getOrNull(position) ?: 1
            }

        binding.btnQueryModels.setNoDoubleClickListener { queryModels(auto = false) }
        binding.btnTest.setNoDoubleClickListener { testConnection() }
        binding.btnSave.setNoDoubleClickListener { saveConfig() }

        // 恢复上次选的模型名与档位，然后按当前 Key 自动拉一次
        pendingThinking = Preferences.aiThinkingLevel
        binding.etModel.setText(
            Preferences.aiModel?.takeIf { it.isNotBlank() } ?: String()
        )
        refreshThinkingOptions(binding.etModel.textString.trim())
        if (Preferences.aiApiKey?.isNotBlank() == true) {
            queryModels(auto = true)
        }
    }

    /** 用户选定的思考档位，0/1/2；保存时写回偏好。 */
    private var pendingThinking: Int = 1

    private fun currentBaseUrl(): String {
        return binding.etApiUrl.textString.ifBlank { R.string.ai_api_url_default.str }
    }

    private fun currentClient(): AiClient {
        val base = currentBaseUrl()
        val key = binding.etApiKey.textString
        return AiClient(base, key)
    }

    private fun ensureLocalNetworkPermission(url: String, auto: Boolean, action: () -> Unit) {
        if (!LocalNetworkPermission.needsRequest(requireContext(), url)) {
            action()
            return
        }
        if (auto) return
        pendingLocalNetworkAction = action
        localNetworkPermissionLauncher.launch(Manifest.permission.ACCESS_LOCAL_NETWORK)
    }

    /** 当前模型是否被判定为推理模型；名称未知时按「不是」处理。 */
    private fun currentModelReasons(): Boolean {
        val name = binding.etModel.textString.trim()
        models.firstOrNull { it.id == name }?.let { return it.reasoning }
        return AiClient.guessReasoning(name)
    }

    /**
     * 档位含义跟着模型能力走：
     * - 推理模型：低 / 中 / 高 三档，映射到 reasoning_effort。
     * - 普通模型：只有「简洁」和「详细」两档，因为再多的档位在它身上没有区别。
     * 这样下拉栏里不会出现点了没反应的空档位。
     */
    private fun thinkingLevels(): List<Int> = if (currentModelReasons()) listOf(0, 1, 2) else listOf(1, 2)

    private fun thinkingLabels(levels: List<Int>): List<String> = levels.map {
        if (currentModelReasons()) {
            when (it) {
                0 -> R.string.ai_thinking_low.str
                1 -> R.string.ai_thinking_medium.str
                else -> R.string.ai_thinking_high.str
            }
        } else {
            when (it) {
                1 -> R.string.ai_thinking_concise.str
                else -> R.string.ai_thinking_detailed.str
            }
        }
    }

    /** 依据当前模型重建思考强度下拉栏，并尽量保住用户原本的选择。 */
    private fun refreshThinkingOptions(modelName: String) {
        val levels = thinkingLevels()
        // 换模型时旧档位可能不存在了，退回最接近的中档
        pendingThinking = if (pendingThinking in levels) pendingThinking else levels.first()
        val adapter = ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, thinkingLabels(levels))
        binding.actThinking.setAdapter(adapter)
        binding.actThinking.setText(thinkingLabels(levels)[levels.indexOf(pendingThinking)], false)
        val hint = if (currentModelReasons()) {
            R.string.ai_thinking_hint_reasoning
        } else {
            R.string.ai_thinking_hint_plain
        }
        binding.tvThinkingHint.text = hint.str
        if (modelName.isNotBlank() && models.isNotEmpty() &&
            models.none { it.id == modelName }
        ) {
            // 手打了云端不存在的名字，提醒但仍然允许（部分代理不开 /models）
            binding.tvTestResult.visibility = View.VISIBLE
            binding.tvTestResult.text = R.string.ai_model_not_in_list.str
        }
    }

    private fun selectModel(id: String) {
        if (id.isBlank()) return
        binding.etModel.setText(id, false)
        binding.etModel.dismissDropDown()
        binding.tvTestResult.visibility = View.GONE
        refreshThinkingOptions(id)
    }

    /**
     * Fills the model dropdown from a freshly fetched list.
     *
     * The selection is kept in this order: whatever the user is looking at
     * right now, then the previously saved model, then the first entry. The
     * current field value has to win, otherwise "test connection" would quietly
     * undo a choice the user just made.
     */
    private fun applyModels(list: List<AiClient.AiModel>) {
        models = list
        binding.etModel.setAdapter(
            ArrayAdapter(requireContext(), android.R.layout.simple_list_item_1, list.map { it.id })
        )
        val current = binding.etModel.textString.trim()
        val saved = Preferences.aiModel?.takeIf { it.isNotBlank() }
        val chosen = when {
            current.isNotBlank() && list.any { it.id == current } -> current
            saved != null && list.any { it.id == saved } -> saved
            else -> list.firstOrNull()?.id.orEmpty()
        }
        binding.etModel.setText(chosen, false)
        refreshThinkingOptions(chosen)
    }

    private fun queryModels(auto: Boolean) {
        val key = binding.etApiKey.textString.trim()
        if (key.isBlank()) {
            if (!auto) toast(R.string.ai_prompt_not_configured)
            return
        }
        ensureLocalNetworkPermission(currentBaseUrl(), auto) {
            if (auto) {
                // 自动拉取失败不打扰用户，等他自己点按钮再说
                binding.btnQueryModels.isEnabled = false
            } else {
                binding.btnQueryModels.isEnabled = false
                binding.btnQueryModels.text = R.string.pls_wait.str
            }
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { currentClient().listModels() }
                }
                binding.btnQueryModels.isEnabled = true
                binding.btnQueryModels.text = R.string.ai_query_models.str
                result.onSuccess { list ->
                    lastQueryError = null
                    applyModels(list)
                    showStatus(R.string.ai_query_models_ok.format(list.size))
                }.onFailure { e ->
                    val msg = describeFailure(e)
                    lastQueryError = msg
                    showStatus(R.string.ai_query_models_failed_detail.format(msg))
                }
            }
        }
    }

    /** Writes to the one-line status area under the buttons. */
    private fun showStatus(text: String) {
        binding.tvTestResult.visibility = View.VISIBLE
        binding.tvTestResult.text = text
    }

    private fun testConnection() {
        if (binding.etApiKey.textString.isBlank()) {
            toast(R.string.ai_prompt_not_configured)
            return
        }
        ensureLocalNetworkPermission(currentBaseUrl(), auto = false) {
            binding.tvTestResult.visibility = View.VISIBLE
            binding.tvTestResult.text = R.string.pls_wait.str
            binding.btnTest.isEnabled = false
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching { currentClient().listModels() }
                }
                binding.btnTest.isEnabled = true
                result.onSuccess { list ->
                    applyModels(list)
                    // Model list refreshed as a side effect; still say so here, but
                    // the test verdict is what the user just asked for.
                    showStatus(R.string.ai_test_ok_models.format(list.size))
                }.onFailure { e ->
                    showStatus(R.string.ai_test_failed.format(describeFailure(e)))
                }
            }
        }
    }

    /** 把异常翻译成用户能看懂、且能据此排查的一句话。 */
    private fun describeFailure(e: Throwable): String {
        // A provider's own words beat any guess we could make.
        (e as? AiClient.ApiHttpException)?.let { http ->
            val detail = http.message.orEmpty().take(200)
            return when (http.kind) {
                AiClient.Failure.AUTH -> R.string.ai_auth_error.str
                AiClient.Failure.QUOTA -> R.string.ai_quota_error.str
                AiClient.Failure.NETWORK -> R.string.ai_network_error.str
                AiClient.Failure.ENDPOINT -> R.string.ai_endpoint_error.format(detail)
                AiClient.Failure.REQUEST -> R.string.ai_request_error.format(detail)
                else -> detail.ifBlank { R.string.ai_network_error.str }
            }
        }
        val ai = e as? AiClient.AiException
        return when (ai?.kind) {
            AiClient.Failure.AUTH -> R.string.ai_auth_error.str
            AiClient.Failure.QUOTA -> R.string.ai_quota_error.str
            AiClient.Failure.NETWORK -> R.string.ai_network_error.str
            AiClient.Failure.FORMAT -> R.string.ai_format_error.str
            else -> (ai?.message ?: e.message).orEmpty().take(200)
                .ifBlank { R.string.ai_network_error.str }
        }
    }

    private fun saveConfig() {
        val key = binding.etApiKey.textString.trim()
        val url = binding.etApiUrl.textString.trim().ifBlank { R.string.ai_api_url_default.str }
        val model = binding.etModel.textString.trim()
        if (key.isBlank()) {
            toast(R.string.ai_prompt_not_configured)
            return
        }
        if (model.isBlank()) {
            // 不拦着用户保存，只说清楚生成前需要它
            toast(R.string.ai_model_required)
            binding.etModel.requestFocus()
            binding.etModel.showDropDown()
            return
        }
        Preferences.aiApiKey = key
        Preferences.aiApiUrl = url
        Preferences.aiModel = model
        Preferences.aiThinkingLevel = pendingThinking
        Preferences.aiAllowRunningRecords = binding.ckAllowRecords.isChecked
        toast(R.string.ai_config_saved)
        onSaved?.invoke()
        dismiss()
    }
}
