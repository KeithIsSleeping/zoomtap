package com.screenkeys.app.ui

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.screenkeys.app.databinding.ItemKeyBinding
import com.screenkeys.app.model.KeyConfig

class KeyAdapter(
    private val onEdit: (KeyConfig) -> Unit,
    private val onDelete: (KeyConfig) -> Unit,
    private val onToggleEnabled: (KeyConfig, Boolean) -> Unit
) : RecyclerView.Adapter<KeyAdapter.VH>() {

    private val items = mutableListOf<KeyConfig>()

    fun submit(list: List<KeyConfig>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    inner class VH(val binding: ItemKeyBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemKeyBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val key = items[position]
        with(holder.binding) {
            keyLabel.text = key.label.ifBlank { "(no label)" }
            keyMeta.text = "${key.width} \u00D7 ${key.height} px"

            enabledSwitch.setOnCheckedChangeListener(null)
            enabledSwitch.isChecked = key.enabled
            enabledSwitch.setOnCheckedChangeListener { _, checked ->
                onToggleEnabled(key, checked)
            }

            editButton.setOnClickListener { onEdit(key) }
            deleteButton.setOnClickListener { onDelete(key) }
        }
    }
}
