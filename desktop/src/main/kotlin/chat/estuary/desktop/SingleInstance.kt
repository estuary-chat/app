package chat.estuary.desktop

import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.channels.FileLock
import java.nio.file.StandardOpenOption
import java.security.SecureRandom

/**
 * One Estuary per data directory: two cores on the same stores would corrupt them. The first
 * process holds a lock on `instance.lock` (the OS drops it when the process ends) and listens on
 * a loopback port; a later one asks it to show its window and quits.
 *
 * The port file sits in the user's private data directory with a random token, so other users
 * of the computer can't poke the running app.
 */
internal object SingleInstance {
    private var lock: FileLock? = null

    /**
     * Takes the data directory for this process and returns true, calling [onActivate] (on a
     * background thread) whenever a later launch asks for the window. False if another Estuary
     * has it: that one was asked to show its window, and this process should quit.
     */
    fun acquire(dataDir: File, onActivate: () -> Unit): Boolean {
        dataDir.mkdirs()
        val channel = FileChannel.open(
            dataDir.resolve("instance.lock").toPath(),
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
        )
        val held = runCatching { channel.tryLock() }.getOrNull()
        val portFile = dataDir.resolve("instance.port")
        if (held == null) {
            channel.close()
            activateRunning(portFile)
            return false
        }
        lock = held
        listen(portFile, onActivate)
        return true
    }

    private fun listen(portFile: File, onActivate: () -> Unit) {
        val server = ServerSocket()
        server.bind(InetSocketAddress(InetAddress.getByName(HOST), 0), 4)
        val token = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val partial = File(portFile.path + ".partial")
        partial.writeText("${server.localPort} $token")
        if (!partial.renameTo(portFile)) {
            portFile.delete()
            partial.renameTo(portFile)
        }
        Thread({
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: continue
                socket.use {
                    it.soTimeout = 2_000
                    val line = runCatching { it.getInputStream().bufferedReader().readLine() }.getOrNull()
                    if (line == "$token $SHOW") onActivate()
                }
            }
        }, "single instance").apply { isDaemon = true }.start()
    }

    /** Asks the running Estuary to show its window (it may still be starting: a few tries). */
    private fun activateRunning(portFile: File) {
        repeat(20) {
            val sent = runCatching {
                val (port, token) = portFile.readText().trim().split(' ', limit = 2)
                Socket().use { socket ->
                    socket.connect(InetSocketAddress(InetAddress.getByName(HOST), port.toInt()), 1_000)
                    socket.getOutputStream().write("$token $SHOW\n".toByteArray())
                }
            }.isSuccess
            if (sent) return
            Thread.sleep(250)
        }
    }

    private const val HOST = "127.0.0.1"
    private const val SHOW = "show"
}
