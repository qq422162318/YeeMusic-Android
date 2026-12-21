package com.yeemusic.android.player

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.yeemusic.android.api.ApiException
import com.yeemusic.android.api.MusicApi
import com.yeemusic.android.log.AppLogger
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.Buffer
import okio.BufferedSink
import okio.ForwardingSink
import okio.buffer
import okio.source

/**
 * Uploads local audio files into the user's NetEase cloud drive.
 *
 * The transfer is deliberately *not* proxied through the API node: the node
 * hands out a NOS object-storage URL and the bytes go there directly, which is
 * the only thing that keeps a 40 MB FLAC inside the node's request-body limit.
 * The NOS host is plain HTTP, so the cleartext policy has to permit it (see
 * `-PmediaHosts` in app/build.gradle.kts).
 *
 * Everything is a [Flow] because an upload is long-running and cancelable — a
 * suspend function that only returned at the end could neither report progress
 * nor be abandoned mid-file.
 */
class CloudDrive(
    private val context: Context,
    private val api: MusicApi,
) {

    /** One queued file. Identity is the [Uri]; [name] is display-only. */
    data class Upload(
        val uri: Uri,
        val name: String,
        val sizeBytes: Long,
    )

    /** What the UI renders for one upload. */
    sealed interface UploadState {
        data class Hashing(val upload: Upload) : UploadState
        data class Uploading(val upload: Upload, val uploadedBytes: Long) : UploadState

        data class Done(val upload: Upload) : UploadState
        data class Failed(val upload: Upload, val message: String) : UploadState

        /** The user cancelled it; the row is dropped rather than shown as failed. */
        data class Cancelled(val upload: Upload) : UploadState
    }

    /**
     * Serialises uploads the way the desktop client does: one at a time, so a
     * multi-file pick does not split the uplink and make every file crawl.
     */
    private val sequential = Semaphore(1)

    /**
     * Process-wide queue for in-flight uploads. Tying uploads to a screen's
     * `rememberCoroutineScope` meant returning from the document picker (which
     * can recreate the Activity on some OEM skins) cancelled every upload and
     * made it look like "the UI refreshed and the upload failed".
     */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + AppLogger.handler)

    /** Live per-upload state keyed by source uri; survives screen recreation. */
    private val _states = MutableStateFlow<Map<String, UploadState>>(emptyMap())
    val states: StateFlow<Map<String, UploadState>> = _states.asStateFlow()

    private val uploadJobs = mutableMapOf<String, Job>()
    private val jobLock = Any()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        // Generous timeouts: a slow mobile uplink can take several minutes to
        // push a multi-MB file, and a timeout mid-transfer shows up as a
        // confusing "upload failed" toast.
        .readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(300, TimeUnit.SECONDS)
        .build()

    /** Reads a document's display name and size without opening the stream. */
    suspend fun describe(uri: Uri): Upload? = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        var name: String? = null
        var size = 0L
        runCatching {
            resolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0) name = cursor.getString(nameIdx)
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) size = cursor.getLong(sizeIdx)
                }
            }
        }
        if (name.isNullOrBlank()) name = uri.lastPathSegment?.substringAfterLast('/')
        if (name.isNullOrBlank()) return@withContext null
        Upload(uri = uri, name = name!!, sizeBytes = if (size > 0) size else 0L)
    }

    /**
     * Queue [upload] on the process-wide scope. Safe to call repeatedly for the
     * same uri: while a job is live it is a no-op, so a double tap cannot start
     * a second transfer of the same file.
     */
    fun enqueue(upload: Upload, onDone: () -> Unit = {}, onFailed: (String) -> Unit = {}) {
        val key = upload.uri.toString()
        synchronized(jobLock) {
            if (uploadJobs.containsKey(key)) return
            _states.update { it + (key to UploadState.Hashing(upload)) }
            val job = scope.launch {
                var settled: UploadState? = null
                try {
                    upload(upload).collect { st ->
                        settled = st
                        _states.update { it + (key to st) }
                    }
                } finally {
                    synchronized(jobLock) { uploadJobs.remove(key) }
                    when (val s = settled) {
                        is UploadState.Done -> onDone()
                        is UploadState.Failed -> onFailed(s.message)
                        else -> Unit
                    }
                }
            }
            uploadJobs[key] = job
        }
    }

    /** Cancel an in-flight upload and drop its row. */
    fun cancel(key: String) {
        synchronized(jobLock) {
            uploadJobs.remove(key)?.cancel()
            _states.update { it - key }
        }
    }

    /** Drop a settled row without touching any job. */
    fun dismiss(key: String) {
        _states.update { it - key }
    }

    /**
     * Streams [upload] to the drive.
     *
     * Progress is reported from inside the socket write, so the flow has to be a
     * [channelFlow]: `RequestBody.writeTo` runs on OkHttp's own thread and is not
     * a suspend function, so there is no `emit` available there.
     *
     * Cancelling the collector's job cancels this flow, which closes the channel
     * and drops the in-flight request — that is what the ✕ on a row does.
     */
    fun upload(upload: Upload): Flow<UploadState> = channelFlow {
        send(UploadState.Hashing(upload))
        // Queued behind the previous file's transfer. acquire() parks the
        // thread, so it must not run on the main dispatcher.
        var acquired = false
        try {
            withContext(Dispatchers.IO) {
                sequential.acquire()
                acquired = true
            }
            val hashed = md5Of(upload)
            val md5 = hashed.md5
            // The node's `Content-MD5` header wants base64, the API wants hex.
            // Both are derived once so the two can never disagree.
            val md5Hex = md5.joinToString("") { "%02x".format(it) }
            val md5Base64 = android.util.Base64.encodeToString(md5, android.util.Base64.NO_WRAP)

            // A document provider can report a 0/stale OpenableColumns.SIZE.
            // The bytes just hashed are the bytes being uploaded, so trust that
            // count for Content-Length and the token request — a mismatch here
            // makes NOS reject the whole transfer.
            val u = if (upload.sizeBytes == hashed.size) upload else upload.copy(sizeBytes = hashed.size)

            val token = api.cloudUploadToken(
                md5 = md5Hex,
                fileSize = u.sizeBytes,
                filename = u.name,
            )

            // needUpload=false is the "秒传" fast path: the bytes are already in
            // the drive, so skipping the transfer is correct, not a bug.
            if (token.needUpload) {
                val body = nosBody(u) { sent ->
                    // Called from OkHttp's writer thread. offer() is
                    // thread-safe and conflates rather than blocking.
                    trySend(UploadState.Uploading(u, sent))
                }
                val request = Request.Builder()
                    .url(token.uploadUrl)
                    .header("x-nos-token", token.uploadToken)
                    .header("Content-MD5", md5Base64)
                    .post(body)
                    .build()

                withContext(Dispatchers.IO) {
                    http.newCall(request).execute().use { response ->
                        if (!response.isSuccessful) {
                            throw ApiException("上传到云存储失败：HTTP ${response.code}")
                        }
                    }
                }
            }

            api.cloudUploadComplete(
                songId = token.songId,
                resourceId = token.resourceId,
                md5 = md5Hex,
                filename = u.name,
            )
            send(UploadState.Done(u))
        } catch (e: ApiException) {
            send(UploadState.Failed(upload, e.message ?: "上传失败"))
        } catch (e: kotlinx.coroutines.CancellationException) {
            send(UploadState.Cancelled(upload))
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "cloud upload failed for ${upload.name}", e)
            send(UploadState.Failed(upload, e.message ?: "上传失败"))
        } finally {
            if (acquired) sequential.release()
        }
    }

    /**
     * Reports bytes as they leave, throttled to roughly four updates a second.
     *
     * Progress rides a [ForwardingSink] rather than the read loop: the write
     * side is what tracks the socket, and it stays correct even when OkHttp
     * retries a request internally.
     */
    private fun nosBody(upload: Upload, onProgress: (Long) -> Unit): RequestBody =
        object : RequestBody() {
            override fun contentType() = "application/octet-stream".toMediaTypeOrNull()
            override fun contentLength() = upload.sizeBytes

            override fun writeTo(sink: BufferedSink) {
                var sent = 0L
                var lastReport = 0L
                val counting = object : ForwardingSink(sink) {
                    override fun write(source: Buffer, byteCount: Long) {
                        super.write(source, byteCount)
                        sent += byteCount
                        val now = System.currentTimeMillis()
                        if (now - lastReport >= 250) {
                            lastReport = now
                            onProgress(sent)
                        }
                    }
                }
                counting.buffer().use { buffered ->
                    context.contentResolver.openInputStream(upload.uri)?.use { input ->
                        input.source().use { source ->
                            buffered.writeAll(source)
                        }
                    } ?: throw IOException("无法读取所选文件")
                }
                onProgress(sent)
            }
        }

    /**
     * MD5 of the file, streamed through a 4 MB window.
     *
     * Reading the whole file into a `ByteArray` would put a 40 MB FLAC plus a
     * copy of it on the heap at once — the difference between "uploads" and
     * "OOMs on a mid-range device".
     */
    private data class Hashed(val md5: ByteArray, val size: Long)

    private suspend fun md5Of(upload: Upload): Hashed = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("MD5")
        var total = 0L
        context.contentResolver.openInputStream(upload.uri)?.use { input ->
            val buf = ByteArray(4 * 1024 * 1024)
            var read = input.read(buf)
            while (read != -1) {
                digest.update(buf, 0, read)
                total += read
                read = input.read(buf)
            }
        } ?: throw IOException("无法读取所选文件")
        Hashed(digest.digest(), total)
    }

    companion object {
        private const val TAG = "CloudDrive"
    }
}
