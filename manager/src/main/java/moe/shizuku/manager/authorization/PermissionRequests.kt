package moe.shizuku.manager.authorization

import android.os.Bundle
import android.os.SystemClock
import rikka.shizuku.server.ServerConstants
import java.util.UUID

/** One-time handoff from the authenticated server Binder call to the permission UI. */
internal object PermissionRequests {
    private const val REQUEST_LIFETIME_MS = 60_000L
    private const val MAX_PENDING_REQUESTS = 64

    private data class PendingRequest(val request: Bundle, val expiresAt: Long)
    private val pending = mutableMapOf<String, PendingRequest>()

    @Synchronized
    fun register(request: Bundle): Bundle? {
        if (request.getInt("uid", -1) < 0 ||
            request.getInt("pid", -1) <= 0 ||
            !request.containsKey("requestCode") ||
            request.getString("packageName").isNullOrBlank()
        ) return null

        val now = SystemClock.elapsedRealtime()
        pending.values.removeAll { it.expiresAt <= now }
        if (pending.size >= MAX_PENDING_REQUESTS) return null

        val token = UUID.randomUUID().toString()
        pending[token] = PendingRequest(Bundle(request), now + REQUEST_LIFETIME_MS)
        return Bundle().apply { putString(ServerConstants.EXTRA_PERMISSION_REQUEST_TOKEN, token) }
    }

    @Synchronized
    fun consume(token: String?): Bundle? {
        if (token == null) return null
        val entry = pending.remove(token) ?: return null
        return entry.request.takeIf { entry.expiresAt > SystemClock.elapsedRealtime() }
    }
}
