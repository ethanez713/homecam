package com.homecam.app.unlock

import android.content.Context
import com.homecam.core.unlock.DoorLock
import com.homecam.core.unlock.DoorLockFactory
import java.util.ServiceLoader

object DoorLockProvider {

    private val loaded: DoorLockFactory<Context>? by lazy { load() }

    @Volatile private var lock: DoorLock? = null

    fun factory(): DoorLockFactory<Context>? = loaded

    val isConnected: Boolean get() = lock != null

    @Synchronized
    fun connect(context: Context): Boolean {
        if (lock != null) return true
        val factory = factory() ?: return false
        return try {
            lock = factory.create(context.applicationContext)
            true
        } catch (_: Exception) {
            false
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun load(): DoorLockFactory<Context>? = try {
        ServiceLoader.load(
            DoorLockFactory::class.java,
            DoorLockFactory::class.java.classLoader,
        ).firstOrNull() as? DoorLockFactory<Context>
    } catch (_: Throwable) {
        null
    }
}
