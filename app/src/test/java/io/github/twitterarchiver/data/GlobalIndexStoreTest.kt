package io.github.twitterarchiver.data

import kotlinx.coroutines.async
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class GlobalIndexStoreTest {
    @get:Rule val folder = TemporaryFolder()

    @Test
    fun manifestRequiresNumericFieldsAndCompleteStructure() {
        val empty = GitHubApi.parseGlobalMeta("""{"total":0,"accts":[],"shards":[]}""")
        assertEquals(0, empty.total)
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            GitHubApi.parseGlobalMeta("""{"accts":[],"shards":[]}""")
        }
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            GitHubApi.parseGlobalMeta("""{"total":1,"accts":[],"shards":[]}""")
        }
    }

    @Test
    fun invalidatedGenerationCannotCommit() {
        val generations = ShardGenerations()
        val old = generations.current("2026-01")
        generations.invalidate("2026-01")
        var writes = 0
        org.junit.Assert.assertFalse(generations.commit("2026-01", old) { writes++ })
        assertEquals(0, writes)
        org.junit.Assert.assertTrue(generations.commit("2026-01", generations.current("2026-01")) { writes++ })
        assertEquals(1, writes)
        org.junit.Assert.assertTrue(generations.commit("2026-02", 0) { writes++ })
        assertEquals(2, writes)
    }

    @Test
    fun deletionInvalidatesEveryQueuedMonthBeforeDownloadCanCommit() = kotlinx.coroutines.runBlocking {
        val generations = ShardGenerations()
        val months = listOf("2026-01", "2026-02")
        val captured = months.associateWith(generations::current)
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val deleted = kotlinx.coroutines.CompletableDeferred<Unit>()
        val downloader = async {
            started.complete(Unit)
            deleted.await()
            months.map { month -> generations.commit(month, captured.getValue(month)) { error("Stale commit") } }
        }
        started.await()
        months.forEach(generations::invalidate)
        deleted.complete(Unit)
        assertEquals(listOf(false, false), downloader.await())
    }

    @Test
    fun accountOrderIgnoresDisplayMetadata() {
        val first = listOf(IndexAccount("r", "a", n = "old"), IndexAccount("s", "b"))
        val updated = first.map { it.copy(n = "new", av = "avatar.png") }
        org.junit.Assert.assertTrue(sameAccountOrder(first, updated))
        org.junit.Assert.assertFalse(sameAccountOrder(first, updated.reversed()))
        org.junit.Assert.assertFalse(sameAccountOrder(null, updated))
    }

    @Test
    fun snapshotPreservesOriginalAccountTableAndDetectsCorruption() {
        val bytes = """{"posts":[]}""".toByteArray()
        val shard = GlobalShard("2026-01", 0, bytes.size.toLong(), GlobalIndexStore.hashOf(bytes))
        val snapshot = ShardSnapshot(shard, listOf(IndexAccount(r = "old", a = "old")))
        val file = folder.newFile()
        GlobalIndexStore.writeSnapshotFile(file, snapshot, bytes)
        val restored = requireNotNull(GlobalIndexStore.readSnapshotFile(file, shard.month))
        assertEquals(snapshot, restored.first)
        assertArrayEquals(bytes, restored.second)
        assertNull(GlobalIndexStore.readSnapshotFile(file, "2026-02"))
        file.appendBytes(byteArrayOf(0))
        assertNull(GlobalIndexStore.readSnapshotFile(file, shard.month))
    }
}
