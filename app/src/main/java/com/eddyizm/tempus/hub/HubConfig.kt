package com.eddyizm.tempus.hub

import android.net.Uri
import com.eddyizm.tempus.App
import com.eddyizm.tempus.util.Preferences

/**
 * Symphony Hub connection settings (Settings > Symphony Hub).
 * When no URL is set, the hub is assumed to run on the Navidrome host at port 8092.
 */
object HubConfig {
    const val KEY_URL = "hub_url"
    const val KEY_TOKEN = "hub_token"
    const val KEY_REPORT_PLAYS = "hub_report_plays"
    const val DEFAULT_PORT = 8092

    private val prefs get() = App.getInstance().preferences

    @JvmStatic
    fun url(): String {
        val saved = prefs.getString(KEY_URL, null)?.trim().orEmpty()
        if (saved.isNotEmpty()) return saved.trimEnd('/')
        return defaultUrl() ?: ""
    }

    @JvmStatic
    fun defaultUrl(): String? {
        val server = Preferences.getServer() ?: return null
        return try {
            val u = Uri.parse(server)
            if (u.host.isNullOrEmpty()) null else "${u.scheme ?: "http"}://${u.host}:$DEFAULT_PORT"
        } catch (e: Exception) {
            null
        }
    }

    @JvmStatic
    fun token(): String = prefs.getString(KEY_TOKEN, null)?.trim().orEmpty()

    @JvmStatic
    fun isConfigured(): Boolean = url().isNotEmpty() && token().isNotEmpty()

    @JvmStatic
    fun reportPlays(): Boolean = prefs.getBoolean(KEY_REPORT_PLAYS, true)
}
