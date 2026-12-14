package io.github.twitterarchiver.viewmodel

import io.github.twitterarchiver.data.GlobalPost
import io.github.twitterarchiver.util.DateUtil

internal fun mergeTimelinePosts(
    recent: List<GlobalPost>,
    months: Map<String, List<GlobalPost>>,
    freshMonths: Set<String>
): List<GlobalPost> {
    val seen = HashSet<String>()
    val out = ArrayList<GlobalPost>(recent.size + months.values.sumOf { it.size })
    val ordered = months.keys.sortedDescending()
    fun add(posts: List<GlobalPost>) {
        for (post in posts) if (seen.add(post.tweetId)) out.add(post)
    }
    ordered.filter { it in freshMonths }.forEach { add(months.getValue(it)) }
    add(recent)
    ordered.filterNot { it in freshMonths }.forEach { add(months.getValue(it)) }
    out.sortWith(DateUtil.timeComparator(ascending = false) { it.epochMs })
    return out
}
