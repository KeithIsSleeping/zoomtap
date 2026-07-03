package com.precisionbuttons.app.ui

import android.graphics.drawable.GradientDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.precisionbuttons.app.databinding.ItemProfileBinding
import com.precisionbuttons.app.model.Profile

class ProfileAdapter(
    private val activeIdProvider: () -> String,
    private val onActivate: (Profile) -> Unit,
    private val onMenu: (Profile, View) -> Unit
) : RecyclerView.Adapter<ProfileAdapter.VH>() {

    private val items = mutableListOf<Profile>()

    fun submit(list: List<Profile>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    inner class VH(val binding: ItemProfileBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemProfileBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val profile = items[position]
        val active = profile.id == activeIdProvider()
        val density = holder.itemView.resources.displayMetrics.density
        val cyan = 0xFF00E5FF.toInt()
        with(holder.binding) {
            profileName.text = profile.name.ifBlank { "(unnamed)" }
            val count = profile.keys.size
            val noun = if (count == 1) "button" else "buttons"
            profileMeta.text = if (active) "$count $noun \u00B7 Active" else "$count $noun"
            profileMeta.setTextColor(if (active) cyan else 0xFFB0B0C0.toInt())

            // Cyan left accent bar marks the active profile.
            activeBar.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 2f * density
                setColor(if (active) cyan else 0x00000000)
            }

            if (active) {
                profileCard.strokeColor = cyan
                profileCard.strokeWidth = (1.5f * density).toInt()
            } else {
                profileCard.strokeWidth = 0
            }

            profileCard.setOnClickListener { onActivate(profile) }
            menuButton.setOnClickListener { onMenu(profile, it) }
        }
    }
}
