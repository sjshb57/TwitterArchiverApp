package io.github.twitterarchiver.data

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import java.io.File
import java.security.MessageDigest

// Tweet 的字段都有默认值，能解析的非空数组也可能完全没有可识别的推文。
internal fun List<Tweet>.hasValidIndexData(): Boolean = isEmpty() || any { it.tweetId.isNotBlank() }

/**
 * 离线索引存储：把每个账号的 index.json 按月切成本地小文件，
 * 依据 home/manifest/{repo}.json（月度哈希 + 字节区间）做增量更新——
 * 只有发生变化的月份才通过 HTTP Range 重新下载对应字节段。
 */
class OfflineIndexStore(
    private val api: GitHubApi,
    private val root: () -> File? = { AppDirs.root }
) {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        coerceInputValues = true
        explicitNulls = false
    }

    private fun dirFor(repo: String, account: String): File? =
        root()?.let { File(it, "index_cache/$repo/$account") }

    private val locks = java.util.concurrent.ConcurrentHashMap<String, Mutex>()
    private val gate = kotlinx.coroutines.sync.Semaphore(MAX_CONCURRENT_LOADS)
    private val clearLock = Mutex()

    suspend fun load(repo: String, account: String, force: Boolean = false): List<Tweet>? =
        gate.withPermit {
            locks.getOrPut("$repo/$account") { Mutex() }.withLock {
                loadLocked(repo, account, force)
            }
        }

    suspend fun clearAll(): Unit = clearLock.withLock {
        var acquired = 0
        try {
            repeat(MAX_CONCURRENT_LOADS) {
                gate.acquire()
                acquired++
            }
            root()?.let { root ->
                val cache = File(root, "index_cache")
                check(!cache.exists() || cache.deleteRecursively()) { "Cache deletion failed" }
            }
        } finally {
            repeat(acquired) { gate.release() }
        }
    }

    private suspend fun loadLocked(repo: String, account: String, force: Boolean): List<Tweet>? {
        val dir = dirFor(repo, account) ?: return null
        return try {
            recoverSwap(dir)
            migrateLegacy(dir)
            if (!force) {
                val manifest = api.fetchIndexManifest(repo)
                    ?.takeIf { it.account.isBlank() || it.account == account }
                val incremental = try {
                    incrementalSync(dir, repo, account, manifest)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    null
                }
                incremental?.let { return it }
            }
            fullDownload(dir, repo, account)?.let { return it }
            if (force) throw java.io.IOException("Index refresh failed")
            readLocal(dir)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (force) throw e
            readLocal(dir)
        }
    }

    private suspend fun incrementalSync(
        dir: File, repo: String, account: String, manifest: IndexManifest?
    ): List<Tweet>? {
        if (manifest == null || !manifest.range || manifest.months.isEmpty()) return null
        if (manifest.months.keys.any { !MONTH_NAME.matches(it) }) return null

        val state = readState(dir)
        val matchesManifest = state.months.keys == manifest.months.keys && state.total == manifest.total
        readMatchingLocal(dir, state, manifest)?.let { return it }
        val changed = manifest.months.filter { (month, span) ->
            needsUpdate(dir, state, month, span)
        }
        if (changed.isEmpty() && matchesManifest) {
            return readLocal(dir)
        }

        val staging = prepareStaging(dir)
        try {
            for ((month, span) in manifest.months) {
                currentCoroutineContext().ensureActive()
                val target = File(staging, "$month.json")
                if (month !in changed) {
                    File(dir, "$month.json").copyTo(target)
                    continue
                }
                val (status, bytes) = api.fetchIndexRange(repo, account, span.offset, span.length)
                    ?: return null
                if (status == 200) return saveWhole(dir, bytes)
                if (status != 206 || bytes.size.toLong() != span.length || sha16(bytes) != span.hash) return null
                target.writeBytes(bytes)
            }
            writeState(staging, LocalIndexState(manifest.months.mapValues { it.value.hash }, manifest.total, version = 1))
            val tweets = readLocal(staging, changed.keys) ?: return null
            currentCoroutineContext().ensureActive()
            return if (commitStaging(dir, staging)) tweets else null
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun readMatchingLocal(dir: File, state: LocalIndexState, manifest: IndexManifest): List<Tweet>? {
        if (state.version != 1 || state.total != manifest.total ||
            state.months != manifest.months.mapValues { it.value.hash }) return null
        return readLocal(dir)
    }

    private fun needsUpdate(dir: File, state: LocalIndexState, month: String, span: MonthSpan): Boolean {
        val file = File(dir, "$month.json")
        return state.months[month] != span.hash || !file.isFile || sha16(file.readBytes()) != span.hash
    }

    private suspend fun fullDownload(
        dir: File, repo: String, account: String
    ): List<Tweet>? {
        val bytes = api.fetchIndexBytes(repo, account)
        currentCoroutineContext().ensureActive()
        return saveWhole(dir, bytes)
    }

    private suspend fun saveWhole(dir: File, bytes: ByteArray): List<Tweet>? =
        splitAndSave(dir, bytes)

    private fun readState(dir: File): LocalIndexState = try {
        json.decodeFromString<LocalIndexState>(File(dir, "_state.json").readText())
    } catch (e: Exception) { LocalIndexState() }

    private fun migrateLegacy(dir: File) {
        if (readState(dir).version != 0) return
        val tweets = readLocal(dir) ?: return
        val files = dir.listFiles { file ->
            file.isFile && MONTH_NAME.matches(file.nameWithoutExtension) && file.extension == "json"
        } ?: return
        val hashes = files.associate { it.nameWithoutExtension to sha16(it.readBytes()) }
        val temp = File(dir, "_state.tmp")
        try {
            val migrated = LocalIndexState(hashes, tweets.size, version = 1)
            temp.writeText(json.encodeToString(LocalIndexState.serializer(), migrated))
            java.nio.file.Files.move(temp.toPath(), File(dir, "_state.json").toPath(),
                java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } finally {
            temp.delete()
        }
    }

    private fun writeState(dir: File, state: LocalIndexState) {
        File(dir, "_state.json").writeText(json.encodeToString(LocalIndexState.serializer(), state))
    }

    /** 读出全部本地月份文件并合并（时间倒序）。缺失/损坏返回 null */
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private fun readLocal(dir: File, updatedMonths: Set<String> = emptySet()): List<Tweet>? {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") && f.name != "_state.json" }
            ?: return null
        return try {
            val state = json.decodeFromString<LocalIndexState>(File(dir, "_state.json").readText())
            if (!validState(state, files)) return null
            val ordered = files.sortedWith(
                compareBy<File> { it.name == "unknown.json" }.thenByDescending { it.name }
            )
            val tweets = ArrayList<Tweet>()
            for (file in ordered) {
                val bytes = file.readBytes()
                if (state.version == 1 && sha16(bytes) != state.months[file.nameWithoutExtension]) return null
                val parts = listOf(BRACKET_OPEN.inputStream(), bytes.inputStream(), BRACKET_CLOSE.inputStream())
                java.io.SequenceInputStream(java.util.Collections.enumeration(parts)).use { input ->
                    val month = json.decodeFromStream<List<Tweet>>(input)
                    // 每次 Range 响应是独立的一批，不能靠其他月份的有效 ID 通过校验。
                    if (file.nameWithoutExtension in updatedMonths && !month.hasValidIndexData()) return null
                    tweets.addAll(month)
                }
            }
            if (!tweets.hasValidIndexData()) return null
            if (state.version == 0) tweets.takeIf { state.total == 0 || it.size == state.total }
            else tweets.takeIf { it.size == state.total }
        } catch (e: Exception) { null }
    }

    private fun validState(state: LocalIndexState, files: Array<File>): Boolean =
        state.version in 0..1 && state.total >= 0 &&
            (state.version == 1 || files.isNotEmpty()) &&
            files.all { MONTH_NAME.matches(it.nameWithoutExtension) } &&
            (state.version == 0 && state.months.isEmpty() || files.map { it.nameWithoutExtension }.toSet() == state.months.keys)

    private companion object {
        const val MAX_CONCURRENT_LOADS = 32
        val MONTH_NAME = Regex("^[0-9]{4}-(0[1-9]|1[0-2])$|^unknown$")

        val BRACKET_OPEN = "[".toByteArray()
        val BRACKET_CLOSE = "]".toByteArray()
    }

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    private fun parseWhole(bytes: ByteArray): List<Tweet>? = try {
        bytes.inputStream().use { json.decodeFromStream<List<Tweet>>(it) }.takeIf { it.hasValidIndexData() }
    } catch (e: Exception) { null }

    /** 把完整 index.json 字节按月切分落盘并写状态；月份交错等异常返回 null */
    private suspend fun splitAndSave(dir: File, raw: ByteArray): List<Tweet>? {
        val tweets = parseWhole(raw) ?: return null
        val spans = splitByMonth(raw, tweets) ?: listOf("unknown" to
            (raw.indexOfFirst { it == '['.code.toByte() } + 1 until raw.indexOfLast { it == ']'.code.toByte() }))
        val staging = prepareStaging(dir)
        try {
            val hashes = spans.associate { (month, range) ->
                val bytes = raw.copyOfRange(range.first, range.last + 1)
                File(staging, "$month.json").writeBytes(bytes)
                month to sha16(bytes)
            }
            writeState(staging, LocalIndexState(hashes, tweets.size, version = 1))
            currentCoroutineContext().ensureActive()
            if (!commitStaging(dir, staging)) throw java.io.IOException("Index cache replacement failed")
            return tweets
        } finally {
            staging.deleteRecursively()
        }
    }

    private fun prepareStaging(dir: File): File =
        File(dir.parentFile, "${dir.name}.staging").apply {
            check(!exists() || deleteRecursively())
            check(mkdirs() || isDirectory)
        }

    private fun recoverSwap(dir: File) {
        val trash = File(dir.parentFile, "${dir.name}.trash")
        val staging = File(dir.parentFile, "${dir.name}.staging")
        if (!trash.exists() && !staging.exists()) return
        if (dir.exists() && readLocal(dir) != null) {
            if (trash.exists()) trash.deleteRecursively()
        } else {
            val recovery = when {
                trash.exists() && readLocal(trash) != null -> trash
                staging.exists() && readLocal(staging) != null -> staging
                else -> null
            }
            if (recovery != null) {
                check(!dir.exists() || dir.deleteRecursively())
                check(recovery.renameTo(dir))
                if (trash.exists()) trash.deleteRecursively()
            }
        }
        if (staging.exists()) staging.deleteRecursively()
    }

    private fun commitStaging(dir: File, staging: File): Boolean {
        val trash = File(dir.parentFile, "${dir.name}.trash")
        if (trash.exists() && !trash.deleteRecursively()) return false
        if (dir.exists() && !dir.renameTo(trash)) return false
        if (!staging.renameTo(dir)) {
            if (trash.exists()) check(trash.renameTo(dir))
            return false
        }
        trash.deleteRecursively()
        return true
    }

    private fun splitByMonth(raw: ByteArray, tweets: List<Tweet>): List<Pair<String, IntRange>>? {
        var i = raw.indexOfFirst { it == '['.code.toByte() }
        if (i < 0) return null
        i++
        val spans = ArrayList<Pair<String, IntRange>>()
        val seen = HashSet<String>()
        var curMonth: String? = null
        var blockStart = -1
        var blockEnd = -1
        var record = 0

        while (i < raw.size) {
            val b = raw[i].toInt().toChar()
            if (b == ',' || b.isWhitespace()) { i++; continue }
            if (b == ']') {
                if (record != tweets.size) return null
                curMonth?.let { spans.add(it to IntRange(blockStart, blockEnd - 1)) }
                return spans
            }
            if (b != '{') return null
            val end = objectEnd(raw, i) ?: return null
            val tweet = tweets.getOrNull(record++) ?: return null
            val month = tweet.timestamp.ifBlank { tweet.date }.take(7)
                .takeIf { MONTH_NAME.matches(it) } ?: "unknown"
            if (month != curMonth) {
                if (!seen.add(month)) return null
                curMonth?.let { spans.add(it to IntRange(blockStart, blockEnd - 1)) }
                curMonth = month
                blockStart = i
            }
            blockEnd = end
            i = end
        }
        return null
    }

    private fun objectEnd(raw: ByteArray, start: Int): Int? {
        var depth = 0
        var inString = false
        var escaped = false
        for (i in start until raw.size) {
            val c = raw[i].toInt().toChar()
            if (inString) {
                when {
                    escaped -> escaped = false
                    c == '\\' -> escaped = true
                    c == '"' -> inString = false
                }
            } else when (c) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return i + 1
                }
            }
        }
        return null
    }

    private fun sha16(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .take(8)
            .joinToString("") { "%02x".format(it) }
}
