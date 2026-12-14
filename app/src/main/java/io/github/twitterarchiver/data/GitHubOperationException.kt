package io.github.twitterarchiver.data

internal class GitHubOperationException(
    val status: Int,
    body: String,
    remaining: String?,
    retryAfter: String?,
    resetEpoch: String? = null,
    describe: (GitHubError.Kind) -> String = GitHubError::describe
) : java.io.IOException() {
    val kind = GitHubError.classify(status, body, remaining, resetEpoch, retryAfter)
    override val message = describe(kind)
    val definitive = status in 400..499 && status !in setOf(408, 409)
    val permanent = definitive && kind !is GitHubError.Kind.RateLimited && kind !is GitHubError.Kind.QuotaExhausted
}
