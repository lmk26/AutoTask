/*
 * Copyright (c) 2023 xjunz. All rights reserved.
 */

package top.xjunz.tasker.ui.main

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.isVisible
import androidx.recyclerview.widget.RecyclerView
import top.xjunz.tasker.Preferences
import top.xjunz.tasker.R
import top.xjunz.tasker.databinding.ItemMainOptionBinding
import top.xjunz.tasker.databinding.ItemMainOptionBubbleBinding
import top.xjunz.tasker.ktx.text

class AboutOptionAdapter(
    private val options: Array<MainOption>,
    private val onOptionClicked: (View, MainOption) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    companion object {
        private const val TYPE_NORMAL = 0
        private const val TYPE_BUBBLE = 1
    }

    override fun getItemViewType(position: Int): Int {
        return when (options[position]) {
            is MainOption.BubbleSettings -> TYPE_BUBBLE
            else -> TYPE_NORMAL
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return when (viewType) {
            TYPE_BUBBLE -> BubbleViewHolder(
                ItemMainOptionBubbleBinding.inflate(inflater, parent, false)
            )
            else -> NormalViewHolder(
                ItemMainOptionBinding.inflate(inflater, parent, false)
            )
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val option = options[position]
        when (holder) {
            is NormalViewHolder -> holder.bind(option, onOptionClicked)
            is BubbleViewHolder -> holder.bind()
        }
    }

    override fun getItemCount(): Int = options.size

    open class NormalViewHolder(
        val binding: ItemMainOptionBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind(option: MainOption, onClick: (View, MainOption) -> Unit) {
            binding.root.setOnClickListener { view ->
                onClick(view, option)
            }
            binding.tvTitle.text = option.title.text
            val desc = option.desc.invoke()
            binding.tvDesc.isVisible = desc != null
            if (desc != null) {
                binding.tvDesc.text = when (desc) {
                    is Int -> desc.text
                    is CharSequence -> desc
                    else -> desc.toString()
                }
            }
            binding.ivIcon.setImageResource(option.icon)
            binding.tvDesc2.isVisible = option.longDesc != -1
            if (option.longDesc != -1) {
                binding.tvDesc2.text = option.longDesc.text
            }
        }
    }

    open class BubbleViewHolder(
        val binding: ItemMainOptionBubbleBinding
    ) : RecyclerView.ViewHolder(binding.root) {

        fun bind() {
            val currentSize = Preferences.manualTriggerBubbleSize
            binding.sbSize.value = currentSize.toFloat()
            binding.tvSizeValue.text = String.format(
                binding.root.context.getString(R.string.format_bubble_size), currentSize
            )

            binding.sbSize.addOnChangeListener { _, value, _ ->
                val size = value.toInt()
                Preferences.manualTriggerBubbleSize = size
                binding.tvSizeValue.text = String.format(
                    binding.root.context.getString(R.string.format_bubble_size), size
                )
            }

            // The switch state is the only source of truth: bind from the preference and
            // listen with the listener detached while setting it, so recycling the holder can
            // never write the old row's value back.
            binding.swLock.setOnCheckedChangeListener(null)
            binding.swLock.isChecked = Preferences.bubbleLocked
            binding.swLock.setOnCheckedChangeListener { _, isChecked ->
                Preferences.bubbleLocked = isChecked
            }
        }
    }
}
