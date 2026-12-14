package io.github.twitterarchiver.data

import java.io.File
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class OfflineIndexStoreTest {
    @get:Rule
    val folder = TemporaryFolder()

    private class FakeApi : GitHubApi() {
        var body = """[{"timestamp":"2026-02-01T00:00:00Z","tweet_id":"2"},{"timestamp":"2026-01-01T00:00:00Z","tweet_id":"1"}]"""
        var offline = false
        var manifest: IndexManifest? = null
        var ranges = mutableMapOf<Long, ByteArray>()
        var fullRange: ByteArray? = null

        override suspend fun fetchIndexManifest(repo: String): IndexManifest? = manifest
        override suspend fun fetchIndexRange(repo: String, account: String, offset: Long, length: Long): Pair<Int, ByteArray>? =
            fullRange?.let { 200 to it } ?: ranges[offset]?.let { 206 to it }
        override suspend fun fetchIndexBytes(repo: String, account: String): ByteArray {
            if (offline) throw IOException("offline")
            return body.toByteArray()
        }
    }

    @Test
    fun offlineFallbackRejectsMissingAndCorruptMonths() = runBlocking {
        val api = FakeApi()
        val store = OfflineIndexStore(api) { folder.root }
        assertEquals(listOf("2", "1"), store.load("repo", "acct")?.map { it.tweetId })
        api.offline = true
        assertEquals(listOf("2", "1"), store.load("repo", "acct")?.map { it.tweetId })
        val dir = File(folder.root, "index_cache/repo/acct")
        val month = File(dir, "2026-01.json")
        val original = month.readBytes()
        month.writeText("""{"timestamp":"2026-01-01T00:00:00Z","tweet_id":"3"}""")
        assertNull(store.load("repo", "acct"))
        month.writeBytes(original)
        assertEquals(2, store.load("repo", "acct")?.size)
        month.delete()
        assertNull(store.load("repo", "acct"))
    }

    @Test
    fun failedExplicitRefreshPreservesValidCache() {
        val api = FakeApi()
        val store = OfflineIndexStore(api) { folder.root }
        runBlocking { assertEquals(2, store.load("repo", "acct")?.size) }
        api.offline = true
        assertThrows(IOException::class.java) {
            runBlocking { store.load("repo", "acct", force = true) }
        }
        runBlocking { assertEquals(2, store.load("repo", "acct")?.size) }
    }

    @Test
    fun invalidRecordsCannotReplaceCacheButAnEmptyIndexCan() {
        val api = FakeApi()
        val store = OfflineIndexStore(api) { folder.root }
        runBlocking { assertEquals(2, store.load("repo", "acct")?.size) }
        api.body = "[{}]"
        assertThrows(IOException::class.java) {
            runBlocking { store.load("repo", "acct", force = true) }
        }
        api.offline = true
        runBlocking { assertEquals(listOf("2", "1"), store.load("repo", "acct")?.map { it.tweetId }) }
        api.offline = false
        api.body = "[]"
        runBlocking { assertEquals(emptyList<Tweet>(), store.load("repo", "acct", force = true)) }
    }

    @Test
    fun failedIncrementalUpdateDoesNotReplaceExistingMonths() = runBlocking {
        val api = FakeApi()
        val store = OfflineIndexStore(api) { folder.root }
        assertEquals(listOf("2", "1"), store.load("repo", "acct")?.map { it.tweetId })
        val feb = """{"timestamp":"2026-02-01T00:00:00Z","tweet_id":"4"}""".toByteArray()
        val jan = """{"timestamp":"2026-01-01T00:00:00Z","tweet_id":"3"}""".toByteArray()
        api.manifest = IndexManifest(range = true, total = 2, months = linkedMapOf(
            "2026-02" to MonthSpan(1, feb.size.toLong(), 1, hash(feb)),
            "2026-01" to MonthSpan(100, jan.size.toLong(), 1, hash(jan))
        ))
        api.ranges[1] = feb
        api.offline = true
        assertEquals(listOf("2", "1"), store.load("repo", "acct")?.map { it.tweetId })
        // 哈希和总条数匹配，但一月份整批缺少 ID，二月份的有效记录不能掩盖它。
        val goodManifest = requireNotNull(api.manifest)
        val invalid = "{}".toByteArray()
        api.manifest = goodManifest.copy(months = goodManifest.months +
            ("2026-01" to MonthSpan(100, invalid.size.toLong(), 1, hash(invalid))))
        api.ranges[100] = invalid
        assertEquals(listOf("2", "1"), store.load("repo", "acct")?.map { it.tweetId })

        api.manifest = goodManifest
        api.ranges[100] = jan
        assertEquals(listOf("4", "3"), store.load("repo", "acct")?.map { it.tweetId })
    }

    @Test
    fun legacyCacheWithoutManifestMigratesOffline() = runBlocking {
        val api = FakeApi()
        val store = OfflineIndexStore(api) { folder.root }
        assertEquals(2, store.load("repo", "acct")?.size)
        val dir = File(folder.root, "index_cache/repo/acct")
        File(dir, "_state.json").writeText("""{"months":{},"total":0}""")
        api.offline = true
        assertEquals(listOf("2", "1"), store.load("repo", "acct")?.map { it.tweetId })
        val migrated = File(dir, "_state.json").readText()
        org.junit.Assert.assertTrue(migrated.contains("\"version\":1"))
        File(dir, "2026-01.json").delete()
        assertNull(store.load("repo", "acct"))
    }

    @Test
    fun interleavedMonthsRemainReadableOffline() = runBlocking {
        val api = FakeApi().apply {
            body = """[{"timestamp":"2026-02-01","tweet_id":"2"},
                {"timestamp":"2026-01-01","tweet_id":"1"},{"timestamp":"2026-02-02","tweet_id":"3"}]"""
        }
        val store = OfflineIndexStore(api) { folder.root }
        assertEquals(3, store.load("repo", "acct")?.size)
        api.offline = true
        assertEquals(listOf("2", "1", "3"), store.load("repo", "acct")?.map { it.tweetId })
    }

    @Test
    fun rangeFullResponseUsesActualContent() = runBlocking {
        val api = FakeApi()
        val store = OfflineIndexStore(api) { folder.root }
        assertEquals(2, store.load("repo", "acct")?.size)
        api.manifest = IndexManifest(range = true, total = 2, months = linkedMapOf(
            "2026-02" to MonthSpan(1, 5, 1, "unrelated"),
            "2026-01" to MonthSpan(100, 5, 1, "unrelated")
        ))
        api.fullRange = """[{"timestamp":"2026-03-01T00:00:00Z","tweet_id":"5"}]""".toByteArray()
        assertEquals(listOf("5"), store.load("repo", "acct")?.map { it.tweetId })
        api.manifest = null
        api.offline = true
        assertEquals(listOf("5"), store.load("repo", "acct")?.map { it.tweetId })
    }

    private fun hash(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256").digest(bytes).take(8).joinToString("") { "%02x".format(it) }

    @Test
    fun migratedCacheMatchesManifestWithoutDownloadingAgain() = runBlocking {
        val api = FakeApi()
        val store = OfflineIndexStore(api) { folder.root }
        assertEquals(2, store.load("repo", "acct")?.size)
        val dir = File(folder.root, "index_cache/repo/acct")
        val state = File(dir, "_state.json")
        state.writeText("""{"months":{},"total":0}""")
        api.offline = true
        assertEquals(2, store.load("repo", "acct")?.size)
        val migrated = state.readText()
        val months = listOf("2026-02", "2026-01").associateWith {
            val bytes = File(dir, "$it.json").readBytes()
            MonthSpan(0L, bytes.size.toLong(), 1, hash(bytes))
        }
        api.manifest = IndexManifest(range = true, total = 2, months = months)
        assertEquals(2, store.load("repo", "acct")?.size)
        assertEquals(migrated, state.readText())
    }

    @Test
    fun completeStagingRecoversWhenCommittedDirectoryIsAbsent() = runBlocking {
        val api = FakeApi()
        val store = OfflineIndexStore(api) { folder.root }
        assertEquals(2, store.load("repo", "acct")?.size)
        val dir = File(folder.root, "index_cache/repo/acct")
        org.junit.Assert.assertTrue(dir.renameTo(File(dir.parentFile, "acct.staging")))
        api.offline = true
        assertEquals(2, store.load("repo", "acct")?.size)
        org.junit.Assert.assertTrue(dir.isDirectory)
    }

    @Test
    fun emptyIndexIsValidAndRecoverable() = runBlocking {
        val api = FakeApi().apply { body = "[]" }
        val store = OfflineIndexStore(api) { folder.root }
        assertEquals(emptyList<Tweet>(), store.load("repo", "acct"))
        val dir = File(folder.root, "index_cache/repo/acct")
        val trash = File(dir.parentFile, "acct.trash")
        org.junit.Assert.assertTrue(dir.renameTo(trash))
        api.offline = true
        assertEquals(emptyList<Tweet>(), store.load("repo", "acct"))
    }
}
