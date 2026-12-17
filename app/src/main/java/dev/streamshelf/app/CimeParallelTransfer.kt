package dev.streamshelf.app

import java.io.File
import java.io.OutputStream
import java.util.concurrent.ExecutionException
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Downloads at most five parts at once and writes them in playlist order. */
internal object CimeParallelTransfer {
    fun copy(
        parts: List<String>, directory: File, output: OutputStream?,
        transfer: (String, OutputStream) -> Long, checkCanceled: () -> Unit,
        abort: () -> Unit, cacheDir: File? = null, indexOffset: Int = 0,
        cacheSuffix: String = "", progress: (Int, Long) -> Unit
    ): Long {
        require(output != null || cacheDir != null)
        val pool = Executors.newFixedThreadPool(5)
        val stopped = AtomicBoolean(false)
        val pending = mutableSetOf<File>()
        var succeeded = false
        var completed = 0
        var total = 0L
        try {
            val jobs = ExecutorCompletionService<Pair<Int, File>>(pool)
            val ready = mutableMapOf<Int, File>()
            var nextToSchedule = 0
            var nextToWrite = 0
            var running = 0

            fun schedule() {
                // Bound disk usage when an early segment is slow.
                while (running < 5 && nextToSchedule < parts.size &&
                    nextToSchedule - nextToWrite < 20) {
                    checkCanceled()
                    val index = nextToSchedule++
                    val cached = cacheDir?.let { File(it, "segment-${(index + indexOffset).toString().padStart(6, '0')}$cacheSuffix") }
                    val file = File.createTempFile(".cime-segment-", ".part", cacheDir ?: directory)
                    pending.add(file)
                    running++
                    jobs.submit {
                        try {
                            checkCanceled()
                            if (cached != null && cached.isFile && cached.length() > 0) {
                                file.delete()
                                index to cached
                            } else {
                                file.outputStream().use { raw ->
                                    val buffered = raw.buffered()
                                    transfer(parts[index], buffered)
                                    buffered.flush()
                                    if (cached != null) raw.fd.sync()
                                }
                                checkCanceled()
                                if (cached != null) {
                                    if (!file.renameTo(cached)) error("씨미 이어받기 조각 저장 실패")
                                    index to cached
                                } else index to file
                            }
                        } catch (error: Throwable) {
                            file.delete()
                            throw error
                        } finally {
                            if (stopped.get()) file.delete()
                        }
                    }
                }
            }

            schedule()
            while (nextToWrite < parts.size) {
                checkCanceled()
                val (index, file) = try {
                    jobs.take().get()
                } catch (error: ExecutionException) {
                    throw error.cause ?: error
                }
                running--
                ready[index] = file
                schedule()
                while (ready.containsKey(nextToWrite)) {
                    val part = ready.remove(nextToWrite)!!
                    if (output == null) total += part.length() else part.inputStream().buffered().use { input ->
                        val buffer = ByteArray(128 * 1024)
                        while (true) {
                            checkCanceled()
                            val count = input.read(buffer)
                            if (count < 0) break
                            output.write(buffer, 0, count)
                            total += count
                        }
                    }
                    if (cacheDir == null && part.delete()) pending.remove(part)
                    completed++
                    nextToWrite++
                    progress(completed, total)
                }
                schedule()
            }
            succeeded = true
            return total
        } finally {
            stopped.set(true)
            if (!succeeded) runCatching { abort() }
            pool.shutdownNow()
            try {
                pool.awaitTermination(10, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
            pending.forEach { it.delete() }
        }
    }
}
