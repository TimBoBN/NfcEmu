package com.nfcemu.shortcuts

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.MessageDigest
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Random per-install secret that [ProfileShortcutUpdater] puts into every launcher
 * shortcut intent. [com.nfcemu.ui.MainActivity] is exported (launcher + share sheet), so
 * without this any installed app could fire an `ACTION_VIEW` with a profile id at it and
 * switch the emulated card behind the user's back - including the fixed, guessable ids
 * in [com.nfcemu.data.Profile.RESERVED_IDS]. Only intents we built ourselves carry the
 * token, so only those get to activate anything.
 *
 * Stored in plain app-private SharedPreferences: it only has to be unknown to other apps,
 * not to the device owner. Excluded from cloud backup like everything else (see
 * `backup_rules.xml`); if it ever goes missing, a new one is generated and the next
 * [ProfileShortcutUpdater] run republishes the shortcuts with it.
 */
@Singleton
class ShortcutToken @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    val value: String by lazy {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.getString(KEY_TOKEN, null) ?: generate().also { prefs.edit().putString(KEY_TOKEN, it).apply() }
    }

    companion object {
        private const val PREFS_NAME = "shortcuts"
        private const val KEY_TOKEN = "activation_token"

        /** Constant-time compare, so the token can't be guessed byte by byte via timing. */
        fun matches(expected: String, candidate: String?): Boolean =
            candidate != null && MessageDigest.isEqual(expected.toByteArray(), candidate.toByteArray())

        private fun generate(): String {
            val bytes = ByteArray(32)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(it) }
        }
    }
}
