package io.github.twitterarchiver.viewmodel

import io.github.twitterarchiver.data.Config
import io.github.twitterarchiver.data.CrossReply
import io.github.twitterarchiver.data.GitHubApi
import io.github.twitterarchiver.data.GlobalPost
import io.github.twitterarchiver.data.IndexAccount
import io.github.twitterarchiver.data.QuotedTweet
import io.github.twitterarchiver.data.Repository
import io.github.twitterarchiver.data.ThreadItem
import io.github.twitterarchiver.data.ThreadLoadResult
import io.github.twitterarchiver.data.Tweet
import io.github.twitterarchiver.util.DateUtil
import io.github.twitterarchiver.util.MediaUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal class ThreadLoader(
    private val api: GitHubApi,
    private val repository: Repository = Repository.shared
) {
    suspend fun load(
        post: GlobalPost,
        cross: suspend () -> Pair<List<CrossReply>, List<IndexAccount>>?
    ): ThreadLoadResult {
        val local = loadLocal(post)
        val remote = cross()
        return withContext(Dispatchers.Default) {
            mergeThread(post.tweetId, local, remote)
        }
    }

    private suspend fun loadLocal(post: GlobalPost): ThreadLoadResult = withContext(Dispatchers.Default) {
        val account = post.account
        val tweets = try {
            repository.getTweets(account.r, account.a)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            android.util.Log.w("ThreadLoader", "Account index load failed", e)
            return@withContext ThreadLoadResult(null, emptyList(), quoteFailed = post.hasQuoteOrRt, repliesIncomplete = true)
        }
        val index = tweets.associateBy { it.tweetId }
        val main = index[post.tweetId]
        var quoteFailed = false
        val quote = try {
            loadQuote(account, main, index)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            android.util.Log.w("ThreadLoader", "Embedded quote load failed", e)
            quoteFailed = true
            null
        }
        val replies = ownerReplies(post, tweets, index)
        ThreadLoadResult(quote, replies, quoteFailed || (post.hasQuoteOrRt && quote == null), repliesIncomplete = main == null)
    }

    private suspend fun loadQuote(
        account: IndexAccount,
        main: Tweet?,
        index: Map<String, Tweet>
    ): QuotedTweet? {
        if (main == null) return null
        if (main.hasQuoted && main.quotedId.isNotBlank()) {
            index[main.quotedId]?.let { quote ->
                return QuotedTweet(quote.authorName, quote.authorUsername, avatarUrl(account, quote.authorAvatar),
                    quote.bodyText.ifBlank { quote.text }, imageUrls(account, quote))
            }
        }
        val embedded = main.text.startsWith("RT @") || main.bodyText.startsWith("RT @") || main.embeddedImages.isNotEmpty()
        return if (embedded) api.fetchEmbeddedTweet(account.r, account.a, main.file, main.embeddedImages) else null
    }

    private fun ownerReplies(post: GlobalPost, tweets: List<Tweet>, index: Map<String, Tweet>): List<ThreadItem> {
        val replies = tweets.filter { !it.isVirtual && it.isReply && it.conversationId == post.tweetId }
            .sortedWith(DateUtil.timeComparator(ascending = true) { it.epochMs })
        val result = ArrayList<ThreadItem>()
        val seen = hashSetOf(post.tweetId)
        for (reply in replies) {
            val parent = reply.replyToId
            if (parent.isNotBlank() && parent !in seen) {
                index[parent]?.let { result.add(toItem(post.account, it)); seen.add(parent) }
            }
            if (seen.add(reply.tweetId)) result.add(toItem(post.account, reply))
        }
        return result
    }

    private fun toItem(account: IndexAccount, tweet: Tweet): ThreadItem {
        val owner = account.u.removePrefix("@")
        val isOwner = owner.isNotBlank() && tweet.authorUsername.removePrefix("@").equals(owner, ignoreCase = true)
        return ThreadItem(
            tweetId = tweet.tweetId,
            authorName = tweet.authorName,
            authorUsername = tweet.authorUsername,
            authorAvatarUrl = avatarUrl(account, tweet.authorAvatar),
            text = tweet.bodyText.ifBlank { tweet.text },
            images = imageUrls(account, tweet),
            time = tweet.timestamp,
            isOwner = isOwner,
            isQuoted = !isOwner && tweet.isVirtual
        )
    }

    private fun avatarUrl(account: IndexAccount, avatar: String): String =
        if (avatar.isBlank()) "" else "${Config.snapshotsBase(account.r, account.a)}/${MediaUtil.sanitizeRelPath(avatar)}"

    private fun imageUrls(account: IndexAccount, tweet: Tweet): List<String> =
        tweet.images.map { "${Config.snapshotsBase(account.r, account.a)}/image/${it.substringAfterLast('/')}" }
}

internal fun mergeThread(
    postId: String,
    local: ThreadLoadResult,
    cross: Pair<List<CrossReply>, List<IndexAccount>>?
): ThreadLoadResult {
    val seen = local.items.mapTo(hashSetOf(postId)) { it.tweetId }
    val items = local.items.toMutableList()
    var incomplete = local.repliesIncomplete || cross == null
    val accounts = cross?.second.orEmpty()
    cross?.first?.forEach { reply ->
        if (reply.tweetId in seen) return@forEach
        val account = accounts.getOrNull(reply.acctIndex)
        if (account == null) {
            incomplete = true
        } else {
            seen.add(reply.tweetId)
            items.add(ThreadItem(
                tweetId = reply.tweetId,
                authorName = account.n,
                authorUsername = account.u,
                authorAvatarUrl = if (account.av.isBlank()) "" else
                    "${Config.snapshotsBase(account.r, account.a)}/avatar/${account.av}",
                text = reply.text,
                images = emptyList(),
                time = reply.time,
                isOwner = false,
                isQuoted = false
            ))
        }
    }
    items.sortWith(DateUtil.timeComparator(ascending = true) { it.epochMs })
    return local.copy(items = items, repliesIncomplete = incomplete)
}
