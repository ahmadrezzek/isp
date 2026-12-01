package com.ispmanager.app.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.util.UUID

/** The signed-in account on this phone. Encrypted at rest. The subscriber data never lives here. */
class Session(context: Context) {
    private val prefs: SharedPreferences = EncryptedSharedPreferences.create(
        context,
        "account_prefs",
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
    )

    var token: String?
        get() = prefs.getString("token", null)
        set(v) { prefs.edit().putString("token", v).apply() }

    /** Last licence list received from the server, used while offline within the grace period. */
    var licenceTokens: String?
        get() = prefs.getString("licences", null)
        set(v) { prefs.edit().putString("licences", v).apply() }

    /** The licence server's public key (PEM). Public, so it is cached for offline checks. */
    var publicKeyPem: String?
        get() = prefs.getString("pubkey", null)
        set(v) { prefs.edit().putString("pubkey", v).apply() }

    /** Stable id for this phone, sent at login so the server can count devices. */
    val clientId: String
        get() = prefs.getString("client_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("client_id", it).apply()
        }

    fun clearSession() {
        prefs.edit().remove("token").remove("licences").apply()
    }
}
