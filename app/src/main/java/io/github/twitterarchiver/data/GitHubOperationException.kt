package io.github.twitterarchiver.data

internal class GitHubOperationException(
    val status: Int,
    message: String,
    remaining: String?,
    retryAfter: String?
) : java.io.IOException(message) {
    val definitive = status in 400..499 && status !in setOf(408, 409)
    val permanent = status in 400..499 && status !in setOf(408, 409, 429) &&
        !(status == 403 && (remaining == "0" || retryAfter != null ||
            message.contains("secondary rate limit", ignoreCase = true) ||
            message.contains("abuse detection", ignoreCase = true)))
}
