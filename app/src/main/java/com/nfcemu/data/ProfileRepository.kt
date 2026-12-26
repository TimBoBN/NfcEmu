package com.nfcemu.data

import com.nfcemu.data.activity.RecentActivityRepository
import com.nfcemu.data.local.ProfileDataStore
import com.nfcemu.data.local.ProfileState
import com.nfcemu.di.ApplicationScope
import com.nfcemu.domain.ActiveNdefSource
import com.nfcemu.ndefengine.AarConfig
import com.nfcemu.ndefengine.NdefMessageFactory
import com.nfcemu.ndefengine.NdefPayload
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Single source of truth for the profile library and which profile is active.
 * Implements [ActiveNdefSource] itself: the HCE service only ever reads
 * [currentNdefBytes], which is recomputed from [ProfileDataStore] and pushed through
 * automatically whenever the *active* profile's content changes - editing some other,
 * inactive profile updates [profiles] but leaves the cached NDEF bytes untouched
 * (see [distinctUntilChanged] below), so there's no needless re-encoding on the
 * service's behalf.
 *
 * Injecting this class anywhere (the [com.nfcemu.NfcEmuApplication] on process start)
 * is what starts the underlying DataStore collection - see the class kdoc on
 * [com.nfcemu.NfcEmuApplication] for why that eager instantiation matters.
 *
 * Every mutator below goes through [ProfileDataStore.update], i.e. reads and writes the
 * list (and the active id) inside one DataStore transaction - never via the [profiles]
 * StateFlow exposed for UI observation, and never as a separate read followed by a
 * separate write. The widget, the QS tile, a shortcut and the UI can all mutate at the
 * same time, and a read-then-write would let one of them overwrite the other's change
 * with a stale snapshot.
 */
