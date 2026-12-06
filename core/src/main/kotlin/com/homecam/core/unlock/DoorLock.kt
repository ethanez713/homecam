package com.homecam.core.unlock

sealed interface UnlockResult {
    data object Unlocked : UnlockResult

    /** [reason] is the audit suffix after `lock_error:`; see [LockError]. */
    data class Failed(val reason: String) : UnlockResult
}

object LockError {
    const val NOT_FOUND = "not_found"
    const val CONNECT = "connect"
    const val HANDSHAKE = "handshake"
    const val COMMAND = "command"
    const val TIMEOUT = "timeout"
}

interface DoorLock {
    suspend fun unlock(): UnlockResult
}

/**
 * Implemented by a driver module and found through `ServiceLoader`. [C] is the Android
 * `Context`, which `:core` cannot name. [permissions] are the runtime permissions the
 * driver needs before [create] can reach the lock.
 */
interface DoorLockFactory<C> {
    val permissions: List<String>

    fun create(context: C): DoorLock
}
