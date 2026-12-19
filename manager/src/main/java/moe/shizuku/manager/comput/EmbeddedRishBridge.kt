package moe.shizuku.manager.comput

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.system.Os
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuApiConstants
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.FileDescriptor
import java.util.UUID

/**
 * A private, per-Termux-session endpoint for the bundled native rish client.
 * The app already owns the authorized Shevery Binder: do not run app_process
 * inside PRoot or request it again through an exported Activity.
 */
internal class EmbeddedRishBridge(scope: CoroutineScope) : AutoCloseable {
    val name = "shevery-comput-${UUID.randomUUID()}"
    private val listener = LocalServerSocket(name)
    private val lock = Any()
    private var closed = false
    private var active: LocalSocket? = null

    init {
        scope.launch(Dispatchers.IO) {
            while (true) {
                val socket = try {
                    listener.accept()
                } catch (e: Exception) {
                    synchronized(lock) {
                        if (!closed) Log.e(TAG, "Cannot accept rish client", e)
                    }
                    break
                }
                val accepted = synchronized(lock) {
                    if (closed) false else { active = socket; true }
                }
                if (!accepted) {
                    socket.close()
                    break
                }
                try {
                    socket.use {
                        // Only a process with Shevery's real application UID can use this bridge.
                        if (socket.peerCredentials.uid != Process.myUid()) {
                            Log.w(TAG, "Rejected rish client from another UID")
                        } else {
                            // RishService associates remote hosts with Binder calling PID.
                            hostLock.withLock { serve(socket) }
                        }
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Rish client disconnected", e)
                } finally {
                    synchronized(lock) { if (active === socket) active = null }
                }
            }
        }
    }

    private fun serve(socket: LocalSocket) {
        val input = DataInputStream(socket.inputStream)
        val output = DataOutputStream(socket.outputStream)
        var fds: Array<FileDescriptor>? = null
        var binder: IBinder? = null
        var creationAttempted = false
        var collected = false
        try {
            socket.soTimeout = 15_000
            val tty = input.readUnsignedByte()
            fds = socket.ancillaryFileDescriptors
            require(EmbeddedRish.isTtyMaskValid(tty))
            val received = requireNotNull(fds)
            require(received.size == 3)
            val argc = input.readInt()
            require(argc in 0..128)
            var total = 0
            val args = Array(argc) {
                val length = input.readInt()
                require(length in 0..65536 && total + length <= 131072)
                total += length
                ByteArray(length).also(input::readFully).toString(Charsets.UTF_8).also {
                    require('\u0000' !in it)
                }
            }
            val remote = checkNotNull(Shizuku.getBinder()) { "Start Shevery via ADB first." }
            check(remote.pingBinder() && EmbeddedRish.isShellUid(Shizuku.getUid()) &&
                Shizuku.getBinder() === remote) { "Shevery must be running via ADB (UID 2000)." }
            check(Shizuku.getVersion() >= 12) { "Shevery server is too old for rish." }
            check(blockedBinder !== remote) { "Previous rish did not stop. Restart Shevery." }
            binder = remote
            creationAttempted = true
            transact(remote, CREATE_HOST, {
                writeByte(tty.toByte())
                writeFileDescriptor(received[0])
                writeFileDescriptor(received[1])
                if (tty and 4 == 0) writeFileDescriptor(received[2])
                writeStringArray(args)
                // Never carry private Termux environment or working directory to UID 2000.
                writeStringArray(arrayOf("RISH_PRESERVE_ENV=0"))
                writeString("/")
            }) { Unit }
            received.forEach { runCatching { Os.close(it) } }
            fds = null
            Log.i(TAG, "Connected Termux rish to UID 2000")
            status(output, 0)
            socket.soTimeout = 0
            while (true) {
                when (input.readUnsignedByte()) {
                    FINISH -> {
                        val code = collect(remote)
                        collected = true
                        status(output, code, if (code < 0) "Remote exit status unavailable." else "")
                        Log.i(TAG, "Rish exited with code $code")
                        return
                    }
                    RESIZE -> {
                        val values = IntArray(4) { input.readInt().also { value ->
                            require(value in 0..65535)
                        } }
                        transact(remote, SET_WINDOW_SIZE, {
                            writeLong(EmbeddedRish.packWindowSize(values))
                        }) { Unit }
                    }
                    else -> error("Invalid rish control message")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Embedded rish failed", e)
            runCatching { status(output, 1, e.message?.take(512) ?: "Connection failed.") }
        } finally {
            fds?.forEach { runCatching { Os.close(it) } }
            if (creationAttempted && !collected && binder != null) {
                val remote = binder
                // The native client's closed output pipes make the server terminate its host.
                // Do not accept a replacement host until the previous exit has been collected.
                runCatching { collect(remote) }.onFailure { blockedBinder = remote }
            }
        }
    }

    private fun collect(binder: IBinder): Int {
        val code = transact(binder, GET_EXIT_CODE, {}) { readInt() }
        if (code < 0) {
            blockedBinder = binder
        }
        return code
    }

    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            runCatching { active?.close() }
            runCatching { listener.close() }
        }
    }

    private fun status(output: DataOutputStream, code: Int, message: String = "") {
        val bytes = message.toByteArray(Charsets.UTF_8)
        output.writeInt(code)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    private inline fun <T> transact(
        binder: IBinder, code: Int, write: Parcel.() -> Unit, read: Parcel.() -> T
    ): T {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(ShizukuApiConstants.BINDER_DESCRIPTOR)
            data.write()
            check(binder.transact(code, data, reply, 0)) { "Rish transaction unsupported." }
            reply.readException()
            return reply.read()
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    companion object {
        private const val TAG = "ComputRish"
        // RishConfig in Shevery-API: base 30000, createHost/resize/getExitCode.
        private const val CREATE_HOST = 30000
        private const val SET_WINDOW_SIZE = 30001
        private const val GET_EXIT_CODE = 30002
        private const val FINISH = 0
        private const val RESIZE = 1
        private val hostLock = Mutex()
        private var blockedBinder: IBinder? = null

    }
}
