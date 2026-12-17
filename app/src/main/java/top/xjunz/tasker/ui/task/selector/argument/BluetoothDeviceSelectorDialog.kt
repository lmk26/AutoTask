/*
 * Copyright (c) 2024 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.task.selector.argument

import android.os.Bundle
import android.view.View
import androidx.fragment.app.viewModels
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView.Adapter
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.DialogEnumSelectorBinding
import top.xjunz.tasker.databinding.ItemEnumSelectorBinding
import top.xjunz.tasker.ktx.doWhenCreated
import top.xjunz.tasker.ktx.observeNostalgic
import top.xjunz.tasker.ktx.text
import top.xjunz.tasker.ui.base.BaseDialogFragment
import top.xjunz.tasker.ui.base.inlineAdapter
import top.xjunz.tasker.util.ClickListenerUtil.setNoDoubleClickListener

/**
 * 「已配对蓝牙设备」单选对话框（A6）。
 *
 * 原版的行为是：点「当前连接的蓝牙设备名称是」的参数时，弹一个已配对设备列表让用户挑；
 * 移植版直接把参数编辑器丢给了通用文本框，所以用户必须手输设备名。
 *
 * 本对话框复用 [EnumSelectorDialog] 的布局与交互（同样的卡片网格、同样的单选高亮），
 * 只把「选择集合如何换算成结果」改成设备名。为什么另起一个类而不是给
 * [EnumSelectorDialog] 加分支：后者是通用的「按下标选枚举」，把它改成能返回带空值的
 * 字符串会污染所有既有调用点；这里的语义是「选一台设备，或选择手输」，自成一体。
 *
 * **优雅降级**：设备列表由调用方先查好再传进来。查不到时调用方根本不会打开本对话框
 * （而是直接回落到 [top.xjunz.tasker.ui.common.TextEditorDialog]），所以这里永远拿到
 * 一个真实的非空列表；即便真的传了空表，本对话框也会把「手动输入」选项留在最后，
 * 不会出现「空列表 + 无法关闭」的死局。
 *
 * @author xjunz 2024/11/10
 */
class BluetoothDeviceSelectorDialog :
    BaseDialogFragment<DialogEnumSelectorBinding>() {

    override val isFullScreen: Boolean = false

    companion object {

        /**
         * 列表末尾的「手动输入」哨兵下标偏移。
         *
         * 用一个明确的常量而不是魔法数：列表长度 + 0 是设备项，
         * 列表长度 + [MANUAL_INPUT_OFFSET] 才是手输项。
         */
        const val MANUAL_INPUT_OFFSET = 1
    }

    private class InnerViewModel : ViewModel() {

        var title: CharSequence? = null

        /** 已配对设备名，由构造方填入。 */
        var devices: List<String> = emptyList()

        /** 当前已选中设备（用于回显），可为 null。 */
        var selectedDevice: String? = null

        val selectedIndexes = mutableSetOf<Int>()

        val changedIndex = MutableLiveData<Int>()

        /** 点击「手动输入」时回调。 */
        var onManualInputRequested: (() -> Unit)? = null

        /** 选中某台设备时回调。 */
        var onDeviceSelected: ((String) -> Unit)? = null

        /** 列表项：设备在前，末尾一项是「手动输入」。 */
        fun items(): List<CharSequence> {
            val list = ArrayList<CharSequence>(devices.size + 1)
            list.addAll(devices)
            list.add(manualInputLabel)
            return list
        }

        var manualInputLabel: CharSequence = ""

        fun isManualInput(index: Int): Boolean = index == devices.size

        fun toggleSelection(index: Int) {
            if (isManualInput(index)) {
                // 「手动输入」不是一种选择状态，而是一个立即执行的入口。
                onManualInputRequested?.invoke()
                return
            }
            if (selectedIndexes.contains(index)) {
                selectedIndexes.remove(index)
            } else {
                selectedIndexes.clear()
                selectedIndexes.add(index)
            }
            changedIndex.value = index
        }

        fun complete() {
            val index = selectedIndexes.firstOrNull() ?: return
            if (isManualInput(index)) {
                onManualInputRequested?.invoke()
            } else {
                devices.getOrNull(index)?.let { onDeviceSelected?.invoke(it) }
            }
        }
    }

    private val viewModel by viewModels<InnerViewModel>()

    private val adapter: Adapter<*> by lazy {
        inlineAdapter(viewModel.items(), ItemEnumSelectorBinding::class.java, {
            itemView.setNoDoubleClickListener {
                val position = bindingAdapterPosition
                if (position == androidx.recyclerview.widget.RecyclerView.NO_POSITION) {
                    return@setNoDoubleClickListener
                }
                if (viewModel.isManualInput(position)) {
                    viewModel.toggleSelection(position)
                } else {
                    // 单击即选中（列表本来就短，省掉「选完再点完成」的一步）。
                    viewModel.selectedIndexes.clear()
                    viewModel.selectedIndexes.add(position)
                    adapter.notifyDataSetChanged()
                    viewModel.onDeviceSelected?.invoke(viewModel.devices[position])
                    dismiss()
                }
            }
        }) { b, p, i ->
            b.tvTitle.text = i
            b.root.isSelected = viewModel.selectedIndexes.contains(p)
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        // 设备名可能较长，单列显示比 EnumSelectorDialog 默认的 3 列好读。
        (binding.rvEnum.layoutManager as GridLayoutManager).spanCount = 1
        binding.rvEnum.adapter = adapter
        binding.tvTitle.text = viewModel.title
        binding.btnComplete.setNoDoubleClickListener {
            if (viewModel.selectedIndexes.isEmpty()) {
                toastAndShake(R.string.error_no_selection)
            } else {
                viewModel.complete()
                dismiss()
            }
        }
        binding.btnCancel.setOnClickListener {
            dismiss()
        }
        observeNostalgic(viewModel.changedIndex) { _, _ ->
            adapter.notifyDataSetChanged()
        }
    }

    /**
     * @param title 对话框标题
     * @param devices 已配对设备名（非空；调用方负责在查不到时降级）
     * @param selected 当前参数值，用于回显选中
     * @param onDeviceSelected 用户选中某台设备
     * @param onManualInputRequested 用户选择手动输入（一般回落到文本编辑框）
     */
    fun init(
        title: CharSequence?,
        devices: List<String>,
        selected: String?,
        onDeviceSelected: (String) -> Unit,
        onManualInputRequested: () -> Unit
    ): BluetoothDeviceSelectorDialog = doWhenCreated {
        viewModel.title = title
        viewModel.devices = devices
        viewModel.selectedDevice = selected
        viewModel.manualInputLabel = R.string.bluetooth_device_manual_input.text
        viewModel.onDeviceSelected = onDeviceSelected
        viewModel.onManualInputRequested = onManualInputRequested
        // 回显：当前值正好是某台已配对设备时把它选中。
        val index = selected?.let { value ->
            devices.indexOfFirst { it.equals(value, ignoreCase = true) }
        } ?: -1
        if (index >= 0) viewModel.selectedIndexes.add(index)
    }
}
