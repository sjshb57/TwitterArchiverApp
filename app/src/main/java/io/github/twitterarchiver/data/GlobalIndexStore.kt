package io.github.twitterarchiver.data

import java.io.File
import java.io.DataInputStream
import java.io.DataOutputStream
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** meta.json 里的一个月度分片 */
@Serializable
data class GlobalShard(
    val month: String,          // YYYY-MM
    val count: Int,
    val bytes: Long,
    val hash: String
)

/** search-index/meta.json */
data class GlobalIndexMeta(
    val total: Int,             // 全站推文总数，与本地下载了多少无关
    val generated: String,
    val accounts: List<IndexAccount>,
    val shards: List<GlobalShard>
) {
    fun shardsOf(year: String) = shards.filter { it.month.startsWith(year) }
}

/**
 * 全站索引的本地副本。
 *
 * 刻意放在 files/global_index/ 而不是 index_cache/：设置页的"清理缓存"会把
 * index_cache/ 整个递归删掉，历史年份是用户手动下载的，不该被顺手清掉。
 * 它的清理入口在"历史存档"管理页。
 */
@Serializable
internal data class ShardSnapshot(val shard: GlobalShard, val accounts: List<IndexAccount>)

internal class ShardGenerations {
    private val versions = HashMap<String, Long>()

    @Synchronized
    fun current(month: String): Long = versions[month] ?: 0L

    @Synchronized
    fun invalidate(month: String) {
        versions[month] = current(month) + 1
    }

    @Synchronized
    fun commit(month: String, expected: Long, action: () -> Unit): Boolean {
        if (current(month) != expected) return false
        action()
        return true
    }
}

object GlobalIndexStore {
    private val generations = ShardGenerations()

    internal fun generation(month: String): Long = generations.current(month)
    internal fun invalidate(month: String) = generations.invalidate(month)

    private const val DIR = "global_index"

    private fun dir(): File? = AppDirs.root?.let { File(it, DIR).apply { mkdirs() } }

    private fun shardFile(month: String): File? = dir()?.let { File(it, "$month.json") }

    private fun metaFile(): File? = dir()?.let { File(it, "meta.json") }
    private fun snapshotFile(month: String): File? = dir()?.let { File(it, "$month.snapshot") }
    private val json = Json { ignoreUnknownKeys = true }

    fun readMetaRaw(): String? = metaFile()?.takeIf { it.isFile }?.readText()

    private fun writeAtomic(
        target: File,
        expectedGeneration: Long? = null,
        write: (File) -> Unit
    ): Boolean {
        val tmp = File(target.parentFile, "${target.name}.tmp")
        return try {
            write(tmp)
            val move = {
                java.nio.file.Files.move(
                    tmp.toPath(), target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE
                )
                Unit
            }
            if (expectedGeneration == null) {
                move()
                true
            } else generations.commit(target.nameWithoutExtension, expectedGeneration, move)
        } finally {
            tmp.delete()
        }
    }

    @Synchronized
    fun writeMetaRaw(text: String) {
        val previous = readMetaRaw()?.let { runCatching { GitHubApi.parseGlobalMeta(it) }.getOrNull() }
        previous?.shards?.forEach { shard ->
            val legacy = shardFile(shard.month)
            if (legacy?.isFile == true && snapshotFile(shard.month)?.isFile != true) {
                val bytes = legacy.readBytes()
                if (hashOf(bytes) == shard.hash) writeShard(shard, previous.accounts, bytes)
            }
        }
        metaFile()?.let { f -> writeAtomic(f) { it.writeText(text) } }
    }

    fun shardBytes(month: String): ByteArray? = readSnapshot(month)?.second
        ?: shardFile(month)?.takeIf { it.isFile }?.readBytes()

    @Synchronized
    internal fun writeShard(
        shard: GlobalShard,
        accounts: List<IndexAccount>,
        bytes: ByteArray,
        expectedGeneration: Long? = null
    ) {
        val file = snapshotFile(shard.month) ?: return
        val written = writeAtomic(file, expectedGeneration) { temp ->
            writeSnapshotFile(temp, ShardSnapshot(shard, accounts), bytes)
        }
        if (written) shardFile(shard.month)?.delete()
    }

    internal fun readSnapshot(month: String): Pair<ShardSnapshot, ByteArray>? = try {
        val file = snapshotFile(month)?.takeIf { it.isFile }
        file?.let { readSnapshotFile(it, month) }
    } catch (e: Exception) {
        android.util.Log.w("GlobalIndexStore", "Snapshot read failed: $month", e)
        null
    }

    internal fun writeSnapshotFile(file: File, snapshot: ShardSnapshot, bytes: ByteArray) {
        val header = json.encodeToString(ShardSnapshot.serializer(), snapshot).toByteArray()
        DataOutputStream(file.outputStream().buffered()).use { output ->
            output.writeInt(header.size)
            output.write(header)
            output.write(bytes)
        }
    }

    internal fun readSnapshotFile(file: File, month: String): Pair<ShardSnapshot, ByteArray>? =
        DataInputStream(file.inputStream().buffered()).use { input ->
            val length = input.readInt()
            require(length in 1..16_777_216 && length.toLong() <= file.length() - 4)
            val header = ByteArray(length).also { input.readFully(it) }
            val snapshot = json.decodeFromString(ShardSnapshot.serializer(), header.decodeToString())
            val bytes = input.readBytes()
            if (snapshot.shard.month == month && bytes.size.toLong() == snapshot.shard.bytes &&
                hashOf(bytes) == snapshot.shard.hash) snapshot to bytes else null
        }

    /** 分片是否已下载且内容与 meta 里的哈希一致 */
    internal fun legacyFreshBytes(shard: GlobalShard): ByteArray? {
        val bytes = try {
            shardFile(shard.month)?.takeIf { it.isFile }?.readBytes() ?: return null
        } catch (e: java.io.IOException) {
            android.util.Log.w("GlobalIndexStore", "分片读取失败: ${shard.month}", e)
            return null
        }
        return bytes.takeIf { it.size.toLong() == shard.bytes && hashOf(it) == shard.hash }
    }

    fun downloadedMonths(): Set<String> =
        dir()?.listFiles { f -> f.isFile && MONTH_NAME.matches(f.nameWithoutExtension) && f.extension in setOf("json", "snapshot") }
            ?.map { it.nameWithoutExtension }?.toSet() ?: emptySet()

    private val MONTH_NAME = Regex("^[0-9]{4}-(0[1-9]|1[0-2])$")

    @Synchronized
    fun deleteMonth(month: String) {
        listOfNotNull(shardFile(month), snapshotFile(month)).forEach { file ->
            check(!file.exists() || file.delete()) { "Shard deletion failed: $month" }
        }
    }

    fun deleteYear(year: String) {
        downloadedMonths().filter { it.startsWith(year) }.forEach(::deleteMonth)
    }

    fun hashOf(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }.take(16)
}
