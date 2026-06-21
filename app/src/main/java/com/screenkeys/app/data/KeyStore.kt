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
}
