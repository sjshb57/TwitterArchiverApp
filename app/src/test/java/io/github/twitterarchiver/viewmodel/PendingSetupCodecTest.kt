package io.github.twitterarchiver.viewmodel

import io.github.twitterarchiver.data.GitHubOperationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PendingSetupCodecTest {
    @Test
    fun recoveryUsesRecordedStageInsteadOfGuessingWorkflowHistory() {
        val item = PendingSetup("repo", "", 1000L, repoCreated = false)
        assertEquals(SetupRecoveryPhase.CREATE_REPO, item.recoveryPhase)
        val created = item.copy(repoCreated = true)
        assertEquals(SetupRecoveryPhase.WAIT_FOR_WORKFLOW, created.recoveryPhase)
        val attempted = created.copy(dispatchAttemptAt = 2000L)
        assertEquals(SetupRecoveryPhase.VERIFY_DISPATCH, attempted.recoveryPhase)
        assertEquals(SetupRecoveryPhase.FINISH, attempted.copy(setupDispatched = true).recoveryPhase)
    }

    @Test
    fun missingWorkflowIsRetriableOnlyDuringWorkflowSetup() {
        val missing = GitHubOperationException(404, "not found", null, null)
        assertFalse(shouldPauseSetup(missing, waitingForWorkflow = true))
        assertTrue(shouldPauseSetup(missing, waitingForWorkflow = false))
        assertTrue(shouldPauseSetup(GitHubOperationException(403, "permission denied", "1", null), true))
    }

    @Test
    fun legacyRecordRemainsRecoverable() {
        val item = PendingSetupCodec.decode("repo\t2020-01-01\t1000").getValue("repo")
        assertTrue(item.repoCreated)
        assertFalse(item.setupDispatched)
        assertNull(item.issueNumber)
        assertEquals(1000L, item.dispatchAttemptAt)
    }

    @Test
    fun namesAreCaseInsensitiveAndOriginalNameIsPreserved() {
        val first = PendingSetup("Example", "", 1000L, 42)
        val duplicate = first.copy(repo = "EXAMPLE", issueNumber = 43)
        val decoded = PendingSetupCodec.decode(PendingSetupCodec.encode(mapOf("a" to first, "b" to duplicate)))
        assertEquals(mapOf("example" to first), decoded)
        assertEquals("example", pendingSetupKey("EXAMPLE"))
    }

    @Test
    fun uncertainCreationRequiresExplicitConfirmation() {
        assertEquals(CreationRecovery.PAUSE, creationRecovery(true, false))
        assertEquals(CreationRecovery.ADOPT, creationRecovery(true, true))
        assertEquals(CreationRecovery.CREATE, creationRecovery(false, false))
        assertEquals(CreationRecovery.WAIT, creationRecovery(null, true))
    }

    @Test
    fun failedIssueClosureRetainsDispatchedTaskAndRetryOnlyClosesIssue() = kotlinx.coroutines.runBlocking {
        val item = PendingSetup("repo", "", 1000L, 42, setupDispatched = true)
        var cleared = false
        val failed = completePendingApproval(item, { Result.failure(java.io.IOException("offline")) }, { cleared = true })
        assertTrue(failed.isFailure)
        assertFalse(cleared)
        val success = completePendingApproval(item, { number ->
            assertEquals(42, number)
            Result.success(Unit)
        }, { cleared = true })
        assertTrue(success.isSuccess)
        assertTrue(cleared)
    }

    @Test
    fun pendingCreationAndDispatchRoundTrip() {
        val pending = PendingSetup("repo", "", 1000L, 42, false, 2000L, false)
        val dispatched = pending.copy(repo = "other", repoCreated = true, setupDispatched = true,
            dispatchAttemptAt = 3000L, paused = true, lastError = "permission denied")
        val records = mapOf(pending.repo to pending, dispatched.repo to dispatched)
        assertEquals(records, PendingSetupCodec.decode(PendingSetupCodec.encode(records)))
    }
}
