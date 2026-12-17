package dev.streamshelf.app

import android.content.Context
import android.net.Uri
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor
import androidx.media3.datasource.cache.SimpleCache
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Bounded, temporary HLS lookahead for a single compression operation. */
@androidx.annotation.OptIn(UnstableApi::class)
internal class CimeCompressionBuffer(
    context: Context,
    segments: List<String>,
    upstream: DataSource.Factory
) : AutoCloseable {
    private val closed = AtomicBoolean(false)
    private val dir = File(context.cacheDir, "cime-compression-${UUID.randomUUID()}")
    private val database = StandaloneDatabaseProvider(context.applicationContext)
    private val cache = SimpleCache(dir, LeastRecentlyUsedCacheEvictor(128L * 1024 * 1024), database)
    private val factory = CacheDataSource.Factory().setCache(cache)
        .setUpstreamDataSourceFactory(upstream)
        .setFlags(CacheDataSource.FLAG_BLOCK_ON_CACHE or CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
        .setCacheKeyFactory { spec ->
            // Never write signed CDN URLs or cookies into the cache database.
            MessageDigest.getInstance("SHA-256").digest(spec.uri.toString().toByteArray())
                .hexKey()
        }
    private val urls = segments
    private val indices = segments.withIndex().associate { it.value to it.index }
    private val workers = Executors.newFixedThreadPool(4)
    private val jobs = mutableMapOf<Int, Future<*>>()
    private val writers = ConcurrentHashMap<Int, CacheWriter>()
    private val sizes = ConcurrentHashMap<Int, Pair<Long, Long>>()
    @Volatile private var currentIndex = -1

    fun sourceFactory(): DataSource.Factory = DataSource.Factory {
        val delegate = factory.createDataSource()
        object : DataSource by delegate {
            override fun open(spec: DataSpec): Long {
                schedule(spec.uri)
                return delegate.open(spec)
            }
        }
    }

    fun bufferedBytes(): Long = cache.cacheSpace

    fun bufferSlots(): List<Pair<Long, Long>> {
        val current = currentIndex
        if (current < 0) return emptyList()
        return (current + 1..minOf(current + 4, urls.lastIndex)).map { sizes[it] ?: (0L to -1L) }
    }

    @Synchronized private fun schedule(uri: Uri) {
        if (closed.get()) return
        val current = indices[uri.toString()] ?: return
        currentIndex = current
        sizes.keys.removeAll { it <= current || it > current + 4 }
        // Keep the current download and the next four downloads.
        jobs.entries.removeAll { (index, job) ->
            if (job.isDone) true
            else if (index < current || index > current + 4) {
                writers[index]?.cancel()
                job.cancel(true)
                true
            } else false
        }
        for (index in (current + 1)..minOf(current + 4, urls.lastIndex)) {
            if (jobs.containsKey(index)) continue
            jobs[index] = workers.submit {
                if (!closed.get()) {
                    val writer = CacheWriter(factory.createDataSource(),
                        DataSpec.Builder().setUri(urls[index]).build(), null) { length, cached, _ ->
                        sizes[index] = cached to length
                    }
                    writers[index] = writer
                    try { if (!closed.get()) writer.cache() }
                    catch (_: Exception) { /* Playback can retry through its own connection. */ }
                    finally { writers.remove(index, writer) }
                }
            }
        }
    }

    fun cancel() {
        if (closed.compareAndSet(false, true)) {
            writers.values.forEach { it.cancel() }
            synchronized(this) { jobs.values.forEach { it.cancel(true) }; jobs.clear() }
            workers.shutdownNow()
        }
    }

    override fun close() {
        cancel()
        val interrupted = Thread.interrupted()
        try {
            if (try { workers.awaitTermination(10, TimeUnit.SECONDS) } catch (_: InterruptedException) { false }) {
                cache.release()
                SimpleCache.delete(dir, database)
                database.close()
            }
        } finally { if (interrupted) Thread.currentThread().interrupt() }
    }
}
