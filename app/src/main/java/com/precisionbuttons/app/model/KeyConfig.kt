package com.precisionbuttons.app.model

import org.json.JSONObject
import java.util.UUID

/**
 * A single customizable on-screen key. Tapping it injects a tap on the screen — either at the
 * button's own location, or at a recorded [targetX]/[targetY] point.
 *
 * Coordinates are absolute positions (in pixels) of the key's top-left corner relative
 * to the top-left of the screen. [size] is the side length of the (square) key in pixels.
 */
data class KeyConfig(
    val id: String = UUID.randomUUID().toString(),
    var label: String = "Key",
    var x: Int = 100,
    var y: Int = 300,
    var width: Int = 160,
    var height: Int = 160,
    var targetX: Int = -1,
    var targetY: Int = -1,
    var enabled: Boolean = true,
    var backgroundColor: Int = 0xCC3F51B5.toInt(),
    var textColor: Int = 0xFFFFFFFF.toInt(),
    var cornerRadius: Int = 24,
    var textSize: Int = 18,
    var opacity: Int = 100
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("x", x)
        put("y", y)
        put("width", width)
        put("height", height)
        put("targetX", targetX)
        put("targetY", targetY)
        put("enabled", enabled)
        put("backgroundColor", backgroundColor)
        put("textColor", textColor)
        put("cornerRadius", cornerRadius)
        put("textSize", textSize)
        put("opacity", opacity)
    }

    companion object {
        fun fromJson(o: JSONObject): KeyConfig = KeyConfig(
            id = o.optString("id", UUID.randomUUID().toString()),
            label = o.optString("label", "Key"),
            x = o.optInt("x", 100),
            y = o.optInt("y", 300),
            width = o.optInt("width", o.optInt("size", 160)),
            height = o.optInt("height", o.optInt("size", 160)),
            targetX = o.optInt("targetX", -1),
            targetY = o.optInt("targetY", -1),
            enabled = o.optBoolean("enabled", true),
            backgroundColor = o.optInt("backgroundColor", DEFAULT_COLORS.first()),
            textColor = o.optInt("textColor", 0xFFFFFFFF.toInt()),
            cornerRadius = o.optInt("cornerRadius", 24),
            textSize = o.optInt("textSize", 18),
            opacity = o.optInt("opacity", 100)
        )

        /**
         * Palette of background colours assigned to new keys, in order. Mirrors the coloured
         * swatches in the editor (black/white are excluded as auto-assigned defaults).
         */
        val DEFAULT_COLORS = listOf(
            0xCC3F51B5.toInt(), // indigo
            0xCCF44336.toInt(), // red
            0xCC4CAF50.toInt(), // green
            0xCCFF9800.toInt(), // orange
            0xCC9C27B0.toInt(), // purple
            0xCC00BCD4.toInt()  // cyan
        )

        /**
         * Returns the first [DEFAULT_COLORS] entry not already used by [existing] keys, so each new
         * key gets a distinct colour. Falls back to the least-used colour once every colour is taken.
         */
        fun nextColor(existing: List<KeyConfig>): Int {
            val used = existing.map { it.backgroundColor }.toSet()
            DEFAULT_COLORS.firstOrNull { it !in used }?.let { return it }
            return DEFAULT_COLORS.minByOrNull { color -> existing.count { it.backgroundColor == color } }
                ?: DEFAULT_COLORS.first()
        }

        /**
         * Returns the lowest positive integer (as a string) not already used as a label by
         * [existing] keys, so new keys are named "1", "2", "3"… Renaming a numbered key to
         * anything non-numeric frees its number for reuse by the next added key.
         */
        fun nextLabel(existing: List<KeyConfig>): String {
            val used = existing.mapNotNull { it.label.trim().toIntOrNull() }.toSet()
            var n = 1
            while (n in used) n++
            return n.toString()
        }
    }
}
