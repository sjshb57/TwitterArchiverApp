package io.github.twitterarchiver.data

import io.github.twitterarchiver.R
import io.github.twitterarchiver.util.MediaUtil
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.jvm.javaio.toInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** 统一的网络层：读公开数据 + 带 PAT 的写操作 */
open class GitHubApi {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private val client by lazy {
        HttpClient(OkHttp) {
            engine {
                preconfigured = HttpClients.shared
            }
            install(ContentNegotiation) { json(this@GitHubApi.json) }
            install(HttpTimeout) {
                connectTimeoutMillis = 15_000
                socketTimeoutMillis = 30_000
            }
        }
    }

    private suspend fun getPages(
        url: String,
        block: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {}
    ): io.ktor.client.statement.HttpResponse {
        val resp = client.get(url, block)
        if (!resp.status.isSuccess()) {
            throw java.io.IOException("HTTP ${resp.status.value} $url")
        }
        return resp
    }

    /**
     * 把响应整理成给用户看的错误说明，并读取限流头。
     * 直接拼 bodyAsText() 会把 GitHub 的错误 JSON 原样显示到界面上。
     */
    private suspend fun describeError(resp: io.ktor.client.statement.HttpResponse): String =
        GitHubError.describe(
            status = resp.status.value,
            body = runCatching { resp.bodyAsText() }.getOrDefault(""),
            remaining = resp.headers["X-RateLimit-Remaining"],
            resetEpoch = resp.headers["X-RateLimit-Reset"],
            retryAfter = resp.headers["Retry-After"]
        )

    /** 拉取所有存档账号列表 */
    suspend fun fetchRepos(): List<ArchiveRepo> =
        getPages(Config.reposJsonUrl()).body()

    /** 近期时间线(timeline-recent.json)。成功则落盘，断网时回读本地副本 */
    open suspend fun fetchRecentTimeline(forceNetwork: Boolean = false): Pair<List<IndexAccount>, List<GlobalPost>> =
        withContext(Dispatchers.IO) {
            val cache = AppDirs.root?.let { java.io.File(it, "index_cache/_meta/timeline-recent.json") }
            val epoch = RecentTimelineCache.epoch()
            try {
                val bytes = getPages(Config.timelineRecentUrl()).body<ByteArray>()
                val parsed = parseIndexStream(bytes.inputStream())
                currentCoroutineContext().ensureActive()
                cache?.let { RecentTimelineCache.write(epoch, it, bytes) }
                parsed
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (forceNetwork) throw e
                val local = cache?.takeIf { it.isFile }
                    ?.let { f -> runCatching { parseIndexStream(f.inputStream()) }.getOrNull() }
                local ?: throw e
            }
        }

