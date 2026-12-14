package io.github.twitterarchiver.data

import kotlinx.serialization.Serializable

@Serializable
data class IndexAccount(
    val r: String = "",   // repo
    val a: String = "",   // account
    val u: String = "",   // @username
    val n: String = "",   // name
    val av: String = ""   // avatar 文件名
)

internal fun sameAccountOrder(first: List<IndexAccount>?, second: List<IndexAccount>): Boolean =
    first != null && first.size == second.size &&
        first.indices.all { i -> first[i].r == second[i].r && first[i].a == second[i].a }

/** 视频扩展名，用于把 media 列表分流到 image/ 与 video/ 两个目录 */
private val VIDEO_EXTS = setOf("mp4", "m4v", "mov", "webm")

data class GlobalPost(
    val acctIndex: Int,
    val text: String,
    val tweetId: String,
    val time: String,
    val media: List<String>,
    val replyCount: Int,
    val hasQuote: Boolean,
    val account: IndexAccount
) {
    val avatarUrl: String
        get() = if (account.av.isNotBlank())
            "${Config.snapshotsBase(account.r, account.a)}/avatar/${account.av}"
        else ""

    /** 媒体按扩展名分流：视频存在 video/ 目录，图片在 image/ 目录 */
    private fun isVideoName(n: String): Boolean =
        n.substringAfterLast('.', "").lowercase() in VIDEO_EXTS

    /** 图片直链（不含视频） */
    val mediaUrls: List<String>
        get() = media.filterNot(::isVideoName)
            .map { "${Config.snapshotsBase(account.r, account.a)}/image/$it" }

    /** 视频直链 */
    val videoUrls: List<String>
        get() = media.filter(::isVideoName)
            .map { "${Config.snapshotsBase(account.r, account.a)}/video/$it" }

    /** 排序用的毫秒时间戳。放进比较器里现算的话是 O(n log n) 次日期解析， */
    val epochMs: Long = io.github.twitterarchiver.util.DateUtil.epochMillis(time)

    /** 本地时区日期。不能直接截 T 前面——那既是 UTC 日期，又会把老格式的 Tue/Thu 截断。 */
    val displayDate: String = io.github.twitterarchiver.util.DateUtil.localDateOf(epochMs, time)

    /** 本地时区时间（HH:mm:ss），搜索结果条用来定位 */
    val displayTime: String
        get() = io.github.twitterarchiver.util.DateUtil.localTimeOf(epochMs, time)

    /** 是否转推（RT @xxx: ...）。RT 的引用原推在 html 里，需按需解析 */
    val isRetweet: Boolean get() = text.startsWith("RT @")

    /** 是否应显示"查看引用"（quote 引用 或 RT 转推） */
    val hasQuoteOrRt: Boolean get() = hasQuote || isRetweet
}

/** 跨账号回复（cross-replies.json 的一条） */
data class CrossReply(
    val acctIndex: Int,
    val tweetId: String,
    val text: String,
    val time: String,
    val replyToId: String
)

/** 回复链里的一项（统一主人回复、跨账号回复、被引用对象） */
data class ThreadItem(
    val tweetId: String,
    val authorName: String,
    val authorUsername: String,
    val authorAvatarUrl: String,
    val text: String,
    val images: List<String>,
    val time: String,
    val isOwner: Boolean,
    val isQuoted: Boolean,
    val epochMs: Long = io.github.twitterarchiver.util.DateUtil.epochMillis(time)
)

data class ThreadLoadResult(
    val quoted: QuotedTweet?,
    val items: List<ThreadItem>,
    val quoteFailed: Boolean = false,
    val repliesIncomplete: Boolean = false
)

/** 主推文的引用原推（转推/引用显示用） */
data class QuotedTweet(
    val authorName: String,
    val authorUsername: String,
    val authorAvatarUrl: String,
    val text: String,
    val images: List<String>
)
