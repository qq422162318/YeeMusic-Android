package com.yeemusic.android.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.yeemusic.android.api.Song
import com.yeemusic.android.player.CloudDrive
import com.yeemusic.android.player.CloudDrive.UploadState
import com.yeemusic.android.player.DownloadManager.DownloadedTrack
import com.yeemusic.android.ui.AppActions
import com.yeemusic.android.ui.components.CoverImage
import com.yeemusic.android.ui.components.EmptyView
import com.yeemusic.android.ui.components.ErrorView
import com.yeemusic.android.ui.components.currentSongId
import com.yeemusic.android.ui.components.formatBytes
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DownloadsScreen(actions: AppActions, onBack: () -> Unit) {
    var tracks by remember { mutableStateOf<List<DownloadedTrack>?>(null) }
    var songs by remember { mutableStateOf<Map<Long, Song>>(emptyMap()) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var used by remember { mutableLongStateOf(0L) }
    var streamCache by remember { mutableLongStateOf(0L) }
    val scope = rememberCoroutineScope()
    val currentId = actions.currentSongId()
    val context = LocalContext.current

    // Per-track cloud-upload progress. The row shows a status line (and a
    // cancel button) only while an entry exists here; entries are dropped once
    // the upload settles so the row returns to its normal look.
    val uploadStates = remember { mutableStateMapOf<Long, UploadState>() }
    val uploadJobs = remember { mutableStateMapOf<Long, Job>() }

    // The user-bound download folder (SAF tree uri), or null for the app-private
    // default. Mirrors actions.downloads.hasBoundFolder so the header can label
    // where new downloads will land.
    var boundDir by remember { mutableStateOf<String?>(null) }

    // SAF folder picker. Persisting read+write on the tree lets downloads land
    // in the chosen folder across reboots without any storage permission.
    val folderPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        if (treeUri == null) return@rememberLauncherForActivityResult
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
        val uriString = treeUri.toString()
        actions.downloads.setBoundFolder(uriString)
        boundDir = uriString
        scope.launch {
            actions.settings.setDownloadDirUri(uriString)
            load()
        }
    }

    /** Reverts to the app-private default download folder. */
    fun unbindFolder() {
        actions.downloads.setBoundFolder(null)
        boundDir = null
        scope.launch {
            actions.settings.setDownloadDirUri(null)
            load()
        }
    }

    /** Pushes one downloaded track into the NetEase cloud drive. */
    fun pushToCloud(track: DownloadedTrack) {
        if (uploadJobs.containsKey(track.songId)) return
        val upload = CloudDrive.Upload(
            uri = track.uri,
            name = track.name,
            sizeBytes = track.sizeBytes,
        )
        uploadStates[track.songId] = UploadState.Hashing(upload)
        val job = scope.launch {
            actions.cloud.upload(upload).collect { state ->
                uploadStates[track.songId] = state
            }
        }
        uploadJobs[track.songId] = job
        job.invokeOnCompletion {
            uploadJobs.remove(track.songId)
            val state = uploadStates[track.songId]
            when (state) {
                is UploadState.Done -> {
                    Toast.makeText(
                        context,
                        "已上传「${track.name}」到网盘",
                        Toast.LENGTH_SHORT,
                    ).show()
                    scope.launch {
                        delay(2500)
                        if (uploadStates[track.songId] is UploadState.Done) {
                            uploadStates.remove(track.songId)
                        }
                    }
                }
                is UploadState.Failed -> Toast.makeText(
                    context,
                    "上传失败：${state.message}",
                    Toast.LENGTH_SHORT,
                ).show()
                else -> Unit
            }
        }
    }

    /** Pushes every downloaded track, one at a time (CloudDrive serialises). */
    fun pushAllToCloud() {
        tracks.orEmpty().forEach { pushToCloud(it) }
    }

    fun load() {
        loading = true
        error = null
        scope.launch {
            try {
                boundDir = actions.settings.getDownloadDirUri()
                val list = actions.downloads.list()
                tracks = list
                used = list.sumOf { it.sizeBytes }
                streamCache = runCatching { actions.downloads.streamCacheSize(actions.player.streamCacheDirectory) }.getOrDefault(0L)
                songs = if (list.isEmpty()) emptyMap()
                else runCatching { actions.musicApi.songDetail(list.map { it.songId }) }
                    .getOrDefault(emptyList()).associateBy { it.id }
            } catch (e: Exception) {
                error = e.message ?: "加载失败"
            } finally {
                loading = false
            }
        }
    }

    LaunchedEffect(Unit) { load() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("下载", style = MaterialTheme.typography.titleLarge) },
                navigationIcon = {
                    IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
            )
        },
    ) { padding ->
        when {
            loading -> {
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }

            error != null -> ErrorView(error!!, onRetry = { load() }, modifier = Modifier.padding(padding))

            else -> {
                val list = tracks.orEmpty()
                val playableSongs = list.map { track ->
                    (songs[track.songId] ?: Song(id = track.songId, name = "本地文件 ${track.songId}"))
                        .copy(path = track.playableUri)
                }
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Column(Modifier.padding(14.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Filled.Storage,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(22.dp),
                                    )
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text("离线歌曲 · ${list.size} 首", style = MaterialTheme.typography.titleSmall)
                                        Text(
                                            "占用 ${formatBytes(used)} · 在线缓存 ${formatBytes(streamCache)}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                Spacer(Modifier.height(8.dp))
                                // Manual download-folder binding (SAF). Picking a
                                // folder persists read+write, so downloads land in
                                // it across reboots with no storage permission.
                                val folderLabel = boundDir?.let { Uri.parse(it).lastPathSegment ?: it }
                                    ?.removePrefix("primary:")?.removePrefix("raw:")
                                    ?: "应用私有目录（默认）"
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(
                                        Icons.Filled.FolderOpen,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(20.dp),
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "下载保存到",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            folderLabel,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.primary,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    TextButton(onClick = { folderPicker.launch(null) }) { Text("绑定文件夹") }
                                    if (boundDir != null) {
                                        TextButton(onClick = { unbindFolder() }) { Text("恢复默认") }
                                    }
                                }
                                Spacer(Modifier.height(4.dp))
                                Row {
                                    TextButton(
                                        onClick = { pushAllToCloud() },
                                        enabled = list.isNotEmpty(),
                                    ) {
                                        Icon(Icons.Filled.CloudUpload, contentDescription = null, modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("上传到网盘")
                                    }
                                    TextButton(onClick = { load() }) { Text("刷新") }
                                    TextButton(onClick = {
                                        scope.launch {
                                            actions.downloads.clearDownloads()
                                            load()
                                        }
                                    }) { Text("清空下载") }
                                    TextButton(onClick = {
                                        scope.launch {
                                            actions.clearStreamCache()
                                            actions.downloads.trimToLimit()
                                            load()
                                        }
                                    }) { Text("清理缓存") }
                                }
                            }
                        }
                    }

                    if (list.isEmpty()) {
                        item { EmptyView("还没有下载的歌曲，长按歌曲选择「下载」") }
                    } else {
                        items(list, key = { it.songId.toString() }) { track ->
                            val song = songs[track.songId]
                            val isCurrent = currentId == track.songId
                            val uploadState = uploadStates[track.songId]
                            Surface(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                                shape = RoundedCornerShape(10.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                onClick = {
                                    val playable = playableSongs.first { it.id == track.songId }
                                    actions.playSong(playable, playableSongs)
                                },
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(10.dp)) {
                                    CoverImage(song?.coverUrl, size = 44, label = song?.name ?: track.songId.toString())
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            song?.name ?: "本地文件 ${track.songId}",
                                            maxLines = 1,
                                            style = MaterialTheme.typography.bodyLarge,
                                            color = if (isCurrent) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.onSurface,
                                        )
                                        Text(
                                            song?.artistsText ?: track.ext.uppercase(),
                                            maxLines = 1,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        Text(
                                            formatBytes(track.sizeBytes),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.outline,
                                        )
                                        when (val st = uploadState) {
                                            is UploadState.Hashing -> Text(
                                                "正在上传到网盘…",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                            is UploadState.Uploading -> {
                                                val pct = if (track.sizeBytes > 0) {
                                                    (st.uploadedBytes * 100 / track.sizeBytes).coerceIn(0, 100)
                                                } else 0
                                                Text(
                                                    "上传到网盘 $pct%",
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = MaterialTheme.colorScheme.primary,
                                                )
                                                Spacer(Modifier.height(3.dp))
                                                LinearProgressIndicator(
                                                    progress = {
                                                        if (track.sizeBytes > 0) {
                                                            (st.uploadedBytes.toFloat() / track.sizeBytes).coerceIn(0f, 1f)
                                                        } else 0f
                                                    },
                                                    modifier = Modifier.fillMaxWidth(),
                                                )
                                            }
                                            is UploadState.Done -> Text(
                                                "已上传到网盘",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                            is UploadState.Failed -> Text(
                                                "上传失败：${st.message}",
                                                style = MaterialTheme.typography.labelSmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                            else -> Unit
                                        }
                                    }
                                    // Upload / cancel toggle. While a track is in
                                    // flight the cloud button becomes a cancel so
                                    // a bad upload (or an accidental tap on the
                                    // whole-list button) can be stopped.
                                    if (uploadState is UploadState.Hashing || uploadState is UploadState.Uploading) {
                                        IconButton(onClick = {
                                            uploadJobs.remove(track.songId)?.cancel()
                                            uploadStates.remove(track.songId)
                                        }) {
                                            Icon(
                                                Icons.Filled.Close,
                                                contentDescription = "取消上传",
                                                tint = MaterialTheme.colorScheme.outline,
                                            )
                                        }
                                    } else {
                                        IconButton(
                                            onClick = { pushToCloud(track) },
                                            enabled = uploadState !is UploadState.Done,
                                        ) {
                                            Icon(
                                                Icons.Filled.CloudUpload,
                                                contentDescription = "上传到网盘",
                                                tint = if (uploadState is UploadState.Done) MaterialTheme.colorScheme.primary
                                                else MaterialTheme.colorScheme.onSurfaceVariant,
                                            )
                                        }
                                    }
                                    IconButton(onClick = {
                                        scope.launch {
                                            actions.downloads.delete(track)
                                            load()
                                        }
                                    }) {
                                        Icon(
                                            Icons.Filled.Delete,
                                            contentDescription = "删除",
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                }
                            }
                        }
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }
}
