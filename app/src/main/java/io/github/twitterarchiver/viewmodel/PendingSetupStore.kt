package io.github.twitterarchiver.viewmodel

import android.content.Context
import io.github.twitterarchiver.data.GitHubOperationException

data class PendingSetup(
    val repo: String,
    val since: String,
    val createdAt: Long,
    val issueNumber: Int? = null,
    val setupDispatched: Boolean = false,
    val lastAttemptAt: Long = 0L,
    val repoCreated: Boolean = true,
    val dispatchAttemptAt: Long = 0L,
    val paused: Boolean = false,
    val lastError: String = ""
)

internal fun pendingSetupKey(name: String): String = name.lowercase(java.util.Locale.ROOT)

internal enum class SetupRecoveryPhase { CREATE_REPO, WAIT_FOR_WORKFLOW, VERIFY_DISPATCH, FINISH }

internal val PendingSetup.recoveryPhase: SetupRecoveryPhase
    get() = when {
        !repoCreated -> SetupRecoveryPhase.CREATE_REPO
        setupDispatched -> SetupRecoveryPhase.FINISH
        dispatchAttemptAt == 0L -> SetupRecoveryPhase.WAIT_FOR_WORKFLOW
        else -> SetupRecoveryPhase.VERIFY_DISPATCH
    }

internal fun shouldPauseSetup(error: Throwable, waitingForWorkflow: Boolean): Boolean =
    (error as? GitHubOperationException)?.let { it.permanent && !(waitingForWorkflow && it.status == 404) } == true

internal enum class CreationRecovery { CREATE, ADOPT, PAUSE, WAIT }

internal fun creationRecovery(exists: Boolean?, confirmed: Boolean): CreationRecovery = when (exists) {
    true -> if (confirmed) CreationRecovery.ADOPT else CreationRecovery.PAUSE
    false -> CreationRecovery.CREATE
    null -> CreationRecovery.WAIT
}

internal suspend fun completePendingApproval(
    item: PendingSetup,
    closeIssue: suspend (Int) -> Result<Unit>,
    clear: suspend () -> Unit
): Result<Unit> {
    check(item.setupDispatched)
    val result = item.issueNumber?.let { closeIssue(it) } ?: Result.success(Unit)
    if (result.isSuccess) clear()
    return result
}

internal class PendingSetupStore(context: Context) {
    private val prefs = context.getSharedPreferences("integrity_check", Context.MODE_PRIVATE)

    fun read(): Map<String, PendingSetup> =
        PendingSetupCodec.decode(prefs.getString("pending_setup", "").orEmpty())

    @Synchronized
    fun update(name: String, change: (PendingSetup?) -> PendingSetup?): Map<String, PendingSetup> {
        val map = read().toMutableMap()
        val key = pendingSetupKey(name)
        val next = change(map[key])
        if (next == null) map.remove(key) else map[key] = next
        val encoded = PendingSetupCodec.encode(map)
        check(prefs.edit().putString("pending_setup", encoded).commit()) { "Pending setup persistence failed" }
        return map
    }
}

internal object PendingSetupCodec {
    fun decode(raw: String): Map<String, PendingSetup> =
        raw.lineSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { line ->
                val p = line.split('\t')
                if (p.size < 3) null
                else PendingSetup(
                    p[0], p[1], p[2].toLongOrNull() ?: 0L,
                    p.getOrNull(3)?.toIntOrNull(), p.getOrNull(4) == "true",
                    p.getOrNull(5)?.toLongOrNull() ?: 0L,
                    p.getOrNull(6) != "false",
                    p.getOrNull(7)?.toLongOrNull() ?: if (p.getOrNull(6) != "false" && p.getOrNull(4) != "true")
                        (p.getOrNull(5)?.toLongOrNull()?.takeIf { it > 0 } ?: p[2].toLongOrNull() ?: 0L) else 0L,
                    p.getOrNull(8) == "true", p.getOrNull(9).orEmpty()
                )
            }.fold(linkedMapOf<String, PendingSetup>()) { map, item ->
                map.putIfAbsent(pendingSetupKey(item.repo), item)
                map
            }

    fun encode(map: Map<String, PendingSetup>): String = map.values.joinToString("\n") {
        listOf(it.repo, it.since, it.createdAt, it.issueNumber ?: "", it.setupDispatched, it.lastAttemptAt, it.repoCreated,
            it.dispatchAttemptAt, it.paused, it.lastError.replace(Regex("[\\r\\n\\t]"), " ")).joinToString("\t")
    }
}
