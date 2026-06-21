package com.screenkeys.app.model

import org.json.JSONObject
import java.util.UUID

/**
 * A single customizable on-screen key.
 *
 * Coordinates are absolute positions (in pixels) of the key's top-left corner relative
 * to the top-left of the screen. [size] is the side length of the (square) key in pixels.
 */
/** What a key does when tapped. */
enum class ActionType { TAP, TEXT }

data class KeyConfig(
    val id: String = UUID.randomUUID().toString(),
    var label: String = "Key",
    var actionType: ActionType = ActionType.TAP,
    var outputText: String = "",
    var x: Int = 100,
    var y: Int = 300,
    var size: Int = 160,
    var targetX: Int = -1,
    var targetY: Int = -1,
    var enabled: Boolean = true,
    var backgroundColor: Int = 0xCC3F51B5.toInt(),
    var textColor: Int = 0xFFFFFFFF.toInt(),
    var cornerRadius: Int = 24,
    var textSize: Int = 18
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("label", label)
        put("actionType", actionType.name)
        put("outputText", outputText)
        put("x", x)
        put("y", y)
        put("size", size)
        put("targetX", targetX)
        put("targetY", targetY)
        put("enabled", enabled)
        put("backgroundColor", backgroundColor)
        put("textColor", textColor)
        put("cornerRadius", cornerRadius)
        put("textSize", textSize)
    }

    companion object {
        fun fromJson(o: JSONObject): KeyConfig = KeyConfig(
            id = o.optString("id", UUID.randomUUID().toString()),
            label = o.optString("label", "Key"),
            actionType = parseActionType(o.optString("actionType", ActionType.TAP.name)),
            outputText = o.optString("outputText", ""),
            x = o.optInt("x", 100),
            y = o.optInt("y", 300),
            size = o.optInt("size", 160),
            targetX = o.optInt("targetX", -1),
            targetY = o.optInt("targetY", -1),
            enabled = o.optBoolean("enabled", true),
            backgroundColor = o.optInt("backgroundColor", 0xCC3F51B5.toInt()),
            textColor = o.optInt("textColor", 0xFFFFFFFF.toInt()),
            cornerRadius = o.optInt("cornerRadius", 24),
            textSize = o.optInt("textSize", 18)
        )

        // Keys saved before the Accessibility pivot used a KEYCODE action; map those to TAP.
        private fun parseActionType(raw: String): ActionType = when (raw) {
            ActionType.TEXT.name -> ActionType.TEXT
            else -> ActionType.TAP
        }
    }
}
