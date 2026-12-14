package io.github.twitterarchiver.viewmodel

import io.github.twitterarchiver.data.Profile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ArchiveIntegrityTest {
    private val item = MissingItem("repo", "account", "name")

    @Test
    fun bannerFailureDoesNotPreventAvatarCheck() = runBlocking {
        val result = checkIntegrityFields(item, "new.jpg", "old.jpg",
            { Profile(name = "name", banner = "banner.jpg") },
            { throw java.io.IOException("offline") },
            { false })
        assertEquals(item, result.failed)
        assertEquals(item, result.missingPinned)
        assertNull(result.missingBanner)
        assertEquals(item.copy(avatarName = "new.jpg"), result.missingAvatar)
    }

    @Test
    fun emptyProfileDoesNotReportMissingProfileFields() = runBlocking {
        val result = checkIntegrityFields(item, "new.jpg", "old.jpg",
            { Profile() }, { error("Must not check banner") }, { false })
        assertEquals(item, result.failed)
        assertNull(result.missingPinned)
        assertNull(result.missingBanner)
        assertEquals(item.copy(avatarName = "new.jpg"), result.missingAvatar)
    }
}
