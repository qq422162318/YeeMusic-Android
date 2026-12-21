package com.yeemusic.android.player

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.yeemusic.android.api.MusicApi
import com.yeemusic.android.api.SongUrlData
import com.yeemusic.android.settings.SettingsStore
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.json.JSONObject

/** Prefer Android/data/<package>/cache without requesting storage permissions. */
internal fun Context.musicCacheDirectory(): File {
    val external = runCatching {
        externalCacheDir?.resolve("music_cache")?.takeIf { dir ->
            (dir.isDirectory || dir.mkdirs()) && dir.canWrite()
        }
    }.getOrNull()
    return external ?: cacheDir.resolve("music_cache").apply { mkdirs() }
}

/**
 * Downloads songs to app-private storage by default, or into a user-bound folder
 * when one is picked via the SAF folder picker.
 *
 * Two backends live behind the same surface:
 *  - default: app-private [context.filesDir]/downloads, plain [java.io.File] I/O,
 *    no permission needed;
 *  - bound: a SAF tree uri the user chose (Storage Access Framework). Files are
 *    written through [DocumentsContract]/[android.content.ContentResolver], so
 *    no storage permission is required either. Read/write access is persisted
 *    at pick time.
 *
 * Files are named `<songId>.mp3` in the internal backend and `<title>.mp3` in a
 * bound folder, so a downloaded song shows its real name to the user. Bound
 * files keep their song id in a persisted index (see [rememberSong]).
 */
