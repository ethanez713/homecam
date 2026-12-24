package com.homecam.app.alerts

import android.content.Context

/** Alerts are off by default and stay off until the user turns them on (§2.9). */
object AlertPreferences {

    private const val PREFS = "homecam.alerts"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_HEALTH = "health"
    private const val KEY_SIGNING_CAMERAS = "signing_cameras"

    fun enabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ENABLED, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_ENABLED, enabled).apply()
    }

    fun health(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_HEALTH, true)

    fun setHealth(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HEALTH, enabled).apply()
    }

    /**
     * Whether a signed alert from this camera has ever arrived, after which an unsigned one is
     * refused. Kept here rather than as a database column so that adding it does not stop the
     * camera phone, which shares the schema, from going back to an earlier build.
     */
    fun cameraSigns(context: Context, fingerprint: String): Boolean = fingerprint in signingCameras(context)

    @Synchronized
    fun setCameraSigns(context: Context, fingerprint: String, signs: Boolean) {
        val before = signingCameras(context)
        val after = if (signs) before + fingerprint else before - fingerprint
        if (after == before) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putStringSet(KEY_SIGNING_CAMERAS, after).apply()
    }

    private fun signingCameras(context: Context): Set<String> =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getStringSet(KEY_SIGNING_CAMERAS, emptySet()).orEmpty().toSet()
}
