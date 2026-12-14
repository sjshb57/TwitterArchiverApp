package io.github.twitterarchiver.data

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GitHubOperationExceptionTest {
    @Test
    fun distinguishesPermanentAndUncertainFailures() {
        assertTrue(GitHubOperationException(403, "", "1", null).permanent)
        assertFalse(GitHubOperationException(403, "", "0", null).permanent)
        assertFalse(GitHubOperationException(429, "", null, "60").permanent)
        assertFalse(GitHubOperationException(403, "secondary rate limit", "1", null).permanent)
        assertTrue(GitHubOperationException(422, "", null, null).definitive)
        assertFalse(GitHubOperationException(500, "", null, null).definitive)
        assertFalse(GitHubOperationException(408, "", null, null).definitive)
    }
}
