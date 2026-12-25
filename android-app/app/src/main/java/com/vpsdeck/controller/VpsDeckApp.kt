package com.vpsdeck.controller

import android.app.Application
import android.content.Context
import androidx.room.Room
import com.vpsdeck.controller.core.security.KeystoreCrypto
import com.vpsdeck.controller.data.db.VpsDeckDatabase

class VpsDeckApp : Application() {
    lateinit var database: VpsDeckDatabase
        private set

    override fun onCreate() {
        super.onCreate()
        instance = this
        database = Room.databaseBuilder(
            applicationContext,
            VpsDeckDatabase::class.java,
            "vpsdeck.db"
        ).build()
    }

    fun hasAppPin(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_PIN_HASH, null) != null
    }

    fun isBiometricEnabled(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getBoolean(KEY_BIO_ENABLED, true)
    }

    fun setBiometricEnabled(enabled: Boolean) {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_BIO_ENABLED, enabled)
            .apply()
    }

    fun saveAppPin(pin: String) {
        val (hash, salt) = KeystoreCrypto.hashAppPin(pin)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_PIN_HASH, hash)
            .putString(KEY_PIN_SALT, salt)
            .apply()
    }

    fun verifyAppPin(pin: String): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedHash = prefs.getString(KEY_PIN_HASH, null) ?: return false
        val savedSalt = prefs.getString(KEY_PIN_SALT, null) ?: return false
        val (computed, _) = KeystoreCrypto.hashAppPin(pin, savedSalt)
        return computed == savedHash
    }

    companion object {
        private const val PREFS_NAME = "vpsdeck_security"
        private const val KEY_PIN_HASH = "pin_hash"
        private const val KEY_PIN_SALT = "pin_salt"
        private const val KEY_BIO_ENABLED = "bio_enabled"

        @Volatile
        lateinit var instance: VpsDeckApp
            private set
    }
}
