package com.swordfish.lemuroid.app.shared.covers

import android.content.Context
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import okhttp3.Cache
import timber.log.Timber

/**
 * Persistent cover cache.
 *
 * Covers used to be resolved from the ROM folders on every bind and network covers were stored
 * in cacheDir, which the system and CacheCleaner wipe. That made every app start walk the whole
 * library again and redownload covers. Covers now live in filesDir and are only invalidated when
 * the user manually refreshes the library.
 */
object CoverCache {

    private const val ROOT_DIR = "cover-cache"
    private const val HTTP_DIR = "cover-cache-http"
    private const val FILE_SUFFIX = ".img"
    private const val HTTP_CACHE_SIZE = 128L * 1024L * 1024L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val memory = ConcurrentHashMap<String, File>()
    private val inProgress = Collections.synchronizedSet(mutableSetOf<String>())

    @Volatile
    private var httpCache: Cache? = null

    /** Disk cache for the online fallback covers, kept out of cacheDir so it survives restarts. */
    fun httpCache(context: Context): Cache =
        httpCache ?: synchronized(this) {
            httpCache ?: Cache(File(context.filesDir, HTTP_DIR).apply { mkdirs() }, HTTP_CACHE_SIZE)
                .also { httpCache = it }
        }

    /** Cached cover for the game, or null when it was never cached. Safe to call on the main thread. */
    fun find(context: Context, fileUri: String): File? {
        memory[fileUri]?.let {
            if (it.isFile && it.length() > 0L) return it
            memory.remove(fileUri)
        }

        val file = fileFor(context, fileUri)
        if (file.isFile && file.length() > 0L) {
            memory[fileUri] = file
            return file
        }
        return null
    }

    fun storeFileAsync(context: Context, fileUri: String, source: File) {
        if (isSameFile(source, fileFor(context, fileUri))) return
        storeAsync(context, fileUri) { target -> source.copyTo(target, overwrite = true) }
    }

    fun storeStreamAsync(context: Context, fileUri: String, openStream: () -> InputStream?) {
        storeAsync(context, fileUri) { target ->
            openStream()?.use { input ->
                target.outputStream().use { output -> input.copyTo(output) }
            }
        }
    }

    fun storeAsync(context: Context, fileUri: String, write: (File) -> Unit) {
        if (!inProgress.add(fileUri)) return
        val appContext = context.applicationContext
        scope.launch {
            try {
                store(appContext, fileUri, write)
            } catch (e: Exception) {
                Timber.e(e, "Failed to cache cover for $fileUri")
            } finally {
                inProgress.remove(fileUri)
            }
        }
    }

    /** Writes the cover to a temporary file first so readers never see a partial image. */
    fun store(context: Context, fileUri: String, write: (File) -> Unit): File? {
        val target = fileFor(context, fileUri)
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp")
        tmp.delete()

        return runCatching {
            write(tmp)
            if (tmp.length() <= 0L) {
                tmp.delete()
                return@runCatching null
            }
            target.delete()
            if (tmp.renameTo(target)) {
                memory[fileUri] = target
                target
            } else {
                tmp.delete()
                null
            }
        }.onFailure { Timber.e(it, "Failed to cache cover for $fileUri") }
            .getOrNull()
    }

    /** Drops every cached cover; only called from user-initiated library refreshes. */
    fun clear(context: Context) {
        memory.clear()
        val appContext = context.applicationContext
        val root = File(appContext.filesDir, ROOT_DIR)
        scope.launch {
            runCatching { root.listFiles()?.forEach { it.deleteRecursively() } }
            runCatching { httpCache(appContext).evictAll() }
        }
    }

    private fun isSameFile(first: File, second: File) = runCatching {
        first.canonicalPath == second.canonicalPath
    }.getOrDefault(false)

    private fun fileFor(context: Context, fileUri: String): File =
        File(File(context.filesDir, ROOT_DIR), key(fileUri) + FILE_SUFFIX)

    private fun key(fileUri: String): String = runCatching {
        MessageDigest.getInstance("SHA-256")
            .digest(fileUri.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }.getOrDefault(Integer.toHexString(fileUri.hashCode()))
}
