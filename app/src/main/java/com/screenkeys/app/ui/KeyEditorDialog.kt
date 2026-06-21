package com.screenkeys.app.ui

import android.content.Context
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import androidx.appcompat.app.AlertDialog
import com.screenkeys.app.databinding.DialogKeyEditorBinding
import com.screenkeys.app.model.ActionType
import com.screenkeys.app.model.KeyConfig
import kotlin.math.max

/**
 * AlertDialog for editing a single key's label, size, text size, corner radius and colors.
 */
object KeyEditorDialog {

    private val PALETTE = listOf(
        0xCC3F51B5.toInt(), // indigo
        0xCCF44336.toInt(), // red
        0xCC4CAF50.toInt(), // green
        0xCCFF9800.toInt(), // orange
        0xCC9C27B0.toInt(), // purple
        0xCC00BCD4.toInt(), // cyan
        0xFF000000.toInt(), // black
        0xFFFFFFFF.toInt()  // white
    )

    // Action labels for the type spinner are defined inline in show().

    fun show(
        context: Context,
        original: KeyConfig,
        onPreview: (KeyConfig) -> Unit = {},
        onCancel: () -> Unit = {},
        onClose: () -> Unit = {},
        onRecordTarget: (KeyConfig) -> Unit = {},
        onSave: (KeyConfig) -> Unit
    ) {
        val binding = DialogKeyEditorBinding.inflate(android.view.LayoutInflater.from(context))
        val draft = original.copy()

        var committed = false
        var dialogHolder: AlertDialog? = null

        fun preview() = onPreview(draft.copy())

        // Action type
        val actionLabels = listOf("Tap the screen", "Type text")
        binding.actionTypeSpinner.adapter = ArrayAdapter(
            context, android.R.layout.simple_spinner_dropdown_item, actionLabels
        )
        binding.actionTypeSpinner.setSelection(if (draft.actionType == ActionType.TEXT) 1 else 0)

        fun applyActionVisibility() {
            val isTap = binding.actionTypeSpinner.selectedItemPosition == 0
            binding.tapHint.visibility = if (isTap) View.VISIBLE else View.GONE
            binding.targetStatus.visibility = if (isTap) View.VISIBLE else View.GONE
            binding.recordButton.visibility = if (isTap) View.VISIBLE else View.GONE
            binding.outputLabel.visibility = if (isTap) View.GONE else View.VISIBLE
            binding.outputInput.visibility = if (isTap) View.GONE else View.VISIBLE
        }
        binding.actionTypeSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(p: android.widget.AdapterView<*>?, v: View?, pos: Int, id: Long) =
                    applyActionVisibility()
                override fun onNothingSelected(p: android.widget.AdapterView<*>?) {}
            }
        applyActionVisibility()

        binding.targetStatus.text = if (draft.targetX >= 0 && draft.targetY >= 0)
            "Tap target: (${draft.targetX}, ${draft.targetY})" else "Tap target: not set (taps where the button sits)"
        binding.recordButton.setOnClickListener {
            draft.actionType = ActionType.TAP
            draft.label = binding.labelInput.text.toString()
            draft.outputText = binding.outputInput.text.toString()
            draft.textSize = max(8, binding.textSizeBar.progress)
            draft.cornerRadius = binding.radiusBar.progress
            committed = true
            onRecordTarget(draft)
            dialogHolder?.dismiss()
        }

        binding.labelInput.setText(draft.label)
        binding.outputInput.setText(draft.outputText)
        binding.labelInput.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, st: Int, c: Int, a: Int) {}
            override fun onTextChanged(s: CharSequence?, st: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                draft.label = s?.toString().orEmpty()
                preview()
            }
        })

        binding.textSizeBar.progress = draft.textSize
        binding.textSizeValue.text = "Text size: ${draft.textSize}sp"
        binding.textSizeBar.setOnSeekBarChangeListener(simpleListener {
            val v = max(8, it)
            draft.textSize = v
            binding.textSizeValue.text = "Text size: ${v}sp"
            preview()
        })

        binding.radiusBar.progress = draft.cornerRadius
        binding.radiusValue.text = "Corner radius: ${draft.cornerRadius}dp"
        binding.radiusBar.setOnSeekBarChangeListener(simpleListener {
            draft.cornerRadius = it
            binding.radiusValue.text = "Corner radius: ${it}dp"
            preview()
        })

        buildSwatches(context, binding.bgColorRow, draft.backgroundColor) {
            draft.backgroundColor = it
            preview()
        }
        buildSwatches(context, binding.textColorRow, draft.textColor) {
            draft.textColor = it
            preview()
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle("Edit key")
            .setView(binding.root)
            .setPositiveButton("Save") { _, _ ->
                draft.actionType = if (binding.actionTypeSpinner.selectedItemPosition == 1)
                    ActionType.TEXT else ActionType.TAP
                draft.label = binding.labelInput.text.toString()
                draft.outputText = binding.outputInput.text.toString()
                draft.textSize = max(8, binding.textSizeBar.progress)
                draft.cornerRadius = binding.radiusBar.progress
                committed = true
                onSave(draft)
            }
            .setNegativeButton("Cancel", null)
            .create()
        dialogHolder = dialog
        dialog.setOnDismissListener {
            if (!committed) onCancel()
            onClose()
        }
        dialog.show()
    }

    private fun buildSwatches(
        context: Context,
        row: LinearLayout,
        selected: Int,
        onPick: (Int) -> Unit
    ) {
        row.removeAllViews()
        val density = context.resources.displayMetrics.density
        val sizePx = (40 * density).toInt()
        val marginPx = (6 * density).toInt()
        val swatches = mutableListOf<View>()

        fun refresh(picked: Int) {
            swatches.forEachIndexed { i, v ->
                v.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(PALETTE[i])
                    val strokeColor = if (PALETTE[i] == picked) 0xFF000000.toInt() else 0x33000000
                    setStroke((if (PALETTE[i] == picked) 4 else 1).times(density).toInt(), strokeColor)
                }
            }
        }

        PALETTE.forEach { color ->
            val v = View(context)
            val lp = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                marginEnd = marginPx
            }
            v.layoutParams = lp
            v.setOnClickListener {
                onPick(color)
                refresh(color)
            }
            row.addView(v)
            swatches.add(v)
        }
        refresh(selected)
    }

    private fun simpleListener(onChange: (Int) -> Unit) =
        object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: android.widget.SeekBar?, progress: Int, fromUser: Boolean) =
                onChange(progress)
            override fun onStartTrackingTouch(sb: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(sb: android.widget.SeekBar?) {}
        }
}
