package com.smartcast.tvreceiver

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

class SmartCastApp : Application() {

    lateinit var prefs: SharedPreferences
        private set

    override fun onCreate() {
        super.onCreate()
        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (prefs.getString(KEY_DEVICE_UUID, null).isNullOrBlank()) {
            prefs.edit().putString(KEY_DEVICE_UUID, UUID.randomUUID().toString()).apply()
        }
    }

    fun getDeviceName(): String {
        val defaultName = getString(R.string.default_device_name)
        return prefs.getString(KEY_DEVICE_NAME, defaultName)?.takeIf { it.isNotBlank() } ?: defaultName
    }

    fun setDeviceName(name: String) {
        prefs.edit().putString(KEY_DEVICE_NAME, name.trim()).apply()
    }

    fun getDeviceUuid(): String {
        return prefs.getString(KEY_DEVICE_UUID, null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString(KEY_DEVICE_UUID, it).apply()
        }
    }

    companion object {
        private const val PREFS_NAME = "smartcast_tv_prefs"
        private const val KEY_DEVICE_NAME = "device_name"
        private const val KEY_DEVICE_UUID = "device_uuid"
    }
}
