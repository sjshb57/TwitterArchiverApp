package io.github.twitterarchiver.data

import io.github.twitterarchiver.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.sync.withLock

/** 数据仓库：统一入口，带简单内存缓存 */
open class Repository(
    private val api: GitHubApi = GitHubApi.shared,
    private val root: () -> java.io.File? = { AppDirs.root }
) {

    companion object {
        val shared: Repository by lazy { Repository() }
    }


    private val offline = OfflineIndexStore(api, root)
    private val diskJson = kotlinx.serialization.json.Json {
        ignoreUnknownKeys = true; isLenient = true; coerceInputValues = true; explicitNulls = false
    }
    private fun metaFile(name: String) =
        root()?.let { java.io.File(it, "index_cache/_meta/$name") }

    @Volatile
    private var reposCache: List<ArchiveRepo>? = null

    private class Lru<V>(private val max: Int) {
        private val map = object : LinkedHashMap<String, V>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>) = size > max
        }
        @Synchronized fun get(key: String): V? = map[key]
        @Synchronized fun put(key: String, value: V) { map[key] = value }
        @Synchronized fun clear() = map.clear()
        @Synchronized fun remove(key: String) { map.remove(key) }
    }

    private val tweetsCache = Lru<List<Tweet>>(4)
    private val profileCache = Lru<Profile>(64)
    private var cacheEpoch = 0L
    private var clearing = false
    private val clearLock = kotlinx.coroutines.sync.Mutex()
    private var reposRequest = 0L
    private val profileRequests = HashMap<String, Long>()
    private var requestSequence = 0L

    private fun writeMeta(name: String, content: String) {
        val file = metaFile(name) ?: return
        val tmp = java.io.File(file.parentFile, "${file.name}.tmp")
        try {
            tmp.parentFile?.mkdirs()
            tmp.writeText(content)
            java.nio.file.Files.move(
                tmp.toPath(), file.toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                java.nio.file.StandardCopyOption.REPLACE_EXISTING
            )
        } catch (e: java.io.IOException) {
            tmp.delete()
            android.util.Log.w("Repository", "Metadata cache write failed", e)
        }
    }

    fun clearMemoryCaches() {
        synchronized(inFlight) {
            cacheEpoch++
            profileRequests.clear()
            reposCache = null
            inFlight.values.forEach { it.cancel() }
            inFlight.clear()
            tweetsCache.clear()
            profileCache.clear()
        }
    }

    suspend fun clearAllCaches(): Unit = clearLock.withLock {
        synchronized(inFlight) {
            clearing = true
            clearMemoryCaches()
        }
        RecentTimelineCache.beginClear()
        try {
            withContext(Dispatchers.IO) { offline.clearAll() }
        } finally {
            RecentTimelineCache.endClear()
            synchronized(inFlight) { clearing = false }
        }
    }

    suspend fun getRepos(forceRefresh: Boolean = false): List<ArchiveRepo> =
        withContext(Dispatchers.IO) {
            val (epoch, request) = synchronized(inFlight) {
                if (!forceRefresh) reposCache?.let { return@withContext it }
                if (clearing) throw java.io.IOException("Cache is being cleared")
                cacheEpoch to ++reposRequest
            }
            val list = try {
                api.fetchRepos()
                    .filter { it.repoName.isNotBlank() }
                    .distinctBy { it.repoName to it.account }
                    .also { fresh ->
                    val encoded = diskJson.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(ArchiveRepo.serializer()), fresh)
                    synchronized(inFlight) {
                        if (epoch == cacheEpoch && request == reposRequest && !clearing) {
                            writeMeta("repos.json", encoded)
                        }
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                metaFile("repos.json")?.takeIf { it.isFile }?.let { f ->
                    try { diskJson.decodeFromString<List<ArchiveRepo>>(f.readText()) }
                    catch (e2: Exception) { null }
                } ?: throw e
            }
            synchronized(inFlight) {
                if (epoch == cacheEpoch && request == reposRequest && !clearing) reposCache = list
            }
            list
        }

    /** 某账号的推文（过滤掉无文件的虚拟条目由 UI 决定是否显示） */
    open suspend fun getTweets(
        repo: String,
        account: String,
        forceRefresh: Boolean = false
    ): List<Tweet> = withContext(Dispatchers.IO) {
        val key = "$repo/$account"
        val (epoch, deferred) = synchronized(inFlight) {
            if (clearing) throw java.io.IOException("Cache is being cleared")
            if (!forceRefresh && inFlight[key] == null) tweetsCache.get(key)?.let { return@withContext it }
            if (forceRefresh) {
                tweetsCache.remove(key)
                inFlight.remove(key)?.cancel()
            }
            val task = inFlight[key] ?: scope.async(start = CoroutineStart.LAZY) {
                val list = (offline.load(repo, account, forceRefresh) ?: api.fetchTweets(repo, account))
                    .distinctBy { it.tweetId }
                val job = currentCoroutineContext()[kotlinx.coroutines.Job]
                synchronized(inFlight) {
                    if (job != null && inFlight[key] === job && job.isActive) tweetsCache.put(key, list)
                }
                list
            }.also { task ->
                inFlight[key] = task
                task.invokeOnCompletion { inFlight.remove(key, task) }
            }
            cacheEpoch to task
        }
        awaitIndex(key, epoch, deferred)
    }

    private suspend fun awaitIndex(key: String, epoch: Long, initial: Deferred<List<Tweet>>): List<Tweet> {
        var task = initial
        while (true) {
            try {
                return task.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                currentCoroutineContext().ensureActive()
                task = synchronized(inFlight) {
                    if (epoch != cacheEpoch || clearing) throw java.io.IOException("Index request invalidated", e)
                    tweetsCache.get(key)?.let { return it }
                    inFlight[key]?.takeIf { it !== task }
                        ?: throw java.io.IOException("Index request invalidated", e)
                }
            }
        }
    }

    /** 进行中的账号加载。SupervisorJob：一个账号失败不牵连其它 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, Deferred<List<Tweet>>>()

    open suspend fun getProfile(repo: String, account: String, forceRefresh: Boolean = false): Profile =
        withContext(Dispatchers.IO) {
            val key = "$repo/$account"
            val (epoch, request) = synchronized(inFlight) {
                if (!forceRefresh) profileCache.get(key)?.let { return@withContext it }
                if (clearing) throw java.io.IOException("Cache is being cleared")
                val id = ++requestSequence
                profileRequests[key] = id
                cacheEpoch to id
            }
            var cacheable = true
            val p = try {
                api.fetchProfile(repo, account).also { fresh ->
                    val encoded = diskJson.encodeToString(Profile.serializer(), fresh)
                    synchronized(inFlight) {
                        if (epoch == cacheEpoch && profileRequests[key] == request && !clearing) {
                            writeMeta("profile_${repo}_$account.json", encoded)
                        }
                    }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (forceRefresh) {
                    synchronized(inFlight) { if (profileRequests[key] == request) profileRequests.remove(key) }
                    throw e
                }
                metaFile("profile_${repo}_$account.json")?.takeIf { it.isFile }?.let { f ->
                    try { diskJson.decodeFromString<Profile>(f.readText()) }
                    catch (e2: Exception) { null }
                } ?: Profile().also {
                    cacheable = false
                }
            }
            synchronized(inFlight) {
                if (epoch == cacheEpoch && profileRequests[key] == request && !clearing) {
                    if (cacheable) profileCache.put(key, p)
                    profileRequests.remove(key)
                }
            }
            p
        }

    suspend fun getFreshProfile(repo: String, account: String): Profile =
        withContext(Dispatchers.IO) { api.fetchProfile(repo, account) }

    suspend fun bannerExists(repo: String, account: String, bannerPath: String): Boolean =
        withContext(Dispatchers.IO) { api.bannerExists(repo, account, bannerPath) }
    suspend fun getRecentTimelineAccounts(): List<IndexAccount> =
        withContext(Dispatchers.IO) { api.fetchFreshTimelineAccounts() }
    suspend fun snapshotFileExists(repo: String, account: String, relPath: String): Boolean =
        withContext(Dispatchers.IO) { api.snapshotFileExists(repo, account, relPath) }
    suspend fun repoExists(pat: String, name: String): Boolean? =
        withContext(Dispatchers.IO) { api.repoExists(pat, name) }
    suspend fun verifyToken(pat: String): Result<AuthUser> =
        withContext(Dispatchers.IO) { api.verifyToken(pat) }
    suspend fun cancelRun(pat: String, repo: String, runId: Long) = api.cancelRun(pat, repo, runId)
    suspend fun rerunRun(pat: String, repo: String, runId: Long) = api.rerunRun(pat, repo, runId)
    suspend fun fetchFileContent(pat: String, repo: String, path: String) = api.fetchFileContent(pat, repo, path)
    suspend fun putFileContent(pat: String, repo: String, path: String, content: String, sha: String, message: String) =
        api.putFileContent(pat, repo, path, content, sha, message)
    suspend fun putFileContentRaw(pat: String, repo: String, path: String, base64: String, sha: String, message: String) =
        api.putFileContentRaw(pat, repo, path, base64, sha, message)
    suspend fun generateRepo(pat: String, name: String) = api.generateRepo(pat, name)
    suspend fun workflowExists(pat: String, repo: String, workflow: String) =
        api.workflowExists(pat, repo, workflow)
    suspend fun dispatchWorkflow(pat: String, repo: String, workflow: String, inputs: Map<String,String> = emptyMap()) =
        api.dispatchWorkflow(pat, repo, workflow, inputs)
    suspend fun fetchOrgRepos(pat: String) = api.fetchOrgRepos(pat)
    suspend fun fetchRotationConfig(pat: String, repoCount: Int) =
        api.fetchRotationConfig(pat, repoCount)
    suspend fun fetchWorkflowRuns(pat: String, repo: String) =
        api.fetchWorkflowRuns(pat, repo)

    suspend fun fixLatestAvatar(
        pat: String, repo: String, account: String, knownTarget: String? = null
    ): Result<String> =
        withContext(Dispatchers.IO) {
            try {
                val base = "accounts/$account/wayback_snapshots"

                val targetName = knownTarget?.trim()?.takeIf { it.isNotBlank() } ?: run {
                    val accts = try { api.fetchRecentTimeline().first } catch (e: Exception) { emptyList() }
                    accts.firstOrNull { it.r == repo && it.a == account }?.av?.trim().orEmpty()
                }
                if (targetName.isBlank())
                    return@withContext Result.failure(Exception(AppStrings[R.string.avatar_no_filename]))

                val srcName = (
                    try { getRepos().firstOrNull { it.repoName == repo && it.account == account }?.avatar } catch (e: Exception) { null }
                ).orEmpty().substringAfterLast('/').trim().ifBlank { "avatar.jpg" }

                if (srcName == targetName)
                    return@withContext Result.success(AppStrings[R.string.avatar_same_as_main])

                val targetPath = "$base/avatar/$targetName"
                if (api.getFileSha(pat, repo, targetPath) != null)
                    return@withContext Result.success(AppStrings.get(R.string.avatar_exists, targetName))

                val srcPath = "$base/avatar/$srcName"
                val (b64, _) = api.fetchFileBase64(pat, repo, srcPath)
                    ?: return@withContext Result.failure(Exception(AppStrings.get(R.string.avatar_src_unreadable, srcName)))

                api.putNewFile(pat, repo, targetPath, b64,
                    AppStrings.get(R.string.avatar_commit_msg, targetName))
                    .map { AppStrings.get(R.string.avatar_copied, srcName, targetName) }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                Result.failure(e)
            }
        }

    suspend fun submitRequest(token: String, account: String, note: String) =
        withContext(Dispatchers.IO) {
            api.createArchiveRequest(token, account, note)
        }

    suspend fun closeIssue(pat: String, number: Int) = api.closeIssue(pat, number)
    suspend fun getRequests(pat: String): List<GitHubIssue> =
        withContext(Dispatchers.IO) { api.fetchArchiveRequests(pat) }
}
