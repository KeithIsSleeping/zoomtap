package com.precisionbuttons.app.data

import android.content.Context
import com.precisionbuttons.app.model.KeyConfig
import com.precisionbuttons.app.model.Profile
import org.json.JSONArray

/**
 * Persists all data to SharedPreferences. The unit of storage is a list of [Profile]s plus the id
 * of the active one; the active profile's keys are the live set rendered by the overlay.
 *
 * The key-level helpers ([load]/[save]/[upsert]/[delete]) operate on the active profile, so the
 * overlay service can stay profile-agnostic. Profile-level helpers manage the presets themselves.
 */
object KeyStore {
    private const val PREFS = "precisionbuttons_prefs"
    private const val KEY_LEGACY_LIST = "keys"
    private const val KEY_PROFILES = "profiles"
    private const val KEY_ACTIVE = "active_profile"
    private const val KEY_HUB_X = "hub_x"
    private const val KEY_HUB_Y = "hub_y"
    private const val KEY_HAPTICS = "haptics_enabled"
    private const val KEY_HIDE_ON_HOME = "hide_on_home_enabled"
    private const val KEY_LIVE_VIDEO = "magnify_live_video"
    // One-time migration flag: square existing zones' corners when the default changed to 0.
    private const val KEY_SQUARE_CORNERS_MIGRATED = "square_corners_migrated"
    // Where an unparseable profiles payload is stashed so a later save can't silently destroy it.
    private const val KEY_PROFILES_CORRUPT_BACKUP = "profiles_corrupt_backup"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // --- Profiles -------------------------------------------------------------

    /**
     * Ensures the profile list exists, migrating a legacy flat key list (if any) into a single
     * "Default" profile the first time. Always leaves at least one profile present and active.
     */
    private fun ensureMigrated(context: Context) {
        val p = prefs(context)
        if (p.contains(KEY_PROFILES)) return
        val legacyRaw = p.getString(KEY_LEGACY_LIST, null)
        val keys = if (legacyRaw != null) {
            try {
                val arr = JSONArray(legacyRaw)
                MutableList(arr.length()) { i -> KeyConfig.fromJson(arr.getJSONObject(i)) }
            } catch (e: Exception) {
                mutableListOf()
            }
        } else mutableListOf()
        val default = Profile(name = "Default", keys = keys)
        writeProfiles(context, listOf(default), default.id)
    }

    /**
     * One-time migration: the default corner radius changed from rounded (24) to square (0). Zones
     * created under the old default carry cornerRadius=24, so square every existing zone's corners
     * once, then set a flag so later per-zone customization (via the corner-radius slider) is kept.
     * Reads the raw profiles JSON directly to avoid recursing through [loadProfiles].
     */
    private fun migrateSquareCorners(context: Context) {
        val p = prefs(context)
        if (p.getBoolean(KEY_SQUARE_CORNERS_MIGRATED, false)) return
        val raw = p.getString(KEY_PROFILES, null)
        if (raw != null) {
            try {
                val arr = JSONArray(raw)
                val out = JSONArray()
                for (i in 0 until arr.length()) {
                    // Migrate each profile independently; a single malformed entry is passed through
                    // unchanged rather than aborting migration for the whole set.
                    try {
                        val profile = Profile.fromJson(arr.getJSONObject(i))
                        profile.keys.forEach { it.cornerRadius = 0 }
                        out.put(profile.toJson())
                    } catch (e: Exception) {
                        out.put(arr.getJSONObject(i))
                    }
                }
                p.edit()
                    .putString(KEY_PROFILES, out.toString())
                    .putBoolean(KEY_SQUARE_CORNERS_MIGRATED, true)
                    .apply()
                return
            } catch (e: Exception) {
                // Root array unparseable; fall through to just set the flag so we don't retry.
            }
        }
        p.edit().putBoolean(KEY_SQUARE_CORNERS_MIGRATED, true).apply()
    }

    private fun writeProfiles(context: Context, profiles: List<Profile>, activeId: String) {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        prefs(context).edit()
            .putString(KEY_PROFILES, arr.toString())
            .putString(KEY_ACTIVE, activeId)
            .apply()
    }

    fun loadProfiles(context: Context): MutableList<Profile> {
        ensureMigrated(context)
        migrateSquareCorners(context)
        val raw = prefs(context).getString(KEY_PROFILES, null) ?: return mutableListOf()
        val arr = try {
            JSONArray(raw)
        } catch (e: Exception) {
            // Root payload is corrupt. Stash it (once) so a subsequent save can't silently clobber
            // recoverable data, then surface an empty list to callers.
            prefs(context).edit()
                .putString(KEY_PROFILES_CORRUPT_BACKUP, raw)
                .remove(KEY_PROFILES)
                .apply()
            return mutableListOf()
        }
        // Parse each profile independently so one corrupt entry doesn't discard the whole set.
        val out = mutableListOf<Profile>()
        for (i in 0 until arr.length()) {
            try {
                out.add(Profile.fromJson(arr.getJSONObject(i)))
            } catch (e: Exception) {
                // Skip only the malformed profile.
            }
        }
        return out
    }

    fun saveProfiles(context: Context, profiles: List<Profile>) {
        writeProfiles(context, profiles, activeProfileId(context))
    }

    fun activeProfileId(context: Context): String {
        ensureMigrated(context)
        val id = prefs(context).getString(KEY_ACTIVE, null)
        if (id != null) return id
        val first = loadProfiles(context).firstOrNull()
        val fallback = first?.id ?: ""
        prefs(context).edit().putString(KEY_ACTIVE, fallback).apply()
        return fallback
    }

