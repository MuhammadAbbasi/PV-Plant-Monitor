// security-crypto is deprecated upstream but still the plan's choice for credential storage.
@file:Suppress("DEPRECATION")

package com.example.pvmonitor.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import okhttp3.Credentials

private const val PREFS = "session"
const val DEFAULT_BASE_URL = "https://example.com"

/** Trims, drops trailing slashes and adds https:// when no scheme was typed. */
internal fun normalizeBaseUrl(input: String): String {
    val url = input.trim().trimEnd('/')
    return when {
        url.isEmpty() -> DEFAULT_BASE_URL
        "://" in url -> url
        else -> "https://$url"
    }
}

internal fun basicAuth(user: String, pass: String): String =
    Credentials.basic(user, pass, Charsets.UTF_8) // the server decodes UTF-8

/**
 * Server address and credentials, encrypted at rest. A store that cannot be opened is deleted, except with
 * [mayReset] false: then this throws and the credentials stay.
 */
class Session(context: Context, mayReset: Boolean = true) {
    private val prefs: SharedPreferences = context.applicationContext.let { app ->
        try {
            open(app)
        } catch (_: Exception) {
            Thread.sleep(300) // the keystore can fail for a moment
            try {
                open(app)
            } catch (e: Exception) {
                if (!mayReset) throw e
                // Keystore key lost or file corrupt: start signed out instead of crashing on every launch.
                app.deleteSharedPreferences(PREFS)
                open(app)
            }
        }
    }

    private fun open(context: Context) = EncryptedSharedPreferences.create(
        context,
        PREFS,
        MasterKey.Builder(context).setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build(),
        EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
        EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
    )

    var baseUrl: String
        get() = prefs.getString("base_url", null) ?: DEFAULT_BASE_URL
        set(value) = prefs.edit().putString("base_url", normalizeBaseUrl(value)).apply()

    val isLoggedIn: Boolean
        get() = basicHeader() != null

    fun save(user: String, pass: String) =
        prefs.edit().putString("user", user).putString("pass", pass).apply()

    /** Forgets the credentials; the server address is kept. */
    fun clear() = prefs.edit().remove("user").remove("pass").apply()

    /** FCM token registered with the server, so log out can remove it. */
    var pushToken: String?
        get() = prefs.getString("push_token", null)
        set(value) = prefs.edit().putString("push_token", value).apply()

    /** The notification permission is asked only once per install. */
    var askedNotifications: Boolean
        get() = prefs.getBoolean("asked_notifications", false)
        set(value) = prefs.edit().putBoolean("asked_notifications", value).apply()

    /** Debug builds only (More screen): makes the next request fail with 401. */
    fun corruptPassword() = prefs.edit().putString("pass", "corrupted-for-test").apply()

    fun basicHeader(): String? {
        val user = prefs.getString("user", null) ?: return null
        val pass = prefs.getString("pass", null) ?: return null
        return basicAuth(user, pass)
    }
}
