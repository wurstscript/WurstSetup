package file

import global.InstallationManager
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.jar.JarFile

/** The lock covers the whole request. Two Grill invocations must never write the same output concurrently. */
internal class TypecheckDaemon(project: Path, private val builder: ProcessBuilder = ProcessBuilder()) {
    private val dir = InstallationManager.installDir.resolve("typecheck-daemons")
    private val key = digest(listOf(project.toRealPath().toString()))
    private val state = dir.resolve("$key.worker")

    private data class Worker(val id: String, val process: ProcessHandle, val port: Int, val token: String)

    private fun <T> locked(action: () -> T): T {
        if (dir.fileSystem.supportedFileAttributeViews().contains("posix")) {
            Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } else {
            Files.createDirectories(dir)
        }
        return FileChannel.open(dir.resolve("$key.lock"), CREATE, WRITE).use { channel ->
            channel.lock().use { action() }
        }
    }

    private fun current(): Worker? {
        if (!Files.exists(state)) return null
        val parts = Files.readAllLines(state)
        if (parts.size == 5) {
            val (id, pid, started, port, token) = parts
            val process = pid.toLongOrNull()?.takeIf { it > 0 }?.let { ProcessHandle.of(it).orElse(null) }
            if (process != null && process.isAlive && port.toIntOrNull() in 1..65535 &&
                process.info().startInstant().orElse(null)?.toString() == started) {
                return Worker(id, process, port.toInt(), token)
            }
        }
        Files.deleteIfExists(state)
        return null
    }

    fun stop() = locked {
        current()?.let { sendStop(it) }
        Files.deleteIfExists(state)
    }

    private fun sendStop(worker: Worker) {
        val failure = try {
            connect(worker).use { it.getOutputStream().write(0) }
            null
        } catch (e: IOException) {
            // A worker exiting after a crash or idle timeout closes its listener first.
            e
        }
        try {
            worker.process.onExit().get(10, TimeUnit.SECONDS)
        } catch (timeout: java.util.concurrent.TimeoutException) {
            throw IOException("Typecheck worker did not exit within 10 seconds", failure ?: timeout)
        }
    }

    private fun connect(worker: Worker): Socket {
        val socket = Socket()
        try {
            socket.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), worker.port), 2000)
            socket.soTimeout = 5000
            DataOutputStream(socket.getOutputStream()).writeUTF(worker.token)
            if (DataInputStream(socket.getInputStream()).readInt() != 1) throw IOException("Unexpected daemon protocol")
            socket.soTimeout = 0
            return socket
        } catch (e: Exception) {
            socket.close()
            throw e
        }
    }

    /** Return null for the existing one-shot path only before a compile could have started. */
    fun run(args: List<String>, cwd: Path, show: (String) -> Unit): WurstProcessResult? {
        var sent = false
        try {
            return locked {
                // Preserve the launcher and all VM options of the corresponding one-shot invocation.
                val launch = args.indexOf("-jar")
                require(launch > 0) { "Expected a compiler jar launch" }
                val jar = Path.of(args[launch + 1])
                if (JarFile(jar.toFile()).use { it.getEntry("de/peeeq/wurstio/TypecheckDaemon.class") == null }) {
                    System.err.println("Compiler has no typecheck daemon, using a fresh process.")
                    return@locked null
                }
                // The bundled Java 27 defaults to 100, keeping several GiB committed even after
                // the worker's idle collection. Limit unused heap without capping active builds.
                val command = args.take(launch) + listOf("-XX:MaxHeapFreeRatio=80", "-cp", jar.toString(),
                    "de.peeeq.wurstio.TypecheckDaemon") + args.drop(launch + 2)
                // This tracing ID belongs to one agent invocation. Inheriting it would both
                // retain a stale ID and make the worker unusable for the next invocation.
                builder.environment().remove("CODEX_TOOL_CALL_ID")
                val id = identity(command, jar, cwd)
                val old = current()
                val worker = if (old?.id == id) old else {
                    if (old != null) sendStop(old)
                    start(command, cwd, id)
                }
                connect(worker).use { socket ->
                    // Compile-time code has side effects. Never retry after this boundary, even on EOF.
                    sent = true
                    socket.getOutputStream().write(1)
                    readResult(DataInputStream(socket.getInputStream().buffered()), show)
                }
            }
        } catch (e: Exception) {
            if (e is InterruptedException) Thread.currentThread().interrupt()
            val message = "Typecheck daemon failed: ${e.message ?: e.javaClass.simpleName}"
            if (sent || e is InterruptedException) {
                System.err.println(message)
                return WurstProcessResult(1, listOf(message))
            }
            System.err.println("$message. Using a fresh compiler process.")
            return null
        }
    }

    private fun start(command: List<String>, cwd: Path, id: String): Worker {
        val token = UUID.randomUUID().toString()
        val process = builder.command(command).directory(cwd.toFile())
            .redirectError(dir.resolve("$key.log").toFile()).start()
        try {
            DataOutputStream(process.outputStream).use { it.writeUTF(token) }
            val port = CompletableFuture.supplyAsync {
                DataInputStream(process.inputStream).use { it.readInt() }
            }.get(20, TimeUnit.SECONDS)
            require(port in 1..65535) { "Invalid daemon port" }
            val started = process.info().startInstant().orElseThrow { IOException("Cannot identify worker process") }
            Files.write(state, listOf(id, process.pid().toString(), started.toString(), port.toString(), token))
            return Worker(id, process.toHandle(), port, token)
        } catch (e: Exception) {
            process.destroyForcibly().waitFor(5, TimeUnit.SECONDS)
            throw e
        }
    }

    private fun identity(command: List<String>, jar: Path, cwd: Path): String {
        val sha = MessageDigest.getInstance("SHA-256")
        java.security.DigestInputStream(Files.newInputStream(jar), sha).use { it.transferTo(OutputStream.nullOutputStream()) }
        val release = InstallationManager.runtimeDir.resolve("release")
        // A child inherits the environment at launch. Keep only a digest in the registry.
        return digest(command + cwd.toRealPath().toString() + HexFormat.of().formatHex(sha.digest()) +
            (if (Files.exists(release)) Files.readString(release) else "") +
            builder.environment().toSortedMap().map { "${it.key}=${it.value}" })
    }

    private fun digest(parts: List<String>): String {
        val bytes = parts.joinToString("\u0000").toByteArray()
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    private fun readResult(input: DataInputStream, show: (String) -> Unit): WurstProcessResult {
        val lines = mutableListOf<String>()
        val pending = ByteArrayOutputStream()
        fun emit() {
            val line = pending.toString(Charsets.UTF_8).removeSuffix("\r")
            pending.reset()
            lines.add(line)
            show(line)
        }
        val buffer = ByteArray(8192)
        while (true) {
            var size = input.readInt()
            if (size in -2..0) {
                if (pending.size() > 0) emit()
                return WurstProcessResult(-size, lines)
            }
            if (size < 0) throw IOException("Invalid daemon status $size")
            while (size > 0) {
                val count = minOf(buffer.size, size)
                input.readFully(buffer, 0, count)
                for (i in 0 until count) {
                    if (buffer[i] == 10.toByte()) emit() else pending.write(buffer[i].toInt())
                }
                size -= count
            }
        }
    }
}