    fun activeProfile(context: Context): Profile {
        val profiles = loadProfiles(context)
        val id = activeProfileId(context)
        profiles.firstOrNull { it.id == id }?.let { return it }
        val first = profiles.firstOrNull() ?: Profile(name = "Default").also {
            writeProfiles(context, listOf(it), it.id)
        }
        prefs(context).edit().putString(KEY_ACTIVE, first.id).apply()
        return first
    }

    fun setActiveProfile(context: Context, id: String) {
        val profiles = loadProfiles(context)
        if (profiles.none { it.id == id }) return
        prefs(context).edit().putString(KEY_ACTIVE, id).apply()
    }

    fun createProfile(context: Context, name: String): Profile {
        val profiles = loadProfiles(context)
        val profile = Profile(name = name)
        profiles.add(profile)
        writeProfiles(context, profiles, profile.id)
        return profile
    }

    fun duplicateProfile(context: Context, id: String): Profile? {
        val profiles = loadProfiles(context)
        val source = profiles.firstOrNull { it.id == id } ?: return null
        val copy = source.duplicate("${source.name} copy")
        val idx = profiles.indexOfFirst { it.id == id }
        profiles.add(idx + 1, copy)
        writeProfiles(context, profiles, activeProfileId(context))
        return copy
    }

    fun renameProfile(context: Context, id: String, name: String) {
        val profiles = loadProfiles(context)
        profiles.firstOrNull { it.id == id }?.let { it.name = name }
        writeProfiles(context, profiles, activeProfileId(context))
    }

    /** Deletes a profile. Refuses to delete the last remaining one; re-points active if needed. */
    fun deleteProfile(context: Context, id: String) {
        val profiles = loadProfiles(context)
        if (profiles.size <= 1) return
        val wasActive = activeProfileId(context) == id
        profiles.removeAll { it.id == id }
        val newActive = if (wasActive) profiles.first().id else activeProfileId(context)
        writeProfiles(context, profiles, newActive)
    }

    // --- Keys (operate on the active profile) ---------------------------------

    fun load(context: Context): MutableList<KeyConfig> = activeProfile(context).keys

    fun save(context: Context, keys: List<KeyConfig>) {
        val profiles = loadProfiles(context)
        val id = activeProfileId(context)
        val profile = profiles.firstOrNull { it.id == id } ?: return
        profile.keys.clear()
        profile.keys.addAll(keys)
        writeProfiles(context, profiles, id)
    }

    fun upsert(context: Context, key: KeyConfig) {
        val list = load(context)
        val idx = list.indexOfFirst { it.id == key.id }
        if (idx >= 0) list[idx] = key else list.add(key)
        save(context, list)
    }

    /** Removes a key. A profile may be left empty; new zones can always be added in edit mode. */
    fun delete(context: Context, id: String) {
        val list = load(context)
        list.removeAll { it.id == id }
        save(context, list)
    }

    /** Whether the active profile is locked (buttons can't be moved/resized). */
    fun isActiveLocked(context: Context): Boolean = activeProfile(context).locked

    /** Sets the active profile's locked state. */
    fun setActiveLocked(context: Context, locked: Boolean) {
        val profiles = loadProfiles(context)
        val id = activeProfileId(context)
        profiles.firstOrNull { it.id == id }?.let { it.locked = locked }
        writeProfiles(context, profiles, id)
    }

    // --- Overlay chrome position memory ---------------------------------------

    /**
     * Persists the floating control hub's centre in the device's natural (rotation-0) frame, so the
     * hub stays glued to the same physical spot across orientation changes — exactly like the keys.
     */
    fun saveHubPosition(context: Context, naturalCx: Int, naturalCy: Int) {
        prefs(context).edit().putInt(KEY_HUB_X, naturalCx).putInt(KEY_HUB_Y, naturalCy).apply()
    }

    /** Returns the saved hub centre in the natural frame, or null if it has never been moved. */
    fun loadHubPosition(context: Context): Pair<Int, Int>? {
        val p = prefs(context)
        if (!p.contains(KEY_HUB_X)) return null
        return p.getInt(KEY_HUB_X, 0) to p.getInt(KEY_HUB_Y, 0)
    }

    // --- App settings ---------------------------------------------------------

    /** Whether a button vibrates when tapped (default on). */
    fun isHapticsEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HAPTICS, true)

    fun setHapticsEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HAPTICS, enabled).apply()
    }

    /**
     * Whether pressing Home automatically minimises the visible buttons into the control hub
     * (default on). The overlay keeps running; the buttons fly into the hub and are re-shown from
     * the hub menu, so a game/app underneath isn't left cluttered when the user steps away.
     */
    fun isHideOnHomeEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_HIDE_ON_HOME, true)

    fun setHideOnHomeEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_HIDE_ON_HOME, enabled).apply()
    }

    /**
     * Whether magnify zones use a live video feed (MediaProjection) instead of periodic screenshots
     * (default on). Live video is smooth (30-60fps) but needs a one-time "Start recording?" consent
     * each session and shows the system recording indicator. When off (or consent declined), zones
     * fall back to the continuous screenshot mode (~2fps).
     */
    fun isLiveVideoEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_LIVE_VIDEO, true)

    fun setLiveVideoEnabled(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_LIVE_VIDEO, enabled).apply()
    }
}
