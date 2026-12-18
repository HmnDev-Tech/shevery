package moe.shizuku.manager.comput

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import kotlinx.coroutines.CompletableDeferred
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

private val pending = ConcurrentHashMap<String, CompletableDeferred<Bundle>>()

// Only Termux receives the one-shot capability. The component and request URI
// are fixed; the mutable extras carry Termux's result, never another command.
class TermuxResultReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.data?.lastPathSegment ?: return
        val reply = pending.remove(id) ?: return
        try {
            reply.complete(checkNotNull(intent.getBundleExtra("result")) { "Missing Termux result." })
        } catch (error: Exception) {
            reply.completeExceptionally(error)
        }
    }
}

internal suspend fun runTermux(context: Context, command: String): String {
    val id = UUID.randomUUID().toString()
    val result = CompletableDeferred<Bundle>()
    val callback = PendingIntent.getBroadcast(
        context, 0,
        Intent(context, TermuxResultReceiver::class.java).setData(Uri.parse("comput://result/$id")),
        PendingIntent.FLAG_ONE_SHOT or
            (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
    )
    pending[id] = result
    try {
        val request = Intent("com.termux.RUN_COMMAND")
            .setClassName("com.termux", "com.termux.app.RunCommandService")
            .putExtra("com.termux.RUN_COMMAND_PATH", "/data/data/com.termux/files/usr/bin/bash")
            .putExtra("com.termux.RUN_COMMAND_ARGUMENTS", arrayOf("-lc", command))
            .putExtra("com.termux.RUN_COMMAND_WORKDIR", "/data/data/com.termux/files/home")
            .putExtra("com.termux.RUN_COMMAND_BACKGROUND", true)
            .putExtra("com.termux.RUN_COMMAND_PENDING_INTENT", callback)
        checkNotNull(context.startService(request)) { "Install and initialize Termux first." }
        val reply = result.await()
        val error = reply.getString("errmsg")
        if (!error.isNullOrBlank()) return error.takeLast(OUTPUT_LIMIT)
        check(reply.containsKey("exitCode")) { "Termux error ${reply.getInt("err")}" }
        return formatResult(reply.getString("stdout"), reply.getString("stderr"), reply.getInt("exitCode"))
    } finally {
        pending.remove(id)
        callback.cancel()
    }
}
