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
        with(holder.binding) {
            profileName.text = profile.name.ifBlank { "(unnamed)" }
            val count = profile.keys.size
            val noun = if (count == 1) "button" else "buttons"
            profileMeta.text = if (active) "$count $noun \u00B7 Active" else "$count $noun"

            activeDot.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                if (active) {
                    setColor(0xFF4CAF50.toInt())
                } else {
                    setColor(0x00000000)
                    setStroke((1.5f * density).toInt(), 0x66888888)
                }
            }

            profileCard.strokeColor = if (active) 0xFF4CAF50.toInt() else 0x33888888
            profileCard.strokeWidth = ((if (active) 2f else 1f) * density).toInt()

            profileCard.setOnClickListener { onActivate(profile) }
            menuButton.setOnClickListener { onMenu(profile, it) }
        }
    }
}
