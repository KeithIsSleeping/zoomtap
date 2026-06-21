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
enum class ActionType { KEYCODE, TEXT }

data class KeyConfig(
    val id: String = UUID.randomUUID().toString(),
    var label: String = "Key",
    var actionType: ActionType = ActionType.KEYCODE,
    var keyCode: Int = 10, // KEYCODE_3
    var outputText: String = "",
    var x: Int = 100,
    var y: Int = 300,
    var size: Int = 160,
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
        put("keyCode", keyCode)
        put("outputText", outputText)
        put("x", x)
        put("y", y)
        put("size", size)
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
            actionType = runCatching {
                ActionType.valueOf(o.optString("actionType", ActionType.KEYCODE.name))
            }.getOrDefault(ActionType.KEYCODE),
            keyCode = o.optInt("keyCode", 10),
            outputText = o.optString("outputText", ""),
            x = o.optInt("x", 100),
            y = o.optInt("y", 300),
            size = o.optInt("size", 160),
            enabled = o.optBoolean("enabled", true),
            backgroundColor = o.optInt("backgroundColor", 0xCC3F51B5.toInt()),
            textColor = o.optInt("textColor", 0xFFFFFFFF.toInt()),
            cornerRadius = o.optInt("cornerRadius", 24),
            textSize = o.optInt("textSize", 18)
        )
    }
}
