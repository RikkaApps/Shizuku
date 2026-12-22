package moe.shizuku.manager.model

import moe.shizuku.manager.starter.StartToken

import rikka.shizuku.Shizuku

data class ServiceStatus(
        val uid: Int = -1,
        val apiVersion: Int = -1,
        val patchVersion: Int = -1,
        val seContext: String? = null,
        val permission: Boolean = false,
        /** Whether the server is the one this app started, as far as it can tell. */
        val verification: StartToken.Verification = StartToken.Verification.NOT_STARTED_HERE
) {
    val isRunning: Boolean
        get() = uid != -1 && Shizuku.pingBinder()
}