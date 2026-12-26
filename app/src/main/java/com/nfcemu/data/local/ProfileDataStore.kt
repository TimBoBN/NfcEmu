package com.nfcemu.data.local

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import com.nfcemu.data.Profile
import com.nfcemu.di.ProfileStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persists the full profile library + which one is active in a single Preferences
 * DataStore entry (JSON-encoded list). Profile counts are small (user-authored
 * emulation profiles, not a bulk dataset), so one JSON blob per key is simpler than a
 * Proto DataStore schema while still giving us Flow-based, non-blocking reads.
 */
@Singleton
class ProfileDataStore @Inject constructor(
    @ProfileStore private val dataStore: DataStore<Preferences>,
) {
    private val json = Json { ignoreUnknownKeys = true }

    private val profilesKey = stringPreferencesKey("profiles_json")
    private val activeProfileIdKey = stringPreferencesKey("active_profile_id")

    val profiles: Flow<List<Profile>> = dataStore.data
        .map(::decodeProfiles)
        .catch { emit(emptyList()) }

    val activeProfileId: Flow<String?> = dataStore.data
        .map { prefs -> prefs[activeProfileIdKey] }
        .catch { emit(null) }

    /**
     * Atomic read-modify-write of the profile list and the active id. Everything happens
     * inside a single [edit], which DataStore serializes, so two callers (say the widget
     * and the UI) can't both read the same snapshot and have the second write silently
     * drop the first one's change. Returns the state that was written.
     */
    suspend fun update(transform: (ProfileState) -> ProfileState): ProfileState {
        lateinit var written: ProfileState
        dataStore.edit { prefs ->
            val before = ProfileState(decodeProfiles(prefs), prefs[activeProfileIdKey])
            val after = transform(before)
            if (after.profiles != before.profiles) {
                prefs[profilesKey] = json.encodeToString(after.profiles)
            }
            if (after.activeProfileId != before.activeProfileId) writeActiveId(prefs, after.activeProfileId)
            written = after
        }
        return written
    }

    private fun decodeProfiles(prefs: Preferences): List<Profile> {
        val raw = prefs[profilesKey] ?: return emptyList()
        return runCatching { json.decodeFromString<List<Profile>>(raw) }.getOrElse { emptyList() }
    }

    private fun writeActiveId(prefs: MutablePreferences, id: String?) {
        if (id == null) prefs.remove(activeProfileIdKey) else prefs[activeProfileIdKey] = id
    }
}

/** Snapshot of everything [ProfileDataStore] persists, as seen inside one [ProfileDataStore.update]. */
data class ProfileState(
    val profiles: List<Profile>,
    val activeProfileId: String?,
)