    suspend fun fetchFreshTimelineAccounts(): List<IndexAccount> = withContext(Dispatchers.IO) {
        val input = getPages(Config.timelineRecentUrl()).bodyAsChannel().toInputStream()
        android.util.JsonReader(input.reader(Charsets.UTF_8)).use { reader ->
            var accounts: List<IndexAccount>? = null
            var hasPosts = false
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "accts" -> {
                        check(accounts == null) { "Duplicate account table" }
                        accounts = readAccounts(reader)
                    }
                    "posts" -> {
                        check(!hasPosts && reader.peek() == android.util.JsonToken.BEGIN_ARRAY)
                        hasPosts = true
                        reader.skipValue()
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            check(hasPosts && reader.peek() == android.util.JsonToken.END_DOCUMENT)
            requireNotNull(accounts) { "Missing account table" }
        }
    }

    /**
     * 取分片清单。网络失败时回退到本地副本，冷启动断网也能进全站页。
     */
    open suspend fun fetchGlobalMeta(forceNetwork: Boolean = false): GlobalIndexMeta = withContext(Dispatchers.IO) {
        try {
            val text = getPages(Config.globalIndexMetaUrl()).bodyAsText()
            val parsed = parseGlobalMeta(text)
            currentCoroutineContext().ensureActive()
            try { GlobalIndexStore.writeMetaRaw(text) } catch (e: Exception) {
                android.util.Log.w("GitHubApi", "Global meta cache write failed", e)
            }
            parsed
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (forceNetwork) throw e
            parseGlobalMeta(GlobalIndexStore.readMetaRaw() ?: throw e)
        }
    }

    /**
     * 取一个月度分片。onlyLocal 时没有匹配的副本就返回 null，由调用方尝试旧快照。
     */
    open suspend fun fetchGlobalShard(
        shard: GlobalShard,
        accounts: List<IndexAccount>,
        expectedGeneration: Long = GlobalIndexStore.generation(shard.month),
        onlyLocal: Boolean = false,
        onProgress: ((Long) -> Unit)? = null
    ): List<GlobalPost>? = withContext(Dispatchers.IO) {
        val snapshot = GlobalIndexStore.readSnapshot(shard.month)
        val cached = snapshot?.takeIf { it.first.shard.hash == shard.hash && it.second.size.toLong() == shard.bytes }?.second
            ?: GlobalIndexStore.legacyFreshBytes(shard)
        if (onlyLocal && cached == null) return@withContext null
        val bytes = cached ?: run {
            val out = java.io.ByteArrayOutputStream(shard.bytes.coerceIn(8192L, 1048576L).toInt())
            getPages(Config.globalIndexShardUrl(shard.month)).bodyAsChannel().toInputStream().use { stream ->
                val buf = ByteArray(64 * 1024)
                var read = stream.read(buf)
                while (read >= 0) {
                    currentCoroutineContext().ensureActive()
                    out.write(buf, 0, read)
                    onProgress?.invoke(out.size().toLong())
                    read = stream.read(buf)
                }
            }
            val fresh = out.toByteArray()
            if (fresh.size.toLong() != shard.bytes || GlobalIndexStore.hashOf(fresh) != shard.hash) {
                throw java.io.IOException("分片 ${shard.month} 内容校验失败，可能下载不完整")
            }
            fresh
        }
        onProgress?.invoke(bytes.size.toLong())
        val posts = parsePostsStream(bytes.inputStream(), accounts)
        if (posts.size != shard.count) throw java.io.IOException("分片 ${shard.month} 条数校验失败")
        currentCoroutineContext().ensureActive()
        if (cached == null || snapshot?.first != ShardSnapshot(shard, accounts)) {
            GlobalIndexStore.writeShard(shard, accounts, bytes, expectedGeneration)
        }
        posts
    }

    internal suspend fun fetchStaleGlobalShard(month: String): List<GlobalPost>? = withContext(Dispatchers.IO) {
        val (snapshot, bytes) = GlobalIndexStore.readSnapshot(month) ?: return@withContext null
        parsePostsStream(bytes.inputStream(), snapshot.accounts).takeIf { it.size == snapshot.shard.count }
    }

    /**
     * 流式解析 search-index / timeline-recent。
     * 用 android.util.JsonReader 从字节流边读边解析，避免把 25MB 文本 + JSON 树
     * 同时留在内存导致 OOM（旧实现 parseToJsonElement 会一次性建整棵树）。
     */
    private fun parseIndexStream(input: java.io.InputStream): Pair<List<IndexAccount>, List<GlobalPost>> {
        var accounts: List<IndexAccount>? = null
        var posts: List<GlobalPost>? = null
        var deferredAccounts = false
        android.util.JsonReader(input.reader(Charsets.UTF_8)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "accts" -> {
                        check(accounts == null) { "Duplicate account table" }
                        accounts = readAccounts(reader)
                    }
                    "posts" -> {
                        check(posts == null) { "Duplicate posts array" }
                        deferredAccounts = accounts == null
                        posts = readPosts(reader, accounts)
                    }
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            check(reader.peek() == android.util.JsonToken.END_DOCUMENT)
        }
        val table = requireNotNull(accounts) { "Missing account table" }
        val records = requireNotNull(posts) { "Missing posts array" }
        return table to if (deferredAccounts) records.map { post ->
            post.copy(account = requireNotNull(table.getOrNull(post.acctIndex)) { "Invalid account index" })
        } else records
    }

    private fun readAccounts(reader: android.util.JsonReader): List<IndexAccount> {
        val accounts = ArrayList<IndexAccount>()
        reader.beginArray()
        while (reader.hasNext()) {
            reader.beginObject()
            var r = ""; var a = ""; var u = ""; var n = ""; var av = ""
            while (reader.hasNext()) {
                when (reader.nextName()) {
                    "r" -> r = reader.nextString()
                    "a" -> a = reader.nextString()
                    "u" -> u = reader.nextString()
                    "n" -> n = reader.nextString()
                    "av" -> av = reader.nextString()
                    else -> reader.skipValue()
                }
            }
            reader.endObject()
            require(r.isNotBlank() && a.isNotBlank()) { "Invalid account identity" }
            accounts.add(IndexAccount(r = r, a = a, u = u, n = n, av = av))
        }
        reader.endArray()
        return accounts
    }

    private fun readPosts(reader: android.util.JsonReader, accounts: List<IndexAccount>?): List<GlobalPost> {
        val posts = ArrayList<GlobalPost>()
        reader.beginArray()
        while (reader.hasNext()) posts.add(readPost(reader, accounts))
        reader.endArray()
        return posts
    }

    /** 一条 post：[idx, text, tweetId, time, [media], replyCount, hasQuote] */
    private fun readPost(reader: android.util.JsonReader, accts: List<IndexAccount>?): GlobalPost {
        reader.beginArray()
        var idx = -1; var text = ""; var tweetId = ""; var time = ""
        val media = ArrayList<String>(); var replyCount = 0; var hasQuote = false
        var pos = 0
        while (reader.hasNext()) {
            when (pos) {
                0 -> idx = reader.nextInt()
                1 -> text = reader.nextStringSafe()
                2 -> tweetId = reader.nextStringSafe()
                3 -> time = reader.nextStringSafe()
                4 -> {
                    if (reader.peek() == android.util.JsonToken.BEGIN_ARRAY) {
                        reader.beginArray()
                        while (reader.hasNext()) media.add(reader.nextStringSafe())
                        reader.endArray()
                    } else reader.skipValue()
                }
                5 -> replyCount = reader.nextIntSafe()
                6 -> hasQuote = reader.nextIntSafe() > 0
                else -> reader.skipValue()
            }
            pos++
        }
        reader.endArray()
        require(idx >= 0 && tweetId.isNotBlank()) { "Invalid post identity" }
        val acct = if (accts == null) IndexAccount()
        else requireNotNull(accts.getOrNull(idx)) { "Invalid account index" }
        return GlobalPost(idx, text, tweetId, time, media, replyCount, hasQuote, acct)
    }

    /** 月度分片：{"posts": [...]}，账号下标指向 meta.json 的 accts */
    private fun parsePostsStream(
        input: java.io.InputStream,
        accounts: List<IndexAccount>
    ): List<GlobalPost> {
        var posts: List<GlobalPost>? = null
        android.util.JsonReader(input.reader(Charsets.UTF_8)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                if (reader.nextName() == "posts") {
                    check(posts == null) { "Duplicate posts array" }
                    posts = readPosts(reader, accounts)
                } else reader.skipValue()
            }
            reader.endObject()
            check(reader.peek() == android.util.JsonToken.END_DOCUMENT)
        }
        return requireNotNull(posts) { "Missing posts array" }
    }

