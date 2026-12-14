package io.github.twitterarchiver.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import coil3.compose.AsyncImage
import io.github.twitterarchiver.R
import io.github.twitterarchiver.data.Config
import io.github.twitterarchiver.data.GlobalPost
import io.github.twitterarchiver.data.IndexAccount
import io.github.twitterarchiver.data.NetworkState
import io.github.twitterarchiver.data.Tweet
import io.github.twitterarchiver.ui.components.Avatar
import io.github.twitterarchiver.ui.components.GlobalPostCard
import io.github.twitterarchiver.ui.components.SearchResultRow
import io.github.twitterarchiver.util.DateUtil
import io.github.twitterarchiver.util.LinkUtil
import io.github.twitterarchiver.util.MediaUtil
import io.github.twitterarchiver.viewmodel.GlobalTimelineViewModel
import io.github.twitterarchiver.viewmodel.ReaderViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 原生个人推文页（照搬 reader.html 的结构与交互）：
 * 账号头 + 吸顶(搜索框+推文/回复Tab) + 日期树(年→月→日,带每天数量) + 无限滚动。
 * 引用/转推折叠、展开回复链、置顶推文均对齐 reader。
 */

private fun localDayOf(t: Tweet): String = DateUtil.localDateOf(t.epochMs, t.timestamp)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun AccountFeedScreen(
    repo: String,
    account: String,
    displayName: String,
    onImageClick: (List<String>, Int) -> Unit,
    externalListState: androidx.compose.foundation.lazy.LazyListState? = null,
    readerVm: ReaderViewModel = viewModel(key = "reader/$repo/$account"),
    globalVm: GlobalTimelineViewModel = viewModel(),
    bookmarkVm: io.github.twitterarchiver.viewmodel.BookmarkViewModel = viewModel()
) {
    val state by readerVm.state.collectAsStateWithLifecycle()
    val threadRevision by globalVm.threadRevision.collectAsStateWithLifecycle()
    val bookmarks by bookmarkVm.bookmarks.collectAsStateWithLifecycle()
    var tab by remember { mutableIntStateOf(0) } // 0=推文 1=回复
    val listState = externalListState ?: rememberLazyListState()
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    var showDateTree by remember { mutableStateOf(false) }
    var jumpTweetId by remember(repo, account) { mutableStateOf<String?>(null) }
    var query by remember(repo, account) { mutableStateOf("") }

    LaunchedEffect(repo, account) { readerVm.load(repo, account) }

    val idxAccount = remember(repo, account, displayName, state.profile) {
        IndexAccount(
            r = repo, a = account,
            u = state.profile.username.ifBlank { "@$account" },
            n = state.profile.name.ifBlank { displayName },
            av = state.profile.avatar.substringAfterLast('/')
        )
    }

    val replyCountMap = remember(state.allTweets) {
        val map = HashMap<String, Int>()
        for (t in state.allTweets) {
            if (!t.isVirtual && t.isReply && t.conversationId.isNotBlank()) {
                map[t.conversationId] = (map[t.conversationId] ?: 0) + 1
            }
        }
        map
    }

    val pinnedId = state.profile.pinned
    val feed = remember(state.allTweets, state.visibleTweets, tab, pinnedId,
        state.searchQuery, state.activeDay, state.ascending) {
        val base = if (state.searchQuery.isNotBlank() || state.activeDay != null)
            state.visibleTweets else state.allTweets
        val filtered = base.filter { t ->
            t.hasFile && !t.isVirtual && if (tab == 0) !t.isReply else t.isReply
        }.let { list ->
            list.sortedWith(
                DateUtil
                .timeComparator(state.ascending) { it.epochMs })
        }
        if (tab == 0) {
            val pin = filtered.filter { it.tweetId == pinnedId || it.isPinned }
            val rest = filtered.filter { !(it.tweetId == pinnedId || it.isPinned) }
            if (pin.isNotEmpty()) pin + rest else filtered
        } else filtered
    }

    val emptyTree = remember {
        sortedMapOf<String, java.util.TreeMap<String, java.util.TreeMap<String, Int>>>(
            compareByDescending { it })
    }
    val dateTree by produceState(emptyTree, state.allTweets, tab) {
        value = withContext(Dispatchers.Default) {
            val src = state.allTweets.filter { it.hasFile && !it.isVirtual &&
                if (tab == 0) !it.isReply else it.isReply }
            val tree = sortedMapOf<String, java.util.TreeMap<String, java.util.TreeMap<String, Int>>>(compareByDescending { it })
            for (t in src) {
                val parts = localDayOf(t).split("-")
                if (parts.size != 3) continue
                val (y, m, d) = parts
                val yMap = tree.getOrPut(y) { java.util.TreeMap(compareByDescending { it }) }
                val mMap = yMap.getOrPut(m) { java.util.TreeMap(compareByDescending { it }) }
                mMap[d] = (mMap[d] ?: 0) + 1
            }
            tree
        }
    }

    val headerCount = 2
    val dateToIndex by produceState(emptyMap<String, Int>(), feed) {
        value = withContext(Dispatchers.Default) {
            val map = HashMap<String, Int>()
            feed.forEachIndexed { i, t ->
                val ld = localDayOf(t)
                if (ld.isNotBlank() && !map.containsKey(ld)) map[ld] = i + headerCount
            }
            map
        }
    }

    val refreshContext = androidx.compose.ui.platform.LocalContext.current
    LaunchedEffect(state.refreshError) {
        state.refreshError?.let {
            android.widget.Toast.makeText(refreshContext, it, android.widget.Toast.LENGTH_SHORT).show()
            readerVm.clearRefreshError()
        }
    }

    val ptrState = androidx.compose.material3.pulltorefresh.rememberPullToRefreshState()

    androidx.compose.material3.pulltorefresh.PullToRefreshBox(
        isRefreshing = state.refreshing,
        onRefresh = {
            NetworkState.clearFailed()
            readerVm.load(repo, account, forceRefresh = true)
        },
        state = ptrState,
        indicator = {
            androidx.compose.material3.pulltorefresh.PullToRefreshDefaults.Indicator(
                state = ptrState,
                isRefreshing = state.refreshing,
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .statusBarsPadding()
            )
        },
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
    ) {
        val statusBarH = androidx.compose.foundation.layout.WindowInsets.statusBars
            .asPaddingValues().calculateTopPadding()
    LaunchedEffect(jumpTweetId, feed) {
        val id = jumpTweetId ?: return@LaunchedEffect
        val idx = feed.indexOfFirst { it.tweetId == id }
        if (idx >= 0) {
            listState.scrollToItem(idx + 2)
            jumpTweetId = null
        }
    }

        LazyColumn(Modifier.fillMaxSize(), state = listState) {
            item {
                ProfileHeader(state.profile, repo, account, displayName,
                    showHamburger = true, onHamburger = { showDateTree = true })
            }
            stickyHeader {
                val stuck by remember {
                    androidx.compose.runtime.derivedStateOf { listState.firstVisibleItemIndex >= 1 }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .background(MaterialTheme.colorScheme.background)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (stuck) {
                            HamburgerIcon(
                                onBanner = false,
                                modifier = Modifier.clickable { showDateTree = true })
                            Spacer(Modifier.width(10.dp))
                        }
                        SearchInner(
                            value = query,
                            onValueChange = { query = it; readerVm.search(it) },
                            onClear = { query = ""; readerVm.search("") },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(Modifier.fillMaxWidth()) {
                        TabBtn(stringResource(R.string.tweets), tab == 0, Modifier.weight(1f)) { tab = 0 }
                        TabBtn(stringResource(R.string.replies), tab == 1, Modifier.weight(1f)) { tab = 1 }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 10.dp, top = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            when {
                                state.searchQuery.isNotBlank() -> stringResource(R.string.feed_searching, state.searchQuery.trim())
                                state.activeDay != null -> state.activeDay!!
                                else -> stringResource(R.string.feed_04)
                            },
                            fontSize = 14.sp, fontWeight = FontWeight.Bold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .clickable { showDateTree = true }
                        )
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .clickable { readerVm.toggleSort() }
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(if (state.ascending) "↑" else "↓", fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(5.dp))
                            Text(if (state.ascending) stringResource(R.string.feed_03) else stringResource(R.string.feed_02), fontSize = 13.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f))
                }
            }
            when {
                state.loading -> item {
                    Box(Modifier
                        .fillMaxWidth()
                        .padding(40.dp), Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                feed.isEmpty() -> item {
                    Box(Modifier
                        .fillMaxWidth()
                        .padding(40.dp), Alignment.Center) {
                        Text(stringResource(R.string.empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                state.searchQuery.isNotBlank() -> {
                    item {
                        Text(
                            stringResource(R.string.feed_found, feed.size),
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 10.dp)
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.08f))
                    }
                    items(feed, key = { it.tweetId }) { t ->
                        SearchResultRow(
                            date = localDayOf(t),
                            time = DateUtil.localTimeOf(t.epochMs, t.timestamp),
                            text = t.text.ifBlank { t.bodyText },
                            keyword = state.searchQuery.trim(),
                            onClick = {
                                query = ""
                                readerVm.search("")
                                readerVm.selectDay(localDayOf(t))
                                jumpTweetId = t.tweetId
                            }
                        )
                    }
                }
                else -> items(feed, key = { it.tweetId }) { t ->
                    val isPin = tab == 0 && (t.tweetId == pinnedId || t.isPinned)
                    if (isPin) {
                        Text(stringResource(R.string.feed_05), fontSize = 12.sp, fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.padding(start = 14.dp, top = 8.dp))
                    }
                    val gp = t.toGlobalPost(idxAccount, replyCountMap[t.tweetId] ?: 0)
                    GlobalPostCard(
                        post = gp,
                        onAvatarClick = { },
                        onImageClick = onImageClick,
                        threadRevision = threadRevision,
                        loadThread = { globalVm.loadThread(it) },
                        isBookmarked = bookmarks.any { b -> b.tweetId == gp.tweetId },
                        onBookmark = {
                            if (bookmarks.any { b -> b.tweetId == gp.tweetId }) {
                                bookmarkVm.remove(gp.tweetId)
                            } else {
                                bookmarkVm.add(io.github.twitterarchiver.data.Bookmark(
                                    tweetId = gp.tweetId,
                                    repo = gp.account.r,
                                    account = gp.account.a,
                                    authorName = gp.account.n,
                                    text = gp.text,
                                    date = gp.displayDate
                                ))
                            }
                        }
                    )
                    HorizontalDivider(color = MaterialTheme.colorScheme.onBackground.copy(alpha = 0.05f))
                }
            }
        }

        Box(
            Modifier
                .fillMaxWidth()
                .height(statusBarH)
                .background(MaterialTheme.colorScheme.background))

    }

    if (showDateTree) {
        DateTreeSheet(
            tree = dateTree,
            activeDay = state.activeDay,
            onPick = { day ->
                showDateTree = false
                dateToIndex[day]?.let { idx -> scope.launch { listState.scrollToItem(idx) } }
            },
            onClear = {
                showDateTree = false
                readerVm.selectDay(null)
                scope.launch { listState.scrollToItem(0) }
            },
            onDismiss = { showDateTree = false }
        )
    }
}

@Composable
private fun HamburgerIcon(onBanner: Boolean, modifier: Modifier = Modifier) {
    Column(
        modifier.size(24.dp),
        verticalArrangement = Arrangement.spacedBy(3.5.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(4.dp))
        repeat(3) {
            if (onBanner) {
                Box(Modifier
                    .width(17.dp)
                    .height(2.dp)) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(2.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(Color.Black.copy(alpha = 0.45f)))
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(1.5.dp)
                            .clip(RoundedCornerShape(1.dp))
                            .background(Color.White.copy(alpha = 0.95f)))
                }
            } else {
                Box(
                    Modifier
                        .width(17.dp)
                        .height(1.5.dp)
                        .clip(RoundedCornerShape(1.dp))
                        .background(MaterialTheme.colorScheme.onSurfaceVariant))
            }
        }
    }
}

@Composable
private fun SearchInner(
    value: String,
    onValueChange: (String) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier
            .height(40.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(MaterialTheme.colorScheme.onBackground.copy(alpha = 0.06f))
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("🔍", fontSize = 13.sp)
        Spacer(Modifier.width(8.dp))
        Box(Modifier.weight(1f)) {
            BasicTextField(
                value = value, onValueChange = onValueChange, singleLine = true,
                textStyle = LocalTextStyle.current.copy(
                    color = MaterialTheme.colorScheme.onBackground, fontSize = 14.sp),
                cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                modifier = Modifier.fillMaxWidth()
            ) { inner ->
                if (value.isEmpty()) Text(stringResource(R.string.feed_01), fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                inner()
            }
        }
        if (value.isNotEmpty()) {
            Spacer(Modifier.width(6.dp))
            Box(
                Modifier
                    .size(22.dp)
                    .clip(CircleShape)
                    .clickable { onClear() },
                Alignment.Center) {
                Icon(
                    Icons.Filled.Close, contentDescription = stringResource(R.string.acct_filter_01),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

@Composable
private fun TabBtn(text: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier
            .clickable { onClick() }
            .padding(top = 11.dp, bottom = 0.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(text, fontSize = 15.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            color = if (selected) MaterialTheme.colorScheme.onBackground
            else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(9.dp))
        if (selected) {
            Box(
                Modifier
                    .width(56.dp)
                    .height(3.dp)
                    .clip(RoundedCornerShape(topStart = 2.dp, topEnd = 2.dp))
                    .background(MaterialTheme.colorScheme.primary))
        } else {
            Spacer(Modifier.height(3.dp))
        }
    }
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun ProfileHeader(
    profile: io.github.twitterarchiver.data.Profile,
    repo: String, account: String, displayName: String,
    @Suppress("SameParameterValue") showHamburger: Boolean = false,
    onHamburger: () -> Unit = {}
) {
    val base = Config.snapshotsBase(repo, account)
    val bannerUrl = if (profile.banner.isNotBlank())
        "$base/${MediaUtil.sanitizeRelPath(profile.banner)}" else null
    val statusBarH = androidx.compose.foundation.layout.WindowInsets.statusBars
        .asPaddingValues().calculateTopPadding()
    Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(statusBarH))
        Box(Modifier.fillMaxWidth()) {
            if (bannerUrl != null) {
                AsyncImage(
                    model = bannerUrl,
                    contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(170.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant))
            } else {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(170.dp)
                        .background(MaterialTheme.colorScheme.surfaceVariant))
            }
            Box(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 14.dp)
                    .offset(y = 50.dp)
                    .size(100.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.background)
                    .padding(3.dp)
            ) {
                Avatar(
                    url = if (profile.avatar.isNotBlank()) "$base/${MediaUtil.sanitizeRelPath(profile.avatar)}" else "",
                    size = 94.dp)
            }
            if (showHamburger) {
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .padding(8.dp)
                        .size(38.dp)
                        .clickable { onHamburger() },
                    contentAlignment = Alignment.Center
                ) {
                    HamburgerIcon(onBanner = true)
                }
            }
        }
        Spacer(Modifier.height(56.dp))
        Column(Modifier.padding(horizontal = 16.dp)) {
            Text(profile.name.ifBlank { displayName }, fontSize = 17.sp,
                fontWeight = FontWeight.ExtraBold, lineHeight = 21.sp,
                color = MaterialTheme.colorScheme.onBackground)
            Text(profile.username.ifBlank { "@$account" }, fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (profile.bio.isNotBlank()) {
                val bioAnnotated = buildBioAnnotated(profile.bio,
                    MaterialTheme.colorScheme.primary,
                    MaterialTheme.colorScheme.onBackground)
                Text(bioAnnotated, fontSize = 14.sp, lineHeight = 21.sp,
                    modifier = Modifier.padding(top = 10.dp))
            }
            if (profile.location.isNotBlank() || profile.link.isNotBlank()) {
                val metaSize = with(androidx.compose.ui.platform.LocalDensity.current) { 13.dp.toSp() }
                val metaCtx = androidx.compose.ui.platform.LocalContext.current
                val measurer = androidx.compose.ui.text.rememberTextMeasurer()
                val metaStyle = androidx.compose.ui.text.TextStyle(fontSize = metaSize)
                val hasLoc = profile.location.isNotBlank()
                val hasLink = profile.link.isNotBlank()
                val locText = "📍 " + LinkUtil.stripInText(profile.location)

                androidx.compose.foundation.layout.BoxWithConstraints(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                ) {
                    val gap = 12.dp
                    val density = androidx.compose.ui.platform.LocalDensity.current
                    fun widthOf(t: String) = with(density) {
                        measurer.measure(t, metaStyle).size.width.toDp()
                    }
                    val remain = if (hasLoc) maxWidth - widthOf(locText) - gap else maxWidth
                    val wrappedText = "🔗 " + LinkUtil.display(profile.link)
                    val sameLine = hasLoc && hasLink &&
                        remain >= widthOf(wrappedText) + widthOf("a")

                    val link = @Composable { mod: Modifier ->
                        Text(
                            if (sameLine) "🔗 " + LinkUtil.display(profile.link, Int.MAX_VALUE)
                            else wrappedText,
                            fontSize = metaSize,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = mod.clickable {
                                runCatching {
                                    metaCtx.startActivity(android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        LinkUtil.openUrl(profile.link).toUri()))
                                }
                            }
                        )
                    }
                    val loc = @Composable {
                        Text(locText, fontSize = metaSize,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }

                    if (sameLine) {
                        Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                            loc()
                            link(Modifier.widthIn(max = remain))
                        }
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (hasLoc) loc()
                            if (hasLink) link(Modifier)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DateTreeSheet(
    tree: Map<String, java.util.TreeMap<String, java.util.TreeMap<String, Int>>>,
    activeDay: String?,
    onPick: (String) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit
) {
    androidx.compose.material3.ModalBottomSheet(onDismissRequest = onDismiss) {
        LazyColumn(Modifier
            .fillMaxWidth()
            .height(480.dp)) {
            item {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.date_tree_04), fontSize = 15.sp, fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f))
                    if (activeDay != null) {
                        Text(stringResource(R.string.date_tree_07), fontSize = 12.sp, color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.clickable { onClear() })
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
            }
            tree.forEach { (year, months) ->
                item {
                    var yearOpen by remember(year) { mutableStateOf(true) }
                    Column {
                        Row(Modifier
                            .fillMaxWidth()
                            .clickable { yearOpen = !yearOpen }
                            .padding(horizontal = 16.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(if (yearOpen) "▼" else "▶", fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.date_year, year), fontSize = 15.sp, fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurface)
                        }
                        AnimatedVisibility(visible = yearOpen) {
                            Column {
                                months.forEach { (month, days) ->
                                    MonthNode(year, month, days, activeDay, onPick)
                                }
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
                }
            }
            item { Spacer(Modifier.height(30.dp)) }
        }
    }
}

@Composable
private fun MonthNode(
    year: String, month: String, days: java.util.TreeMap<String, Int>,
    activeDay: String?, onPick: (String) -> Unit
) {
    var open by remember(year, month) { mutableStateOf(false) }
    Column {
        Row(Modifier
            .fillMaxWidth()
            .clickable { open = !open }
            .padding(start = 28.dp, end = 16.dp, top = 9.dp, bottom = 9.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(if (open) "▼" else "▶", fontSize = 9.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.date_month, month), fontSize = 14.sp, fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        AnimatedVisibility(visible = open) {
            Column {
                days.forEach { (day, count) ->
                    val full = "$year-$month-$day"
                    val active = activeDay == full
                    Row(Modifier
                        .fillMaxWidth()
                        .clickable { onPick(full) }
                        .background(if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.1f) else Color.Transparent)
                        .padding(start = 42.dp, end = 16.dp, top = 7.dp, bottom = 7.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.date_day, day), fontSize = 14.sp,
                            color = if (active) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurface,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.weight(1f))
                        Box(
                            Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f))
                                .padding(horizontal = 8.dp, vertical = 2.dp)) {
                            Text("$count", fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

private fun Tweet.toGlobalPost(account: IndexAccount, replyCount: Int): GlobalPost {
    return GlobalPost(
        acctIndex = 0,
        text = bodyText.ifBlank { text },
        tweetId = tweetId,
        time = timestamp,
        media = (images + wantedVideos + embeddedVideos)
            .map { it.substringAfterLast('/') }
            .distinct(),
        replyCount = replyCount,
        hasQuote = hasQuoted,
        account = account
    )
}

private fun buildBioAnnotated(
    bio: String,
    accent: Color,
    normal: Color
): androidx.compose.ui.text.AnnotatedString {
    return androidx.compose.ui.text.buildAnnotatedString {
        val regex = Regex("(@[A-Za-z0-9_]+)|(${LinkUtil.URL_IN_TEXT.pattern})")
        var last = 0
        for (m in regex.findAll(bio)) {
            val start = m.range.first
            val end = m.range.last + 1
            if (start > last) {
                withStyle(androidx.compose.ui.text.SpanStyle(color = normal)) {
                    append(bio.substring(last, start))
                }
            }
            val seg = bio.substring(start, end)
            withStyle(androidx.compose.ui.text.SpanStyle(color = accent)) {
                append(if (seg.startsWith("http", true)) LinkUtil.stripPrefix(seg) else seg)
            }
            last = end
        }
        if (last < bio.length) {
            withStyle(androidx.compose.ui.text.SpanStyle(color = normal)) {
                append(bio.substring(last))
            }
        }
    }
}
