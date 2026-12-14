package io.github.twitterarchiver.viewmodel

import io.github.twitterarchiver.data.Tweet
import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderFeedTest {
    @Test
    fun preservesOrderAndSeparatesPinnedPostsAndReplies() {
        val tweets = listOf(
            Tweet(file = "1.html", tweetId = "1"),
            Tweet(file = "2.html", tweetId = "2", isReply = true),
            Tweet(file = "3.html", tweetId = "3", isPinned = true),
            Tweet(file = "4.html", tweetId = "4", isVirtual = true),
            Tweet(tweetId = "5"),
            Tweet(file = "6.html", tweetId = "6")
        )
        val feed = buildReaderFeed(tweets, "6")
        assertEquals(listOf("3", "6", "1"), feed.posts.map { it.tweetId })
        assertEquals(listOf("2"), feed.replies.map { it.tweetId })
    }
}
