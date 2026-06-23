package com.screenkeys.app.data

import android.content.Context
import com.screenkeys.app.model.KeyConfig
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists the list of [KeyConfig] to SharedPreferences as a JSON array.
 * Single source of truth shared between the UI and the overlay service.
 */
object KeyStore {
    private const val PREFS = "screenkeys_prefs"
    private const val KEY_LIST = "keys"
    private const val KEY_TOOLBAR_X = "toolbar_x"
    private const val KEY_TOOLBAR_Y = "toolbar_y"
    private const val KEY_HANDLE_SIDE = "handle_side"
    private const val KEY_HANDLE_Y = "handle_y"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun load(context: Context): MutableList<KeyConfig> {
        val raw = prefs(context).getString(KEY_LIST, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            MutableList(arr.length()) { i -> KeyConfig.fromJson(arr.getJSONObject(i)) }
        } catch (e: Exception) {
            mutableListOf()
        }
    }

    fun save(context: Context, keys: List<KeyConfig>) {
        val arr = JSONArray()
        keys.forEach { arr.put(it.toJson()) }
        prefs(context).edit().putString(KEY_LIST, arr.toString()).apply()
    }

    fun upsert(context: Context, key: KeyConfig) {
        val list = load(context)
        val idx = list.indexOfFirst { it.id == key.id }
        if (idx >= 0) list[idx] = key else list.add(key)
        save(context, list)
    }

    fun delete(context: Context, id: String) {
        val list = load(context)
        list.removeAll { it.id == id }
        save(context, list)
    }

    /** Persists the last position the user dragged the edit toolbar to. */
    fun saveToolbarPosition(context: Context, x: Int, y: Int) {
        prefs(context).edit().putInt(KEY_TOOLBAR_X, x).putInt(KEY_TOOLBAR_Y, y).apply()
    }

    /** Returns the saved edit-toolbar position, or null if it has never been moved. */
    fun loadToolbarPosition(context: Context): Pair<Int, Int>? {
        val p = prefs(context)
        if (!p.contains(KEY_TOOLBAR_X)) return null
        return p.getInt(KEY_TOOLBAR_X, 0) to p.getInt(KEY_TOOLBAR_Y, 0)
    }

    /** Persists the docked side (0 = left, 1 = right) and vertical position of the control handle. */
    fun saveHandlePosition(context: Context, side: Int, y: Int) {
        prefs(context).edit().putInt(KEY_HANDLE_SIDE, side).putInt(KEY_HANDLE_Y, y).apply()
    }

    /** Returns the saved control-handle (side, y), or null if it has never been moved. */
    fun loadHandlePosition(context: Context): Pair<Int, Int>? {
        val p = prefs(context)
        if (!p.contains(KEY_HANDLE_SIDE)) return null
        return p.getInt(KEY_HANDLE_SIDE, 0) to p.getInt(KEY_HANDLE_Y, 0)
    }
}
