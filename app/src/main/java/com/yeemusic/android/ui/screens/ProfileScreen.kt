package com.yeemusic.android.ui.screens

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.yeemusic.android.api.Playlist
import com.yeemusic.android.api.User
import com.yeemusic.android.api.UserSubCountResp
import com.yeemusic.android.ui.AppActions
import com.yeemusic.android.ui.cache.TimedCache
import com.yeemusic.android.ui.components.CoverImage
import com.yeemusic.android.ui.components.compactCount
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Cached profile-tab data, scoped to its account and kept for 30 minutes. */
private data class ProfileData(
    val userId: Long,
    val user: User,
    val playlists: List<Playlist>,
    val subCount: UserSubCountResp?,
    val likedCount: Long,
)

private val profileCache = TimedCache<ProfileData>()

private suspend fun <T> profileApiCall(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Result.failure(e)
    }

private suspend fun profileIsCurrentAccount(actions: AppActions, userId: Long): Boolean =
    combine(actions.settings.loggedIn, actions.settings.userId) { loggedIn, currentId ->
        loggedIn && currentId == userId
    }.first()

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProfileScreen(
    actions: AppActions,
    onPlaylist: (Long) -> Unit,
    onLiked: () -> Unit,
    onSettings: () -> Unit,
    onLogin: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val auth by remember(actions.settings) {
        combine(actions.settings.loggedIn, actions.settings.userId) { loggedIn, userId ->
            loggedIn to userId
        }
    }.collectAsState(initial = null)

    var user by remember { mutableStateOf<User?>(null) }
    var playlists by remember { mutableStateOf<List<Playlist>>(emptyList()) }
    var subCount by remember { mutableStateOf<UserSubCountResp?>(null) }
    var likedCount by remember { mutableLongStateOf(0L) }
    var loading by remember { mutableStateOf(true) }
    var refreshing by remember { mutableStateOf(false) }
    var refreshGeneration by remember { mutableLongStateOf(0L) }
    var handledRefreshGeneration by remember { mutableLongStateOf(0L) }
    var error by remember { mutableStateOf<String?>(null) }
    var createSheet by remember { mutableStateOf(false) }
    var editSheet by remember { mutableStateOf(false) }

    fun show(data: ProfileData) {
        user = data.user
        playlists = data.playlists
        subCount = data.subCount
        likedCount = data.likedCount
    }

    LaunchedEffect(auth, refreshGeneration) {
        val state = auth ?: return@LaunchedEffect
        val (loggedIn, userId) = state
        val isManualRefresh = refreshGeneration != handledRefreshGeneration
        if (!loggedIn || userId <= 0L) {
            profileCache.clear()
            user = null
            playlists = emptyList()
            subCount = null
            likedCount = 0L
            loading = false
            refreshing = false
            error = null
            handledRefreshGeneration = refreshGeneration
            return@LaunchedEffect
        }

        val cachedSnapshot = profileCache.peek()
        val cached = cachedSnapshot?.takeIf { it.userId == userId }
        if (cachedSnapshot != null && cached == null) {
            // The account changed without passing through the logout button.
            // Drop the old snapshot before rendering or refreshing the new one.
            profileCache.clear()
        }
        if (cached != null) {
            show(cached)
            loading = false
            error = null
            if (profileCache.get() != null && !isManualRefresh) {
                handledRefreshGeneration = refreshGeneration
                return@LaunchedEffect
            }
        } else {
            user = null
            playlists = emptyList()
            subCount = null
            likedCount = 0L
            loading = true
        }

        refreshing = cached != null
        error = null
        try {
            val freshUser = profileApiCall { actions.musicApi.userDetail(userId) }.getOrNull()
            if (freshUser == null) {
                if (profileIsCurrentAccount(actions, userId)) {
                    error = if (cached != null) "刷新失败，保留上次资料" else "账号信息加载失败，请重试"
                }
                return@LaunchedEffect
            }
            val freshPlaylists = profileApiCall { actions.musicApi.userPlaylists(userId) }
                .getOrDefault(cached?.playlists.orEmpty())
            val freshSubCount = profileApiCall { actions.musicApi.userSubCount(userId) }
                .getOrNull() ?: cached?.subCount
            val freshLikedCount = profileApiCall { actions.musicApi.likedSongIds(userId).size.toLong() }
                .getOrDefault(cached?.likedCount ?: 0L)

            if (!profileIsCurrentAccount(actions, userId)) return@LaunchedEffect
            val fresh = ProfileData(userId, freshUser, freshPlaylists, freshSubCount, freshLikedCount)
            profileCache.put(fresh)
            show(fresh)
            actions.refreshLiked()
        } finally {
            if (currentCoroutineContext().isActive) {
                loading = false
                refreshing = false
                handledRefreshGeneration = refreshGeneration
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("账号", style = MaterialTheme.typography.titleLarge)
                        if (user != null) {
                            Text(
                                if (refreshing) "正在同步…" else "资料与歌单",
                                style = MaterialTheme.typography.labelSmall,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onSettings) {
                        Icon(Icons.Filled.Settings, contentDescription = "设置")
                    }
                },
                actions = {
                    if (user != null || auth?.first == true) {
                        IconButton(
                            onClick = {
                                if (!refreshing) refreshGeneration++
                            },
                            enabled = !refreshing,
                        ) {
                            Icon(Icons.Filled.Refresh, contentDescription = "刷新账号信息")
                        }
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = colors.background),
            )
        },
    ) { padding ->
        when {
            loading -> {
                Box(Modifier.fillMaxSize().padding(padding), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }

            user == null -> {
                Column(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Surface(
                        shape = CircleShape,
                        color = colors.primaryContainer,
                        modifier = Modifier.size(84.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                Icons.Filled.LockOpen,
                                contentDescription = null,
                                modifier = Modifier.size(38.dp),
                                tint = colors.onPrimaryContainer,
                            )
                        }
                    }
                    Spacer(Modifier.height(18.dp))
                    Text(
                        if (auth?.first == true) "账号资料暂不可用" else "登录后发现你的音乐世界",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        error ?: "查看歌单、喜欢和个人资料",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(20.dp))
                    if (auth?.first == true) {
                        TextButton(onClick = { refreshGeneration++ }) { Text("重试") }
                    } else {
                        Surface(
                            onClick = onLogin,
                            shape = RoundedCornerShape(20.dp),
                            color = colors.primary,
                        ) {
                            Text(
                                "去登录",
                                modifier = Modifier.padding(horizontal = 28.dp, vertical = 10.dp),
                                color = colors.onPrimary,
                                style = MaterialTheme.typography.titleSmall,
                            )
                        }
                    }
                }
            }

            else -> {
                val u = user ?: return@Scaffold
                LazyColumn(
                    modifier = Modifier.fillMaxSize().padding(padding),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(12.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = colors.surfaceContainer,
                        ) {
                            Column(Modifier.padding(16.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    CoverImage(u.avatarUrl, size = 68, shape = CircleShape, label = u.nickname, avatar = true)
                                    Spacer(Modifier.width(14.dp))
                                    Column(Modifier.weight(1f)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text(
                                                u.nickname,
                                                style = MaterialTheme.typography.titleLarge,
                                                fontWeight = FontWeight.Bold,
                                                modifier = Modifier.weight(1f, fill = false),
                                            )
                                            if (u.isVip) {
                                                Spacer(Modifier.width(7.dp))
                                                Surface(
                                                    shape = RoundedCornerShape(7.dp),
                                                    color = colors.tertiaryContainer,
                                                ) {
                                                    Text(
                                                        "VIP",
                                                        modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = colors.onTertiaryContainer,
                                                    )
                                                }
                                            }
                                        }
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            "Lv.${u.level} · ID ${u.account.id}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                        Text(
                                            u.account.userName.ifBlank { "账号已登录" },
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                    IconButton(onClick = { editSheet = true }) {
                                        Icon(Icons.Filled.Edit, contentDescription = "编辑资料")
                                    }
                                }
                                if (u.signature.isNotBlank()) {
                                    Spacer(Modifier.height(12.dp))
                                    Text(
                                        u.signature,
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = colors.onSurfaceVariant,
                                    )
                                }
                                Spacer(Modifier.height(16.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    StatBox("${u.createPlaylistCount}", "创建歌单", Modifier.weight(1f))
                                    StatBox("${u.followCount}", "关注", Modifier.weight(1f))
                                    StatBox(compactCount(u.followeds.toLong()), "粉丝", Modifier.weight(1f))
                                    StatBox(compactCount(likedCount), "喜欢", Modifier.weight(1f))
                                }
                                Spacer(Modifier.height(12.dp))
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    QuickActionCard(
                                        title = "喜欢的音乐",
                                        subtitle = "${compactCount(likedCount)} 首",
                                        icon = "♥",
                                        modifier = Modifier.weight(1f),
                                        onClick = onLiked,
                                    )
                                    QuickActionCard(
                                        title = "设置",
                                        subtitle = "偏好与播放",
                                        icon = "⚙",
                                        modifier = Modifier.weight(1f),
                                        onClick = onSettings,
                                    )
                                }
                            }
                        }
                    }

                    item {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                        ) {
                            Text(
                                "我创建的歌单 (${playlists.size})",
                                style = MaterialTheme.typography.titleMedium,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = { createSheet = true }) {
                                Icon(Icons.Filled.Add, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text("新建")
                            }
                        }
                    }

                    if (playlists.isEmpty()) {
                        item {
                            Text(
                                "还没有创建歌单",
                                style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 20.dp),
                            )
                        }
                    } else {
                        items(playlists, key = { "pl-${it.id}" }) { pl ->
                            Surface(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                                shape = RoundedCornerShape(10.dp),
                                color = colors.surfaceContainer,
                                onClick = { onPlaylist(pl.id) },
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(10.dp)) {
                                    CoverImage(pl.cover, size = 52, shape = RoundedCornerShape(8.dp), label = pl.nameDisplay)
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(pl.nameDisplay, style = MaterialTheme.typography.bodyLarge, maxLines = 1)
                                        Text(
                                            "${pl.trackCount}首 · ${compactCount(pl.playCount)}次播放",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = colors.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    item { Spacer(Modifier.height(10.dp)) }
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = colors.surfaceContainer,
                            onClick = onSettings,
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                            ) {
                                Text("设置", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                                Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
                            }
                        }
                    }
                    item {
                        Surface(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                            shape = RoundedCornerShape(12.dp),
                            color = colors.surfaceContainer,
                            onClick = {
                                scope.launch {
                                    runCatching { actions.musicApi.logout() }
                                    actions.settings.clearAuth()
                                    profileCache.clear()
                                    actions.refreshLiked()
                                    onLogin()
                                }
                            },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                            ) {
                                Text(
                                    "退出登录",
                                    style = MaterialTheme.typography.bodyLarge,
                                    color = colors.error,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    item { Spacer(Modifier.height(24.dp)) }
                }
            }
        }
    }

    if (createSheet) {
        CreatePlaylistSheet(
            onDismiss = { createSheet = false },
            onCreate = { name ->
                createSheet = false
                scope.launch {
                    runCatching { actions.musicApi.createPlaylist(name) }
                        .onSuccess { refreshGeneration++ }
                }
            },
        )
    }
    if (editSheet) {
        EditProfileSheet(
            initialName = user?.nickname ?: "",
            initialSignature = user?.signature ?: "",
            onDismiss = { editSheet = false },
            onSave = { name, signature ->
                editSheet = false
                scope.launch {
                    runCatching { actions.musicApi.updateUser(name, signature) }
                    refreshGeneration++
                }
            },
        )
    }
}

@Composable
private fun QuickActionCard(
    title: String,
    subtitle: String,
    icon: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.secondaryContainer,
        onClick = onClick,
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
            Text(icon, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
            Spacer(Modifier.height(4.dp))
            Text(title, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            Text(
                subtitle,
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                maxLines = 1,
            )
        }
    }
}

@Composable
private fun StatBox(value: String, label: String, modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(value, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface)
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreatePlaylistSheet(onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var name by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
            Text("新建歌单", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("歌单名称") },
                singleLine = true,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
                enabled = !busy,
            )
            Spacer(Modifier.height(18.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("取消") }
                Spacer(Modifier.width(12.dp))
                TextButton(
                    onClick = {
                        if (name.isBlank() || busy) return@TextButton
                        onCreate(name.trim())
                    },
                    enabled = !busy,
                ) {
                    Text(if (busy) "创建中…" else "创建")
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditProfileSheet(
    initialName: String,
    initialSignature: String,
    onDismiss: () -> Unit,
    onSave: (String, String) -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var name by remember { mutableStateOf(initialName) }
    var signature by remember { mutableStateOf(initialSignature) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
            Text("编辑资料", style = MaterialTheme.typography.titleLarge)
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(
                value = name,
                onValueChange = { name = it.take(20) },
                label = { Text("昵称") },
                singleLine = true,
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(
                value = signature,
                onValueChange = { signature = it.take(100) },
                label = { Text("个性签名") },
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(18.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onDismiss) { Text("取消") }
                Spacer(Modifier.width(12.dp))
                TextButton(onClick = { onSave(name.trim(), signature.trim()) }) { Text("保存") }
            }
        }
    }
}
