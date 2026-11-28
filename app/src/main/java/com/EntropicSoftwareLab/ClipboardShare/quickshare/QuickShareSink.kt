package com.EntropicSoftwareLab.ClipboardShare.quickshare

import android.content.Context
import com.EntropicSoftwareLab.ClipboardShare.DownloadEngine
import com.EntropicSoftwareLab.ClipboardShare.TransferUtils
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.UUID

/**
 * Storage boundary for Quick Share incoming files: streams incoming chunks into a temporary `.part`
 * file via [openPart], promotes/routes it to the user's destination on [commit] (returning the
 * saved leaf name, or null on failure), or removes the partial bytes on [discard].
 */
interface QuickShareSink {
    fun openPart(name: String): OutputStream
    fun commit(name: String): String?
    fun discard(name: String)
}

/**
 * Android implementation of [QuickShareSink]: stages incoming Quick Share payloads into
 * `context.cacheDir/quickshare/<random>.part`, then on [commit] routes the file identically to LAN
 * receive (`save_location_uri` custom SAF folder, or Gallery / Downloads per `save_media_to`) via
 * [DownloadEngine.promoteAndRoute].
 */
class AndroidQuickShareSink(context: Context) : QuickShareSink {
    private val appContext: Context = context.applicationContext
    private val lock = Any()
    private val parts = HashMap<String, File>()

    override fun openPart(name: String): OutputStream {
        val dir = File(appContext.cacheDir, CACHE_SUBDIR)
        if (!dir.isDirectory && !dir.mkdirs()) {
            throw IOException("Quick Share cache directory is unavailable")
        }
        val part = File(dir, "${UUID.randomUUID()}.part")
        val stream = FileOutputStream(part)
        val displaced = synchronized(lock) { parts.put(name, part) }
        if (displaced != null) runCatching { displaced.delete() }
        return stream
    }

    override fun commit(name: String): String? {
        val part = synchronized(lock) { parts.remove(name) } ?: return null
        val safeName = TransferUtils.sanitizeIncomingFileName(name)
        return try {
            DownloadEngine.promoteAndRoute(appContext, part, safeName)
        } finally {
            if (part.exists()) runCatching { part.delete() }
        }
    }

    override fun discard(name: String) {
        val part = synchronized(lock) { parts.remove(name) } ?: return
        runCatching { part.delete() }
    }

    companion object {
        internal const val CACHE_SUBDIR = "quickshare"

        /** Best-effort sweep of `.part` files stranded by a prior process kill. */
        fun clearOrphanParts(context: Context) {
            val dir = File(context.applicationContext.cacheDir, CACHE_SUBDIR)
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.name.endsWith(".part")) {
                    runCatching { file.delete() }
                }
            }
        }
    }
}
