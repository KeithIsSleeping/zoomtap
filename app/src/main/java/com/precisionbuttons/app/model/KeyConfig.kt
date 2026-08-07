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
    var backgroundColor: Int = 0xFF3F51B5.toInt(),
    var textColor: Int = 0xFFFFFFFF.toInt(),
    var cornerRadius: Int = 0,
    var textSize: Int = 18,
    var opacity: Int = 100,
    var targetStyle: Int = 0,
    var targetSize: Int = 100,
    var targetColor: Int = 0,
    var targetOpacity: Int = 100,
    // Magnification factor for magnify-zone mode: the source region is the destination rect divided
    // by this, centred on targetX/targetY, and shown zoomed to fill the destination.
    var zoom: Float = 2.5f,
    // Where the zone's name label is drawn over the magnified image (see [LabelPosition]).
    var labelPosition: Int = LabelPosition.BOTTOM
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
        put("targetStyle", targetStyle)
        put("targetSize", targetSize)
        put("targetColor", targetColor)
        put("targetOpacity", targetOpacity)
        put("zoom", zoom.toDouble())
        put("labelPosition", labelPosition)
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
            cornerRadius = o.optInt("cornerRadius", 0),
            textSize = o.optInt("textSize", 18),
            opacity = o.optInt("opacity", 100),
            targetStyle = o.optInt("targetStyle", 0),
            targetSize = o.optInt("targetSize", 100),
            targetColor = o.optInt("targetColor", 0),
            targetOpacity = o.optInt("targetOpacity", 100),
            zoom = o.optDouble("zoom", 2.5).toFloat(),
            labelPosition = o.optInt("labelPosition", LabelPosition.BOTTOM)
        )

        /**
         * Target crosshair styles. [HIDDEN] draws nothing over the screen in normal mode (the tap
         * still happens); it stays visible while editing so it can still be moved/customised.
         */
        object TargetStyle {
            const val CROSSHAIR = 0
            const val DOT = 1
            const val RING = 2
            const val RETICLE = 3
            const val HIDDEN = 4
            val ALL = listOf(CROSSHAIR, DOT, RING, RETICLE, HIDDEN)
            fun name(style: Int) = when (style) {
                DOT -> "Dot"
                RING -> "Ring"
                RETICLE -> "Reticle"
                HIDDEN -> "Hidden"
                else -> "Crosshair"
            }
        }

        /**
         * Where a magnify zone's name label sits over the zoomed image. [BOTTOM] (centred along the
         * bottom edge) is the prominent default; [HIDDEN] shows no label.
         */
        object LabelPosition {
            const val BOTTOM = 0
            const val TOP = 1
            const val CENTER = 2
            const val HIDDEN = 3
            val ALL = listOf(BOTTOM, TOP, CENTER, HIDDEN)
            fun name(pos: Int) = when (pos) {
                TOP -> "Top"
                CENTER -> "Center"
                HIDDEN -> "Hidden"
                else -> "Bottom"
            }
        }

        /**
         * Palette of background colours assigned to new keys, in order. Mirrors the coloured
         * swatches in the editor (black/white are excluded as auto-assigned defaults).
         */
        val DEFAULT_COLORS = listOf(
            0xFF3F51B5.toInt(), // indigo
            0xFFF44336.toInt(), // red
            0xFF4CAF50.toInt(), // green
            0xFFFF9800.toInt(), // orange
            0xFF9C27B0.toInt(), // purple
            0xFF00BCD4.toInt()  // cyan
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