@Singleton
class ProfileRepository @Inject constructor(
    private val dataStore: ProfileDataStore,
    private val recentActivityRepository: RecentActivityRepository,
    @ApplicationScope private val scope: CoroutineScope,
) : ActiveNdefSource {

    val profiles: StateFlow<List<Profile>> = dataStore.profiles
        .stateIn(scope, SharingStarted.Eagerly, emptyList())

    val activeProfileId: StateFlow<String?> = dataStore.activeProfileId
        .stateIn(scope, SharingStarted.Eagerly, null)

    private val _currentNdefBytes = MutableStateFlow(ByteArray(0))
    override val currentNdefBytes: StateFlow<ByteArray> = _currentNdefBytes.asStateFlow()

    init {
        combine(profiles, activeProfileId) { list, activeId -> list.find { it.id == activeId } }
            .distinctUntilChanged()
            .onEach { activeProfile ->
                _currentNdefBytes.value = activeProfile?.let(::encode) ?: ByteArray(0)
            }
            .launchIn(scope)
    }

    private fun encode(profile: Profile): ByteArray =
        NdefMessageFactory.build(profile.fields, profile.aarPackageName?.let { AarConfig(it) })

    private suspend fun updateProfiles(transform: (List<Profile>) -> List<Profile>) {
        dataStore.update { it.copy(profiles = transform(it.profiles)) }
    }

    suspend fun createProfile(profile: Profile) {
        updateProfiles { it + profile }
    }

    suspend fun updateProfile(profile: Profile) {
        updateProfiles { list -> list.map { if (it.id == profile.id) profile else it } }
    }

    suspend fun deleteProfile(id: String) {
        dataStore.update { state ->
            ProfileState(
                profiles = state.profiles.filterNot { it.id == id },
                activeProfileId = state.activeProfileId.takeUnless { it == id },
            )
        }
    }

    suspend fun duplicateProfile(id: String): Profile? {
        var copy: Profile? = null
        updateProfiles { list ->
            val original = list.find { it.id == id } ?: return@updateProfiles list
            val created = original.copy(
                id = UUID.randomUUID().toString(),
                name = "${original.name} (Copy)",
                pinned = false,
                createdAt = System.currentTimeMillis(),
                lastUsedAt = null,
            )
            copy = created
            list + created
        }
        return copy
    }

    suspend fun setActive(id: String) {
        var target: Profile? = null
        dataStore.update { state -> activate(state, id).also { target = it.profiles.find { p -> p.id == id } } }
        target?.let { recentActivityRepository.record(it.name, it.fields.typeLabel()) }
    }

    /** Marks [id] active and bumps its lastUsedAt; leaves [state] untouched if there's no such profile. */
    private fun activate(state: ProfileState, id: String): ProfileState {
        if (state.profiles.none { it.id == id }) return state
        val now = System.currentTimeMillis()
        return ProfileState(
            profiles = state.profiles.map { if (it.id == id) it.copy(lastUsedAt = now) else it },
            activeProfileId = id,
        )
    }

    /** Deactivates whichever profile is currently active - the card then emulates nothing. */
    suspend fun clearActive() {
        dataStore.update { it.copy(activeProfileId = null) }
    }

    suspend fun togglePinned(id: String) {
        updateProfiles { list -> list.map { if (it.id == id) it.copy(pinned = !it.pinned) else it } }
    }

    /** Appends a profile to the end of Home's quick-select carousel. No-op if already in it. */
    suspend fun addToQuickSelect(id: String) {
        updateProfiles { list ->
            if (list.find { it.id == id }?.quickSelectOrder != null) return@updateProfiles list
            val nextOrder = (list.mapNotNull { it.quickSelectOrder }.maxOrNull() ?: -1) + 1
            list.map { if (it.id == id) it.copy(quickSelectOrder = nextOrder) else it }
        }
    }

    /** Removes a profile from Home's quick-select carousel. */
    suspend fun removeFromQuickSelect(id: String) {
        updateProfiles { list -> list.map { if (it.id == id) it.copy(quickSelectOrder = null) else it } }
    }

    /** Replaces the full quick-select order - [orderedIds] must be exactly the currently-selected ids, reordered. */
    suspend fun reorderQuickSelect(orderedIds: List<String>) {
        val orderById = orderedIds.withIndex().associate { (index, id) -> id to index }
        updateProfiles { list -> list.map { it.copy(quickSelectOrder = orderById[it.id]) } }
    }

    /**
     * Adds an imported profile to the library and returns it with its final id.
     * Never sets it active - the user must do that explicitly.
     */
    suspend fun importProfile(profile: Profile): Profile {
        val stored = profile.copy(id = UUID.randomUUID().toString(), pinned = false)
        updateProfiles { it + stored }
        return stored
    }

    /**
     * Activates arbitrary content shared into the app (e.g. via the Android share sheet)
     * without the user creating a profile first. Upserts the reserved [Profile.SHARED_ID] row
     * and activates it in the same transaction, with the same lastUsedAt/"recently sent"
     * handling as [setActive]. Ephemeral by default - [discardShared] removes the row again
     * unless [saveSharedAsProfile] promotes it first.
     */
    suspend fun activateShared(fields: NdefPayload, displayName: String) {
        val row = Profile(id = Profile.SHARED_ID, name = displayName, fields = fields)
        dataStore.update { state ->
            val upserted = if (state.profiles.any { it.id == Profile.SHARED_ID }) {
                state.profiles.map { if (it.id == Profile.SHARED_ID) row else it }
            } else {
                state.profiles + row
            }
            activate(state.copy(profiles = upserted), Profile.SHARED_ID)
        }
        recentActivityRepository.record(row.name, row.fields.typeLabel())
    }

    /** Deactivates and discards the ephemeral shared-content row - the default outcome of closing Transmit. */
    suspend fun discardShared() {
        dataStore.update { state ->
            ProfileState(profiles = state.profiles.filterNot { it.id == Profile.SHARED_ID }, activeProfileId = null)
        }
    }

    /** Promotes the ephemeral shared-content row to a real, permanent profile under a fresh id. */
    suspend fun saveSharedAsProfile(name: String): Profile? {
        var saved: Profile? = null
        dataStore.update { state ->
            val shared = state.profiles.find { it.id == Profile.SHARED_ID } ?: return@update state
            val promoted = shared.copy(id = UUID.randomUUID().toString(), name = name.trim())
            saved = promoted
            ProfileState(
                profiles = state.profiles.filterNot { it.id == Profile.SHARED_ID } + promoted,
                activeProfileId = promoted.id,
            )
        }
        return saved
    }

    /**
     * Upserts the single reserved "My Profile" row ([Profile.MY_PROFILE_ID]). It's a real
     * [Profile] persisted alongside normal ones - so [setActive]/HCE emulation need no
     * special-casing - but is filtered out of every user-facing profile list (see
     * [com.nfcemu.ui.home.HomeViewModel]/[com.nfcemu.ui.profilelist.ProfileListViewModel]).
     */
    suspend fun saveMyProfile(vcard: NdefPayload.VCard) {
        updateProfiles { list ->
            val existing = list.find { it.id == Profile.MY_PROFILE_ID }
            val row = Profile(
                id = Profile.MY_PROFILE_ID,
                name = vcard.name?.takeIf { it.isNotBlank() } ?: "My Profile",
                fields = vcard,
                pinned = false,
                createdAt = existing?.createdAt ?: System.currentTimeMillis(),
                lastUsedAt = existing?.lastUsedAt,
            )
            if (existing != null) list.map { if (it.id == Profile.MY_PROFILE_ID) row else it } else list + row
        }
    }
}
