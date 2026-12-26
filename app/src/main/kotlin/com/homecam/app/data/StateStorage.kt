package com.homecam.app.data

import android.content.Context
import android.os.UserManager
import com.homecam.app.Role
import com.homecam.app.RoleStore
import com.homecam.core.storage.FileRelocation

/** Whether the phone has been unlocked since it booted. Until then Android keeps ordinary app storage sealed. */
fun Context.unlockedSinceBoot(): Boolean = getSystemService(UserManager::class.java).isUserUnlocked

/**
 * Where this phone's state lives. A camera keeps it in device-protected storage, which is
 * readable before the first unlock, so a camera that lost power records again with its
 * masks and its allowlist in place. That gives a thief holding the locked phone the same
 * reading, so a viewer's state stays in ordinary storage (`DECISIONS.md` D23).
 */
object StateStorage {

    private const val PREFS = "homecam.storage"
    private const val KEY_OPEN = "camera_state_open"
    private val MOVED_PREFS = listOf("siren", "lens", "capture", "tailnet").map { "shared_prefs/homecam.$it.xml" }

    /** Before the first unlock only a camera whose state has been moved can run. */
    fun canStart(context: Context): Boolean =
        context.unlockedSinceBoot() || (isOpen(context) && RoleStore(context).role == Role.CAMERA)

    /** The context to open the state with. Moves the state first when the phone's role has changed sides. */
    fun open(app: Context): Context {
        val deviceProtected = app.createDeviceProtectedStorageContext()
        val open = isOpen(app)
        if (!app.unlockedSinceBoot()) {
            check(open) { "the camera's state is still sealed" }
            return deviceProtected
        }
        val wantOpen = when (RoleStore(app).role) {
            Role.CAMERA -> true
            Role.VIEWER -> false
            null -> open
        }
        val move = if (wantOpen) relocation(app, deviceProtected) else relocation(deviceProtected, app)
        if (wantOpen != open) {
            move.copy()
            check(prefs(app).edit().putBoolean(KEY_OPEN, wantOpen).commit()) { "could not record where the state is" }
        }
        move.removeOriginals()
        return if (wantOpen) deviceProtected else app
    }

    private fun relocation(from: Context, to: Context) = FileRelocation(from.dataDir, to.dataDir, ::isCameraState)

    private fun isCameraState(path: String) = path.startsWith("databases/homecam.db") ||
        path == "files/settings.pb" || path == "files/audit-head.bin" ||
        path.startsWith("files/diagnostics/camera") || path in MOVED_PREFS

    private fun isOpen(context: Context) = prefs(context).getBoolean(KEY_OPEN, false)

    private fun prefs(context: Context) =
        context.createDeviceProtectedStorageContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
