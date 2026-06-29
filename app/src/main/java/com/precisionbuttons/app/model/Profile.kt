package com.precisionbuttons.app.model

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

/**
 * A named preset: a saved set of [KeyConfig] the user can activate. Only one profile is active at
 * a time; the overlay always renders the active profile's keys. Switching profiles swaps the whole
 * on-screen layout, so users can keep e.g. a "Gaming" set and a "Media" set and flip between them.
 */
data class Profile(
    val id: String = UUID.randomUUID().toString(),
    var name: String = "Profile",
    var locked: Boolean = false,
    val keys: MutableList<KeyConfig> = mutableListOf()
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("locked", locked)
        put("keys", JSONArray().also { arr -> keys.forEach { arr.put(it.toJson()) } })
    }

    /** A deep copy with a fresh id for every key, so duplicated profiles don't share key state. */
    fun duplicate(newName: String): Profile = Profile(
        id = UUID.randomUUID().toString(),
        name = newName,
        locked = locked,
        keys = keys.map { it.copy(id = UUID.randomUUID().toString()) }.toMutableList()
    )

    companion object {
        fun fromJson(o: JSONObject): Profile {
            val keysArr = o.optJSONArray("keys") ?: JSONArray()
            val keys = MutableList(keysArr.length()) { i -> KeyConfig.fromJson(keysArr.getJSONObject(i)) }
            return Profile(
                id = o.optString("id", UUID.randomUUID().toString()),
                name = o.optString("name", "Profile"),
                locked = o.optBoolean("locked", false),
                keys = keys
            )
        }

        /** Returns "Profile N" for the lowest N not already used by [existing] profile names. */
        fun nextName(existing: List<Profile>): String {
            val used = existing.mapNotNull {
                Regex("^Profile (\\d+)$").find(it.name.trim())?.groupValues?.get(1)?.toIntOrNull()
            }.toSet()
            var n = 1
            while (n in used) n++
            return "Profile $n"
        }
    }
}