class DownloadManager(
    private val context: Context,
    private val api: MusicApi,
    private val settings: SettingsStore,
) {

    private val internalDir: File = context.filesDir.resolve("downloads").apply { mkdirs() }

    // -- bound-folder song index --------------------------------------------
    // Bound-folder files are named `<歌曲名>.mp3` (clean, human-readable), which
    // carries no song id. This map recovers it: filename -> songId, persisted so
    // the downloads list survives a process restart. Legacy files named
    // `<songId> - <title>.<ext>` are still recognised via [legacySongId].
    private val indexLock = Any()
    private val indexFile: File get() = File(context.filesDir, "download_index.json")
    @Volatile private var index: Map<String, Long> = loadIndex()

    private fun loadIndex(): Map<String, Long> = runCatching {
        val text = indexFile.takeIf { it.exists() }?.readText() ?: return@runCatching emptyMap()
        val obj = JSONObject(text)
        val out = mutableMapOf<String, Long>()
        val names = obj.keys()
        while (names.hasNext()) {
            val name = names.next()
            val id = obj.optLong(name, -1L)
            if (id > 0) out[name] = id
        }
        out
    }.getOrDefault(emptyMap())

    private fun saveIndex() {
        runCatching {
            val obj = JSONObject()
            index.forEach { (name, id) -> obj.put(name, id) }
            indexFile.writeText(obj.toString())
        }
    }

    private fun rememberSong(filename: String, songId: Long) {
        synchronized(indexLock) {
            index = index + (filename to songId)
            saveIndex()
        }
    }

    private fun pruneIndex(present: Set<String>) {
        synchronized(indexLock) {
            val pruned = index.filterKeys { it in present }
            if (pruned.size != index.size) {
                index = pruned
                saveIndex()
            }
        }
    }

    private fun songIdFor(name: String): Long? = index[name] ?: legacySongId(name)

    /** Song id embedded in a legacy `<songId> - <title>.<ext>` filename. */
    private fun legacySongId(name: String): Long? =
        name.substringBeforeLast('.').substringBefore(" - ").trim().toLongOrNull()

    /** Cached bound-tree uri; null = use [internalDir]. Kept in sync with the
     *  settings pref via [loadBoundFolder]/[setBoundFolder]. */
    @Volatile private var boundTreeUri: Uri? = null

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    data class DownloadedTrack(
        val songId: Long,
        /** Readable/playable uri: file:// for internal storage, content:// for a
         *  bound tree. Passed straight to CloudDrive and to the player. */
        val uri: Uri,
        val name: String,
        val sizeBytes: Long,
        val ext: String,
    ) {
        /** String handed to the player's setDataSource(context, Uri.parse(...)).
         *  Internal files stay an absolute path (unchanged behaviour); bound
         *  files are the content:// uri. */
        val playableUri: String
            get() = if (uri.scheme == "file") (uri.path ?: uri.toString()) else uri.toString()
    }

    val hasBoundFolder: Boolean get() = boundTreeUri != null

    /** Re-read the bound folder from settings (e.g. after a reboot). */
    suspend fun loadBoundFolder() {
        boundTreeUri = settings.getDownloadDirUri()?.takeIf { it.isNotBlank() }?.let(Uri::parse)
    }

    /** Update the cached bound folder from a picker result. */
    fun setBoundFolder(uriString: String?) {
        boundTreeUri = uriString?.takeIf { it.isNotBlank() }?.let(Uri::parse)
    }

    // -- list --------------------------------------------------------------

    /** All downloaded tracks still present on disk, newest first. */
    suspend fun list(): List<DownloadedTrack> = withContext(Dispatchers.IO) {
        loadBoundFolder()
        val tree = boundTreeUri
        if (tree != null) listTree(tree)
        else internalDir.listFiles()
            ?.filter { it.isFile && it.extension.isNotBlank() && !it.name.endsWith(".tmp") }
            ?.mapNotNull { file ->
                val id = file.nameWithoutExtension.toLongOrNull() ?: return@mapNotNull null
                DownloadedTrack(id, Uri.fromFile(file), file.name, file.length(), file.extension)
            }
            ?.sortedByDescending { it.uri.path?.let(::File)?.lastModified() ?: 0L }
            ?: emptyList()
    }

    fun hasFile(songId: Long): Boolean {
        val tree = boundTreeUri
        if (tree != null) {
            return listTreeDocuments(tree).any { (uri, name) ->
                songIdFor(name) == songId && docSize(uri) > 0
            }
        }
        return internalDir.listFiles()?.any { it.isFile && it.nameWithoutExtension == songId.toString() && it.length() > 0 } == true
    }

    fun find(songId: Long): DownloadedTrack? {
        val tree = boundTreeUri
        if (tree != null) {
            return listTreeDocuments(tree)
                .firstOrNull { (uri, name) -> songIdFor(name) == songId && docSize(uri) > 0 }
                ?.let { (uri, name) -> DownloadedTrack(songId, uri, displayName(name), docSize(uri), name.substringAfterLast('.')) }
        }
        return internalDir.listFiles()
            ?.firstOrNull { it.isFile && it.nameWithoutExtension == songId.toString() && it.length() > 0 }
            ?.let { DownloadedTrack(songId, Uri.fromFile(it), it.name, it.length(), it.extension) }
    }

    // -- download ----------------------------------------------------------

    /**
     * Downloads [songId] to disk as MP3. [title] is used to name the file in a
     * bound folder (e.g. `<title>.mp3`) so the song shows its real name to the
     * user. Fails for VIP/lost songs whose URL the backend will not issue.
     */
    suspend fun download(songId: Long, title: String, level: String? = null): DownloadedTrack =
        withContext(Dispatchers.IO) {
            loadBoundFolder()
            // Downloads are always MP3: cap the ladder at 320 kbps so the file is
            // never a lossless FLAC (large, and frequently fails to upload to the
            // cloud drive). Playback still honours the user's chosen quality.
            val requested = level ?: settings.getQuality()
            val quality = if (requested == "lossless" || requested == "hires") "exhigh" else requested
            // Same escalation the player uses: unlocked request first, then the
            // 解锁 mirror, and only then a lower bitrate. A 试听 fragment is
            // never what should land on disk.
            val data: SongUrlData? = api.songUrl(songId, quality, unblock = true)
                ?.takeUnless { it.freeTrial }
                ?: api.unblockedUrl(songId, quality)
                ?: api.songUrl(songId, "exhigh", unblock = true)?.takeUnless { it.freeTrial }
                ?: api.songUrl(songId, "standard")

            val url = data?.url
                ?: throw IOException("无法获取下载地址（可能是 VIP 或版权受限歌曲）")

            val ext = "mp3"
            val tree = boundTreeUri
            if (tree != null) downloadToTree(tree, songId, title, url, ext)
            else downloadToFile(songId, url, ext)
        }

    private fun downloadToFile(songId: Long, url: String, ext: String): DownloadedTrack {
        val target = File(internalDir, "$songId.$ext")
        if (target.exists() && target.length() > 0) {
            return DownloadedTrack(songId, Uri.fromFile(target), target.name, target.length(), ext)
        }

        val tmp = File(internalDir, "$songId.$ext.tmp")
        try {
            streamHttp(url) { input ->
                tmp.outputStream().use { output -> input.copyTo(output) }
            }
            if (tmp.length() == 0L) throw IOException("下载结果为空文件")
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                tmp.delete()
            }
            return DownloadedTrack(songId, Uri.fromFile(target), target.name, target.length(), ext)
        } catch (e: Exception) {
            tmp.delete()
            throw IOException("下载失败：${e.message}", e)
        }
    }

    private fun downloadToTree(tree: Uri, songId: Long, title: String, url: String, ext: String): DownloadedTrack {
        val resolver = context.contentResolver
        val root = treeRoot(tree)
        val safeTitle = sanitizeTitle(title).ifBlank { songId.toString() }
        // Clean, human-readable name without the song-id prefix. The song id is
        // kept in the persisted index so the downloads list can still find it.
        val finalName = "$safeTitle.mp3"
        // Idempotent like the File path: reuse an existing, non-empty copy.
        val existing = findDoc(tree, finalName)
        if (existing != null && docSize(existing) > 0) {
            rememberSong(finalName, songId)
            return DownloadedTrack(songId, existing, displayName(finalName), docSize(existing), ext)
        }

        var doc: Uri? = null
        try {
            val created = DocumentsContract.createDocument(resolver, root, "audio/mpeg", "$finalName.tmp")
                ?: throw IOException("无法创建文件")
            doc = created
            val out = resolver.openOutputStream(created, "w")
                ?: throw IOException("无法写入文件")
            streamHttp(url) { input -> out.use { o -> input.copyTo(o) } }
            val tmpSize = docSize(created)
            if (tmpSize == 0L) throw IOException("下载结果为空文件")
            // Rename into place when the provider supports it; otherwise keep the
            // temp name (still playable, just not the canonical name).
            val renamed = runCatching { DocumentsContract.renameDocument(resolver, created, finalName) }.getOrNull()
            val finalDoc = renamed ?: created
            rememberSong(finalName, songId)
            return DownloadedTrack(songId, finalDoc, displayName(finalName), docSize(finalDoc), ext)
        } catch (e: Exception) {
            runCatching { doc?.let { DocumentsContract.deleteDocument(resolver, it) } }
            throw IOException("下载失败：${e.message}", e)
        }
    }

    // -- delete / trim -----------------------------------------------------

    fun delete(track: DownloadedTrack): Boolean = deleteUri(track.uri)

    private fun deleteUri(uri: Uri): Boolean =
        if (uri.scheme == "file") (uri.path?.let(::File))?.delete() ?: false
        else runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }.getOrDefault(false)

    /** Size of downloaded songs in bytes. */
    suspend fun downloadSize(): Long = withContext(Dispatchers.IO) {
        loadBoundFolder()
        val tree = boundTreeUri
        if (tree != null) listTreeDocuments(tree).sumOf { (uri, _) -> docSize(uri) }
        else internalDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    /** Size of the streaming cache in bytes. */
    suspend fun streamCacheSize(directory: File): Long = withContext(Dispatchers.IO) {
        directory.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    suspend fun clearDownloads() {
        withContext(Dispatchers.IO) {
            loadBoundFolder()
            val tree = boundTreeUri
            if (tree != null) {
                listTreeDocuments(tree).forEach { (uri, _) ->
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                }
            } else {
                internalDir.listFiles()?.forEach { it.delete() }
            }
        }
    }

    /**
     * Enforce the user's download limit. Oldest files go first; 0 disables the
     * limit.
     */
    suspend fun trimToLimit() {
        withContext(Dispatchers.IO) {
            val limitMb = settings.cacheLimitMb.first()
            if (limitMb <= 0) return@withContext
            val limitBytes = limitMb * 1024L * 1024L
            loadBoundFolder()
            val tree = boundTreeUri
            if (tree != null) {
                val docs = listTreeDocuments(tree).sortedBy { (uri, _) -> docLastModified(uri) }
                var total = docs.sumOf { (uri, _) -> docSize(uri) }
                for ((uri, _) in docs) {
                    if (total <= limitBytes) break
                    total -= docSize(uri)
                    runCatching { DocumentsContract.deleteDocument(context.contentResolver, uri) }
                }
            } else {
                val files = internalDir.listFiles()
                    ?.filter { it.isFile && !it.name.endsWith(".tmp") }
                    ?.sortedBy { it.lastModified() }
                    ?: return@withContext
                var total = files.sumOf { it.length() }
                for (file in files) {
                    if (total <= limitBytes) break
                    total -= file.length()
                    file.delete()
                }
            }
        }
    }

    // -- http --------------------------------------------------------------

    private fun streamHttp(url: String, write: (InputStream) -> Unit) {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "YeeMusic-Android/1.0")
            .get()
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("下载失败：HTTP ${response.code}")
            }
            val body: ResponseBody = response.body ?: throw IOException("下载失败：空响应")
            body.byteStream().use { input -> write(input) }
        }
    }

    // -- SAF tree helpers ----------------------------------------------------

    private fun treeRoot(tree: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))

    /** The user-facing name of a stored file, without a leading song id. */
    private fun displayName(name: String): String = name.substringAfter(" - ", name)

    /** Strip characters that are invalid in a file name and collapse whitespace. */
    private fun sanitizeTitle(title: String): String =
        title.replace(Regex("""[\\/:*?"<>|]"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()

    private fun listTreeDocuments(tree: Uri): List<Pair<Uri, String>> {
        val resolver = context.contentResolver
        val treeId = DocumentsContract.getTreeDocumentId(tree)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
        )
        val result = mutableListOf<Pair<Uri, String>>()
        resolver.query(
            DocumentsContract.buildChildDocumentsUriUsingTree(tree, treeId),
            projection,
            null,
            null,
            null,
        )?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            while (cursor.moveToNext()) {
                if (mimeIdx >= 0 && cursor.getString(mimeIdx) == DocumentsContract.Document.MIME_TYPE_DIR) continue
                val id: String? = if (idIdx >= 0) cursor.getString(idIdx) else null
                val name: String? = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                if (id == null || name == null || name.endsWith(".tmp")) continue
                result.add(DocumentsContract.buildDocumentUriUsingTree(tree, id) to name)
            }
        }
        return result
    }

    private fun listTree(tree: Uri): List<DownloadedTrack> {
        val docs = listTreeDocuments(tree)
        val present = docs.mapTo(HashSet()) { it.second }
        val tracks = docs.mapNotNull { (uri, name) ->
            val id = songIdFor(name) ?: return@mapNotNull null
            val size = docSize(uri)
            if (size <= 0) return@mapNotNull null
            DownloadedTrack(id, uri, displayName(name), size, name.substringAfterLast('.'))
        }.sortedByDescending { docLastModified(it.uri) }
        pruneIndex(present)
        return tracks
    }

    private fun findDoc(tree: Uri, name: String): Uri? =
        listTreeDocuments(tree).firstOrNull { it.second == name }?.first

    private fun queryLong(uri: Uri, column: String): Long {
        val resolver = context.contentResolver
        return resolver.query(uri, arrayOf(column), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(column)
            if (idx >= 0 && cursor.moveToFirst()) cursor.getLong(idx) else 0L
        } ?: 0L
    }

    private fun docSize(uri: Uri): Long =
        queryLong(uri, DocumentsContract.Document.COLUMN_SIZE)

    private fun docLastModified(uri: Uri): Long =
        queryLong(uri, DocumentsContract.Document.COLUMN_LAST_MODIFIED)
}
