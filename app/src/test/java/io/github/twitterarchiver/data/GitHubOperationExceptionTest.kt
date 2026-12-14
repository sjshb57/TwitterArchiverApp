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
        assertFalse(GitHubOperationException(403, "", "1", "60").permanent)
        for (reason in listOf("secondary rate limit", "abuse detection")) {
            val error = GitHubOperationException(403, """{"message":"You have exceeded a $reason"}""", "1", null) {
                "请求过于频繁，请稍后再试"
            }
            assertTrue(error.kind is GitHubError.Kind.RateLimited)
            assertFalse(error.permanent)
        }
        assertTrue(GitHubOperationException(422, "", null, null).definitive)
        assertFalse(GitHubOperationException(500, "", null, null).definitive)
        assertFalse(GitHubOperationException(408, "", null, null).definitive)
    }
}
