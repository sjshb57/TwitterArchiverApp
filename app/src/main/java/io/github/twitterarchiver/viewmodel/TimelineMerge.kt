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
    for (month in ordered) if (month in freshMonths) add(months.getValue(month))
    add(recent)
    for (month in ordered) if (month !in freshMonths) add(months.getValue(month))
    out.sortWith(DateUtil.timeComparator(ascending = false) { it.epochMs })
    return out
}
