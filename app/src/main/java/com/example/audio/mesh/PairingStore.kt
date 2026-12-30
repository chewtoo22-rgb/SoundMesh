package com.example.audio.mesh

import android.content.Context

/**
 * Stores pairing codes in app-private SharedPreferences ("soundmesh_pairing").
 * The file is excluded from cloud backup and device transfer (res/xml backup rules),
 * so a code never leaves the phone. The master code and the code a speaker joined
 * with are kept separately because a phone can switch roles.
 *
 * Derived keys are cached in memory only; PBKDF2 runs once per code per process.
 */
class PairingStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private var cachedCode: String? = null
    private var cachedKey: ByteArray? = null

    /** The master's code, created on first use. */
    @Synchronized fun masterCode(): String {
        prefs.getString(KEY_MASTER, null)?.let(PairingCode::normalize)?.let { return it }
        return regenerateMasterCode()
    }

    @Synchronized fun regenerateMasterCode(): String {
        val code = PairingCode.generate()
        prefs.edit().putString(KEY_MASTER, code).apply()
        return code
    }

    /** The code this phone joined a master with as a speaker, or null if never paired. */
    @Synchronized fun speakerCode(): String? = prefs.getString(KEY_SPEAKER, null)?.let(PairingCode::normalize)

    /** Saves a typed code. Returns the normalized code, or null if it is not valid. */
    @Synchronized fun setSpeakerCode(input: String): String? {
        val code = PairingCode.normalize(input) ?: return null
        prefs.edit().putString(KEY_SPEAKER, code).apply()
        return code
    }

    /**
     * This install's sender id, created once. Receivers lock onto it, so it stays the
     * same across app restarts: a restarted master is accepted again at once.
     */
    @Synchronized fun senderId(): Long {
        if (prefs.contains(KEY_SENDER_ID)) return prefs.getLong(KEY_SENDER_ID, 0L)
        val id = MeshAuth.newSenderId()
        prefs.edit().putLong(KEY_SENDER_ID, id).apply()
        return id
    }

    @Synchronized fun authFor(code: String): MeshAuth {
        val key = if (code == cachedCode) cachedKey!! else PairingCode.deriveKey(code).also {
            cachedCode = code
            cachedKey = it
        }
        // One sender id and one counter for every MeshAuth in the process, so two
        // instances (old and new code, or both roles) can never emit the same counter.
        return MeshAuth(key, senderId(), sharedCounter)
    }

    companion object {
        const val PREFS_NAME = "soundmesh_pairing"
        private const val KEY_MASTER = "master_code"
        private const val KEY_SPEAKER = "speaker_code"
        private const val KEY_SENDER_ID = "sender_id"

        private val sharedCounter = AuthCounter()
    }
}