    /** 拉取某账号的推文索引 */
    suspend fun fetchTweets(repo: String, account: String): List<Tweet> =
        getPages(Config.indexJsonUrl(repo, account)).body<List<Tweet>>().also {
            if (!it.hasValidIndexData()) throw java.io.IOException("Invalid tweet index")
        }

    /** 离线增量：拉取月度清单（不存在/失败返回 null，调用方退全量） */
    open suspend fun fetchIndexManifest(repo: String): IndexManifest? = try {
        val resp = client.get(Config.indexManifestUrl(repo))
        if (resp.status.value != 200) null
        else json.decodeFromString<IndexManifest>(resp.bodyAsText())
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    /** 离线增量：整个 index.json 的原始字节（用于全量落盘/分片） */
    open suspend fun fetchIndexBytes(repo: String, account: String): ByteArray =
        getPages(Config.indexJsonUrl(repo, account)).body()

    /**
     * 离线增量：按字节区间取 index.json 片段。
     * 返回 (HTTP 状态码, 字节)；206=片段，200=服务器给了全量（文件已变或不支持 Range）。
     * 失败返回 null。
     */
    open suspend fun fetchIndexRange(
        repo: String, account: String, offset: Long, length: Long
    ): Pair<Int, ByteArray>? = try {
        val resp = client.get(Config.indexJsonUrl(repo, account)) {
            header(HttpHeaders.Range, "bytes=$offset-${offset + length - 1}")
        }
        resp.status.value to resp.body<ByteArray>()
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    /**
     * 解析某推文 html 里的转推/引用原推（embedded-tweet-container）。
     * RT 转推的原推内容只存在 html 里（index.json 无 quoted_id），点击时按需解析（B 方案）。
     * 返回 QuotedTweet（作者名/用户名/头像/正文/图），无则 null。
     */
    suspend fun fetchEmbeddedTweet(
        repo: String, account: String, file: String, embeddedImages: List<String>
    ): QuotedTweet? {
        if (file.isBlank()) return null
        val response = client.get(Config.tweetHtmlUrl(repo, account, file))
        if (!checkFileStatus(response.status)) return null
        val html = response.bodyAsText()

        val i = html.indexOf("class=\"embedded-tweet-container\"")
        if (i < 0) return null
        val seg = html.substring(i, minOf(i + 3000, html.length))

        fun grab(cls: String): String {
            val m = Regex("class=\"$cls\"[^>]*>\\s*([\\s\\S]*?)<").find(seg) ?: return ""
            return m.groupValues[1].trim()
        }
        fun grabContent(): String {
            val m = Regex("class=\"tweet-content\"[^>]*>([\\s\\S]*?)</div>").find(seg) ?: return ""
            return m.groupValues[1]
                .replace(Regex("<br\\s*/?>"), "\n")
                .replace(Regex("<[^>]+>"), "")
                .replace(Regex("https://t\\.co/\\S+"), "")
                .lines().joinToString("\n") { it.trim() }
                .replace(Regex("\n{2,}"), "\n")
                .trim()
        }
        val avatarRel = Regex("tweet-author-profile-image[\\s\\S]*?<img[^>]*src=\"([^\"]+)\"")
            .find(seg)?.groupValues?.get(1)?.trim() ?: ""
        val name = grab("tweet-author-name")
        val uname = grab("tweet-author-username")
        val content = grabContent()
        if (name.isBlank() && content.isBlank()) return null

        val base = Config.snapshotsBase(repo, account)
        fun abs(rel: String): String {
            val n = rel.substringAfterLast('/')
            return if (n.isBlank()) "" else "$base/image/$n"
        }
        fun absAv(rel: String): String {
            val n = rel.substringAfterLast('/')
            return if (n.isBlank()) "" else "$base/avatar/$n"
        }
        return QuotedTweet(
            authorName = name,
            authorUsername = uname,
            authorAvatarUrl = absAv(avatarRel),
            text = content,
            images = embeddedImages.map { abs(it) }
        )
    }

    /** 拉取跨账号回复索引 cross-replies.json。key=主推文id, value=回复列表 */
    open suspend fun fetchCrossReplies(): Map<String, List<CrossReply>> = withContext(Dispatchers.IO) {
        val result = HashMap<String, List<CrossReply>>()
        val stream = getPages(Config.crossRepliesUrl()).bodyAsChannel().toInputStream()
        android.util.JsonReader(stream.reader(Charsets.UTF_8)).use { reader ->
            reader.beginObject()
            while (reader.hasNext()) {
                val convId = reader.nextName()
                val list = ArrayList<CrossReply>()
                reader.beginArray()
                while (reader.hasNext()) {
                    val f = ArrayList<String?>(5)
                    reader.beginArray()
                    while (reader.hasNext()) {
                        f += if (reader.peek() == android.util.JsonToken.NULL) {
                            reader.nextNull(); null
                        } else reader.nextString()
                    }
                    reader.endArray()
                    list += CrossReply(
                        acctIndex = f.getOrNull(0)?.toIntOrNull() ?: -1,
                        tweetId = f.getOrNull(1) ?: "",
                        text = f.getOrNull(2) ?: "",
                        time = f.getOrNull(3) ?: "",
                        replyToId = f.getOrNull(4) ?: ""
                    )
                }
                reader.endArray()
                result[convId] = list
            }
            reader.endObject()
        }
        result
    }

    /** 拉取某账号的 profile */
    suspend fun fetchProfile(repo: String, account: String): Profile =
        getPages(Config.profileJsonUrl(repo, account)).body()

    /**
     * 检测 banner 是否真实存在：查 profile.json 的 banner 字段指向的文件是否存在。
     * bannerPath 由调用方从已读的 profile 传入，避免重复读 profile.json。
     */
    suspend fun bannerExists(repo: String, account: String, bannerPath: String): Boolean {
        val path = MediaUtil.sanitizeRelPath(bannerPath.trim())
        if (path.isBlank()) return false
        val base = Config.snapshotsBase(repo, account)
        val fileName = path.substringAfterLast('/')
        return checkFileStatus(client.head("$base/avatar/$fileName").status)
    }

    /** 存档目录下某文件是否存在（Pages 直连，不耗 API 配额） */
    suspend fun snapshotFileExists(repo: String, account: String, relPath: String): Boolean {
        val p = MediaUtil.sanitizeRelPath(relPath.trim())
        return p.isNotBlank() && checkFileStatus(client.head("${Config.snapshotsBase(repo, account)}/$p").status)
    }

    private fun checkFileStatus(status: HttpStatusCode): Boolean = when {
        status.isSuccess() -> true
        status == HttpStatusCode.NotFound -> false
        else -> throw java.io.IOException("HTTP ${status.value}")
    }

    private suspend fun operationFailure(
        resp: io.ktor.client.statement.HttpResponse,
        workflow: String? = null,
        inputs: Map<String, String> = emptyMap()
    ): GitHubOperationException {
        val body = runCatching { resp.bodyAsText() }.getOrDefault("")
        currentCoroutineContext().ensureActive()
        return GitHubOperationException(
            status = resp.status.value,
            body = body,
            remaining = resp.headers["X-RateLimit-Remaining"],
            retryAfter = resp.headers["Retry-After"],
            resetEpoch = resp.headers["X-RateLimit-Reset"]
        ) { kind ->
            if (workflow == null) GitHubError.describe(kind)
            else explainDispatchError(kind, body, workflow, inputs)
        }
    }

    /** 组织下是否已有该仓库。true=已存在，false=可用，null=查不到（网络/权限问题） */
    suspend fun repoExists(pat: String, name: String): Boolean? = try {
        val resp = client.get("${Config.API_BASE}/repos/${Config.ORG}/$name") {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
        }
        when (resp.status.value) {
            200 -> true
            404 -> false
            else -> null
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    /**
     * 校验令牌。
     *
     * 返回 Result 而不是可空值：否则网络异常和"令牌无效"都变成 null，
     * 调用方只能一律提示"令牌无效"，断网时会让用户白跑去重新生成令牌。
     * 现在失败原因由 [GitHubError] 描述，调用方直接展示即可。
     */
    suspend fun verifyToken(pat: String): Result<AuthUser> = try {
        val resp = client.get(Config.apiUser()) {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
        }
        if (resp.status.isSuccess()) Result.success(resp.body<AuthUser>())
        else Result.failure(Exception(describeError(resp)))
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        val networkIssue = e is java.io.IOException
        Result.failure(
            if (networkIssue) java.io.IOException(AppStrings[R.string.token_verify_offline])
            else Exception(AppStrings.get(R.string.token_verify_failed, e.message ?: e::class.java.simpleName))
        )
    }

    /** 取消正在运行的 workflow run（手动暂停增量更新） */
    suspend fun cancelRun(pat: String, repo: String, runId: Long): Result<Unit> = try {
        val resp = client.post(Config.apiCancelRun(repo, runId)) {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
        }
        if (resp.status.isSuccess() || resp.status == HttpStatusCode.Accepted)
            Result.success(Unit) else Result.failure(Exception(describeError(resp)))
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }

    /** 重跑失败的 workflow run（失败变红后手动重试） */
    suspend fun rerunRun(pat: String, repo: String, runId: Long): Result<Unit> = try {
        val resp = client.post(Config.apiRerunRun(repo, runId)) {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
        }
        if (resp.status.isSuccess() || resp.status == HttpStatusCode.Created)
            Result.success(Unit) else Result.failure(Exception(describeError(resp)))
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }

    /** 从模板创建新仓库（建档第一步）。name=新仓库名(=账号名) */
    suspend fun generateRepo(pat: String, name: String, private: Boolean = false): Result<Unit> = try {
        val body = buildJsonObject {
            put("owner", Config.ORG)
            put("name", name)
            put("private", private)
        }
        val resp = client.post(Config.apiGenerateRepo()) {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        if (resp.status.isSuccess() || resp.status == HttpStatusCode.Created)
            Result.success(Unit)
        else Result.failure(operationFailure(resp))
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }

    /** 读取仓库里某文件内容 + sha（编辑 yml 前先读） */
    suspend fun fetchFileContent(pat: String, repo: String, path: String): Result<Pair<String, String>> = try {
        val resp = client.get(Config.apiRepoContents(repo, path)) {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
        }
        if (resp.status.isSuccess()) {
            val o = json.parseToJsonElement(resp.bodyAsText()).jsonObject
            val contentB64 = o["content"]?.jsonPrimitive?.contentOrNull?.replace("\n", "") ?: ""
            val sha = o["sha"]?.jsonPrimitive?.contentOrNull ?: ""
            val decoded = String(android.util.Base64.decode(contentB64, android.util.Base64.DEFAULT))
            Result.success(decoded to sha)
        } else Result.failure(Exception(describeError(resp)))
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }

    /**
     * 读取仓库文件的原始 base64（不解码，用于图片等二进制）。
     * 返回 (base64NoWrap, sha)；失败返回 null。
     */
    suspend fun fetchFileBase64(pat: String, repo: String, path: String): Pair<String, String>? = try {
        val resp = client.get(Config.apiRepoContents(repo, path)) {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
        }
        if (resp.status.isSuccess()) {
            val o = json.parseToJsonElement(resp.bodyAsText()).jsonObject
            val b64 = o["content"]?.jsonPrimitive?.contentOrNull
                ?.replace("\n", "")?.replace("\r", "") ?: ""
            val sha = o["sha"]?.jsonPrimitive?.contentOrNull ?: ""
            if (b64.isBlank()) null else b64 to sha
        } else null
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    /**
     * 新建仓库文件（调用方已确认目标不存在，因此不带 sha，也不预查一次）。
     * 目标若已存在，GitHub 会返回 422，由调用方按失败处理。
     */
    suspend fun putNewFile(pat: String, repo: String, path: String,
                           base64: String, message: String): Result<Unit> = try {
        val body = buildJsonObject {
            put("message", message)
            put("content", base64)
        }
        val resp = client.put(Config.apiRepoContents(repo, path)) {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        if (resp.status.isSuccess()) Result.success(Unit)
        else Result.failure(Exception(describeError(resp)))
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }

    /** 上传（覆盖）仓库里某文件（编辑 yml 后上传） */
    suspend fun putFileContent(pat: String, repo: String, path: String,
                                content: String, sha: String, message: String): Result<Unit> = try {
        val b64 = android.util.Base64.encodeToString(content.toByteArray(), android.util.Base64.NO_WRAP)
        val body = buildJsonObject {
            put("message", message)
            put("content", b64)
            if (sha.isNotBlank()) put("sha", sha)
        }
        val resp = client.put(Config.apiRepoContents(repo, path)) {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        if (resp.status.isSuccess()) Result.success(Unit)
        else Result.failure(operationFailure(resp))
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }

    /** 上传二进制文件（banner 图片，content 已是 base64）。会先查已有 sha */
    suspend fun putFileContentRaw(pat: String, repo: String, path: String,
                                   base64: String, shaHint: String, message: String): Result<Unit> = try {
        val sha = shaHint.ifBlank { getFileSha(pat, repo, path).orEmpty() }
        val body = buildJsonObject {
            put("message", message)
            put("content", base64)
            if (sha.isNotBlank()) put("sha", sha)
        }
        val resp = client.put(Config.apiRepoContents(repo, path)) {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        if (resp.status.isSuccess()) Result.success(Unit)
        else Result.failure(Exception(describeError(resp)))
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }

    /** 查询某仓库最近的工作流运行（管理版监控用） */
    suspend fun fetchOrgRepos(pat: String): Result<List<OrgRepo>> = withContext(Dispatchers.IO) {
        try {
            val all = mutableListOf<OrgRepo>()
            var page = 1
            while (true) {
                val resp = client.get(Config.apiOrgRepos(page)) {
                    header("Authorization", "Bearer $pat")
                    header("Accept", "application/vnd.github+json")
                    header("X-GitHub-Api-Version", "2022-11-28")
                }
                if (!resp.status.isSuccess()) {
                    return@withContext Result.failure(Exception(describeError(resp)))
                }
                val batch = json.decodeFromString<List<OrgRepo>>(resp.bodyAsText())
                all += batch
                if (batch.size < 100) break
                page++
            }
            Result.success(all.distinctBy { it.name })
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Result.failure(e)
        }
    }

    /**
     * 读 Dispatcher 的 dispatch.yml，解析每次触发几个仓库、每天触发几次。
     * 轮转周期是算超期阈值的依据，这两个值以后可能被改，所以动态读而不是写死。
     */
    suspend fun fetchRotationConfig(pat: String, repoCount: Int): RotationConfig? {
        val (content, _) = fetchFileContent(pat, "Dispatcher", ".github/workflows/dispatch.yml")
            .getOrNull() ?: return null
        val batch = Regex("""BATCH:\s*(\d+)""").find(content)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""batch:\s*(\d+)""", RegexOption.IGNORE_CASE)
                .find(content)?.groupValues?.get(1)?.toIntOrNull()
            ?: return null
        val cronCount = Regex("""^\s*-\s*cron:""", RegexOption.MULTILINE)
            .findAll(content).count().coerceAtLeast(1)
        return RotationConfig(batch = batch, runsPerDay = cronCount, repoCount = repoCount)
    }

    suspend fun fetchWorkflowRuns(pat: String, repo: String): Result<List<WorkflowRun>> {
        return try {
            val resp = client.get(Config.apiRepoRuns(repo)) {
                header("Authorization", "Bearer $pat")
                header("Accept", "application/vnd.github+json")
                header("X-GitHub-Api-Version", "2022-11-28")
            }
            if (resp.status.isSuccess()) {
                val body = json.decodeFromString<WorkflowRunsResponse>(resp.bodyAsText())
                Result.success(body.workflowRuns)
            } else {
                Result.failure(operationFailure(resp))
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Result.failure(e)
        }
    }

    suspend fun dispatchWorkflow(
        pat: String,
        repo: String,
        workflow: String,
        inputs: Map<String, String> = emptyMap()
    ): Result<Unit> {
        return try {
            val bodyObj = buildJsonObject {
                put("ref", defaultBranchOf(pat, repo))
                if (inputs.isNotEmpty()) {
                    put("inputs", buildJsonObject {
                        inputs.forEach { (k, v) -> put(k, v) }
                    })
                }
            }
            val resp = client.post(Config.apiWorkflowDispatch(repo, workflow)) {
                header("Authorization", "Bearer $pat")
                header("Accept", "application/vnd.github+json")
                header("X-GitHub-Api-Version", "2022-11-28")
                contentType(ContentType.Application.Json)
                setBody(bodyObj)
            }
            if (resp.status == HttpStatusCode.NoContent || resp.status.isSuccess()) {
                Result.success(Unit)
            } else {
                Result.failure(operationFailure(resp, workflow, inputs))
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Result.failure(e)
        }
    }

    /**
     * GitHub 对 workflow_dispatch 的报错只有原始 JSON，定位困难。
     * 这里把实际遇到过的几种翻译成能直接照做的说明。
     */
    private fun explainDispatchError(
        kind: GitHubError.Kind,
        body: String,
        workflow: String,
        inputs: Map<String, String>
    ): String = when (kind) {
        is GitHubError.Kind.Rejected if body.contains("Unexpected inputs", ignoreCase = true) -> {
            val names = inputs.keys.joinToString("、")
            AppStrings.get(R.string.wf_err_outdated, workflow, names)
        }
        is GitHubError.Kind.Rejected if body.contains("Required input", ignoreCase = true) ->
            AppStrings.get(R.string.wf_err_missing_input, workflow)
        is GitHubError.Kind.Rejected ->
            AppStrings.get(R.string.wf_err_rejected, workflow) +
                kind.reason
                    .let { if (it.isBlank()) "" else AppStrings.get(R.string.err_reason_suffix, it) }
        GitHubError.Kind.NotFound ->
            AppStrings.get(R.string.wf_err_not_found, workflow)
        GitHubError.Kind.Forbidden ->
            AppStrings.get(R.string.wf_err_forbidden, workflow)
        GitHubError.Kind.TokenInvalid ->
            AppStrings[R.string.wf_err_unauthorized]
        else -> GitHubError.describe(kind)
    }

    /**
     * 模板仓库刚生成时 Actions 尚未注册工作流，直接触发会 404。
     * 轮询到出现为止，比固定 sleep 更快也更稳。
     */
    suspend fun workflowExists(pat: String, repo: String, workflow: String): Boolean = try {
        val resp = client.get("${Config.API_BASE}/repos/${Config.ORG}/$repo/actions/workflows/$workflow") {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
        }
        when {
            resp.status.isSuccess() -> true
            resp.status == HttpStatusCode.NotFound -> false
            else -> throw operationFailure(resp)
        }
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        if (e is GitHubOperationException && e.permanent) throw e
        false
    }

    /**
     * 仓库默认分支。workflow_dispatch 的 ref 原先写死 "main"，
     * 默认分支是 master 的仓库触发会 404。
     * 查不到时退回 "main"（本组织的模板仓库都是 main，退回后行为与从前一致）。
     */
    private val branchCache = java.util.concurrent.ConcurrentHashMap<String, String>()

    private suspend fun defaultBranchOf(pat: String, repo: String): String =
        branchCache.getOrPut(repo) {
            try {
                val resp = client.get("${Config.API_BASE}/repos/${Config.ORG}/$repo") {
                    header("Authorization", "Bearer $pat")
                    header("Accept", "application/vnd.github+json")
                }
                if (resp.status.isSuccess())
                    resp.body<RepoMeta>().defaultBranch.ifBlank { "main" }
                else "main"
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                "main"
            }
        }

    /** 读取仓库某文件的 sha（用于更新文件时提供 sha） */
    suspend fun getFileSha(pat: String, repo: String, path: String): String? {
        return try {
            val resp = client.get(Config.apiRepoContents(repo, path)) {
                header("Authorization", "Bearer $pat")
                header("Accept", "application/vnd.github+json")
            }
            if (resp.status.isSuccess()) resp.body<GitHubContent>().sha else null
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            null
        }
    }

    /** 访客提交存档申请（用受限 token 创建 Issue） */
    suspend fun createArchiveRequest(
        token: String,
        requestedAccount: String,
        note: String
    ): Result<Unit> {
        return try {
            val bodyObj = buildJsonObject {
                put("title", AppStrings.get(R.string.request_issue_title, requestedAccount))
                put("body", AppStrings.get(R.string.request_issue_body, requestedAccount, note))
            }
            val resp = client.post(Config.apiRequestIssues()) {
                header("Authorization", "Bearer $token")
                header("Accept", "application/vnd.github+json")
                header("X-GitHub-Api-Version", "2022-11-28")
                contentType(ContentType.Application.Json)
                setBody(bodyObj)
            }
            if (resp.status.isSuccess()) Result.success(Unit)
            else Result.failure(Exception(describeError(resp)))
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            Result.failure(e)
        }
    }

    /** 关闭申请 Issue（处理完/拒绝） */
    suspend fun closeIssue(pat: String, number: Int): Result<Unit> = try {
        val resp = client.patch("${Config.apiRequestIssues()}/$number") {
            header("Authorization", "Bearer $pat")
            header("Accept", "application/vnd.github+json")
            header("X-GitHub-Api-Version", "2022-11-28")
            contentType(ContentType.Application.Json)
            setBody(buildJsonObject { put("state", "closed") })
        }
        if (resp.status.isSuccess()) Result.success(Unit)
        else Result.failure(operationFailure(resp))
    } catch (e: Exception) {
        currentCoroutineContext().ensureActive()
        Result.failure(e)
    }

    /** 管理员拉取所有存档申请（open 状态的 Issue） */
    suspend fun fetchArchiveRequests(pat: String): List<GitHubIssue> {
        val all = ArrayList<GitHubIssue>()
        var page = 1
        while (true) {
            val resp = client.get("${Config.apiRequestIssues()}?state=open&per_page=100&page=$page") {
                header("Authorization", "Bearer $pat")
                header("Accept", "application/vnd.github+json")
            }
            if (!resp.status.isSuccess()) throw java.io.IOException(describeError(resp))
            val batch = resp.body<List<GitHubIssue>>()
            all += batch.filter { it.pullRequest == null }
            if (batch.size < 100) return all
            page++
        }
    }

    companion object {
        /**
         * 全应用共享一个实例。每 new 一个就会带起一套 OkHttp 连接池和线程池，
         * 而之前 7 个 ViewModel 各自 new 一个 Repository、Repository 又默认
         * new 一个 GitHubApi，等于同时活着 8 套客户端。
         */
        val shared: GitHubApi by lazy { GitHubApi() }

        private val metaJson = Json { ignoreUnknownKeys = true; isLenient = true }

        /** 解析 search-index/meta.json。设置页只为读清单也 new 一个 GitHubApi 会顺带建 OkHttp 客户端，故放在伴生对象 */
        fun parseGlobalMeta(text: String): GlobalIndexMeta {
            val root = metaJson.parseToJsonElement(text).jsonObject
            fun str(o: kotlinx.serialization.json.JsonObject, k: String) =
                (o[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull ?: ""
            fun num(o: kotlinx.serialization.json.JsonObject, k: String) =
                requireNotNull((o[k] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull?.toLongOrNull()) {
                    "Missing or invalid number: $k"
                }

            require(root["accts"] is kotlinx.serialization.json.JsonArray)
            require(root["shards"] is kotlinx.serialization.json.JsonArray)
            val accts = (root["accts"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
                val o = el as? kotlinx.serialization.json.JsonObject ?: error("Invalid account entry")
                IndexAccount(str(o, "r"), str(o, "a"), str(o, "u"), str(o, "n"), str(o, "av")).also {
                    require(it.r.isNotBlank() && it.a.isNotBlank())
                }
            } ?: emptyList()

            val shards = (root["shards"] as? kotlinx.serialization.json.JsonArray)?.mapNotNull { el ->
                val o = el as? kotlinx.serialization.json.JsonObject ?: error("Invalid shard entry")
                val m = str(o, "month")
                val count = num(o, "count")
                val bytes = num(o, "bytes")
                require(Regex("^[0-9]{4}-(0[1-9]|1[0-2])$").matches(m))
                require(count in 0..Int.MAX_VALUE.toLong() && bytes >= 0)
                val hash = str(o, "hash")
                require(Regex("^[a-f0-9]{16}$").matches(hash))
                GlobalShard(m, count.toInt(), bytes, hash)
            }?.sortedByDescending { it.month } ?: emptyList()

            val total = num(root, "total")
            require(total in 0..Int.MAX_VALUE.toLong() && shards.sumOf { it.count.toLong() } == total)
            require(shards.distinctBy { it.month }.size == shards.size)
            return GlobalIndexMeta(
                total = total.toInt(),
                generated = str(root, "generated"),
                accounts = accts,
                shards = shards
            )
        }
    }
}

/** JsonReader 遇到 null 时安全取字符串 */
private fun android.util.JsonReader.nextStringSafe(): String {
    return if (peek() == android.util.JsonToken.NULL) { nextNull(); "" } else nextString()
}
/** JsonReader 遇到 null 时安全取 int */
private fun android.util.JsonReader.nextIntSafe(): Int {
    return if (peek() == android.util.JsonToken.NULL) { nextNull(); 0 } else nextInt()
}

