package io.github.twitterarchiver.viewmodel

import io.github.twitterarchiver.data.ArchiveRepo
import io.github.twitterarchiver.data.Repository
import io.github.twitterarchiver.data.Profile
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.ensureActive

internal data class ArchiveIntegrity(
    val missingBanner: MissingItem? = null,
    val missingPinned: MissingItem? = null,
    val missingAvatar: MissingItem? = null,
    val failed: MissingItem? = null
)

internal suspend fun checkArchiveIntegrity(
    repo: Repository,
    arc: ArchiveRepo,
    latestAvatar: Map<String, String>?
): ArchiveIntegrity {
    val item = MissingItem(arc.repoName, arc.account, arc.displayName)
    val avatar = latestAvatar?.get("${arc.repoName}/${arc.account}").orEmpty()
    val listAvatar = arc.avatar.orEmpty().substringAfterLast('/').ifBlank { "avatar.jpg" }
    return checkIntegrityFields(
        item, avatar.takeIf { latestAvatar != null }, listAvatar,
        { repo.getFreshProfile(arc.repoName, arc.account) },
        { repo.bannerExists(arc.repoName, arc.account, it) },
        { repo.snapshotFileExists(arc.repoName, arc.account, "avatar/$it") }
    )
}

internal suspend fun checkIntegrityFields(
    item: MissingItem,
    avatar: String?,
    listAvatar: String,
    loadProfile: suspend () -> Profile,
    bannerExists: suspend (String) -> Boolean,
    avatarExists: suspend (String) -> Boolean
): ArchiveIntegrity {
    var failed = avatar == null
    suspend fun <T> probe(action: suspend () -> T): T? = try {
        action()
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        currentCoroutineContext().ensureActive()
        failed = true
        null
    }
    val profile = probe {
        loadProfile().also { require(it.name.isNotBlank() || it.username.isNotBlank()) }
    }
    val missingPinned = item.takeIf { profile?.pinned?.isBlank() == true }
    val missingBanner = profile?.let { p ->
        item.takeIf { probe { bannerExists(p.banner) } == false }
    }
    val missingAvatar = if (!avatar.isNullOrBlank() && avatar != listAvatar) {
        item.copy(avatarName = avatar).takeIf { probe { avatarExists(avatar) } == false }
    } else null
    return ArchiveIntegrity(missingBanner, missingPinned, missingAvatar, item.takeIf { failed })
}

internal data class IntegrityReport(
    val checked: Int,
    val missingBanner: List<MissingItem>,
    val missingPinned: List<MissingItem>,
    val missingAvatar: List<MissingItem>,
    val failures: List<MissingItem>
)

internal suspend fun scanArchiveIntegrity(
    repo: Repository,
    archives: List<ArchiveRepo>,
    latestAvatar: Map<String, String>?,
    onProgress: (IntegrityReport) -> Unit
): IntegrityReport = coroutineScope {
    val gate = Semaphore(16)
    val lock = Mutex()
    val results = ArrayList<ArchiveIntegrity>()
    fun report(): IntegrityReport {
        fun List<MissingItem>.uniqueSorted() = distinctBy { it.repo to it.account }.sortedBy { it.displayName }
        return IntegrityReport(
            results.size,
            results.mapNotNull { it.missingBanner }.uniqueSorted(),
            results.mapNotNull { it.missingPinned }.uniqueSorted(),
            results.mapNotNull { it.missingAvatar }.uniqueSorted(),
            results.mapNotNull { it.failed }.uniqueSorted()
        )
    }
    archives.map { arc ->
        async {
            val result = gate.withPermit { checkArchiveIntegrity(repo, arc, latestAvatar) }
            lock.withLock {
                results.add(result)
                if (results.size % 8 == 0 && results.size < archives.size) onProgress(report())
            }
        }
    }.awaitAll()
    report().also { if (it.checked > 0) onProgress(it) }
}
