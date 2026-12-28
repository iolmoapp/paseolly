package com.paseolly.app.config

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

data class PaseollySettings(
    val daemonEnabled: Boolean = true,
    val hostName: String = PaseollySettingsStore.DEFAULT_HOST_NAME,
    val password: String = "",
    val relayEnabled: Boolean = false,
    val startOnBoot: Boolean = true,
    val autostartConfigured: Boolean = false,
)

/**
 * Local encrypted preferences store (Android Keystore AES256-GCM).
 * Password defaults to empty (no authentication required on 127.0.0.1:6767).
 */
class PaseollySettingsStore(private val context: Context) {
    private val plainPrefs: SharedPreferences =
        context.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    private val securePrefs: SharedPreferences by lazy {
        runCatching {
            val masterKey = MasterKey.Builder(context)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()
            EncryptedSharedPreferences.create(
                context,
                SECURE_PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
            )
        }.getOrElse { err ->
            Log.w(TAG, "EncryptedSharedPreferences fallback: ${err.message}")
            context.getSharedPreferences("${SECURE_PREFS_NAME}_fallback", Context.MODE_PRIVATE)
        }
    }

    fun load(): PaseollySettings = PaseollySettings(
        daemonEnabled = plainPrefs.getBoolean(KEY_DAEMON_ENABLED, true),
        hostName = plainPrefs.getString(KEY_HOST_NAME, DEFAULT_HOST_NAME).orEmpty().trim().ifBlank { DEFAULT_HOST_NAME },
        password = getPassword(),
        relayEnabled = plainPrefs.getBoolean(KEY_RELAY_ENABLED, false),
        startOnBoot = plainPrefs.getBoolean(KEY_START_ON_BOOT, true),
        autostartConfigured = plainPrefs.getBoolean(KEY_AUTOSTART_CONFIGURED, false),
    )

    fun setDaemonEnabled(enabled: Boolean) {
        plainPrefs.edit().putBoolean(KEY_DAEMON_ENABLED, enabled).apply()
    }

    fun setHostName(name: String) {
        val clean = name.trim().ifBlank { DEFAULT_HOST_NAME }
        plainPrefs.edit().putString(KEY_HOST_NAME, clean).apply()
    }

    fun getPassword(): String = securePrefs.getString(KEY_PASSWORD, "").orEmpty()

    fun setPassword(password: String) {
        val clean = password.trim()
        val edit = securePrefs.edit().remove(KEY_PASSWORD_HASH)
        if (clean.isEmpty()) {
            edit.remove(KEY_PASSWORD)
        } else {
            edit.putString(KEY_PASSWORD, clean)
        }
        edit.apply()
    }

    fun getPasswordHash(): String = securePrefs.getString(KEY_PASSWORD_HASH, "").orEmpty()

    fun savePasswordHash(hash: String) {
        if (hash.isBlank()) {
            securePrefs.edit().remove(KEY_PASSWORD_HASH).apply()
        } else {
            securePrefs.edit().putString(KEY_PASSWORD_HASH, hash).apply()
        }
    }

    fun setRelayEnabled(enabled: Boolean) {
        plainPrefs.edit().putBoolean(KEY_RELAY_ENABLED, enabled).apply()
    }

    fun setStartOnBoot(enabled: Boolean) {
        plainPrefs.edit().putBoolean(KEY_START_ON_BOOT, enabled).apply()
    }

    fun setAutostartConfigured(configured: Boolean) {
        plainPrefs.edit().putBoolean(KEY_AUTOSTART_CONFIGURED, configured).apply()
    }

    companion object {
        private const val TAG = "PaseollySettingsStore"
        private const val PLAIN_PREFS_NAME = "paseolly_prefs"
        private const val SECURE_PREFS_NAME = "paseolly_secure_prefs"

        const val DEFAULT_HOST_NAME = "Local"

        private const val KEY_DAEMON_ENABLED = "daemon_enabled"
        private const val KEY_HOST_NAME = "host_name"
        private const val KEY_PASSWORD = "daemon_password"
        private const val KEY_PASSWORD_HASH = "daemon_password_hash"
        private const val KEY_RELAY_ENABLED = "relay_enabled"
        private const val KEY_START_ON_BOOT = "start_on_boot"
        private const val KEY_AUTOSTART_CONFIGURED = "autostart_configured"
    }
}
