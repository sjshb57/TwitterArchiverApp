package io.github.twitterarchiver.util

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchUtilTest {
    @Test
    fun onlyNarrowsCompatibleTextQueries() {
        assertTrue(SearchUtil.canNarrowQuery("hello", "hello world"))
        assertTrue(SearchUtil.canNarrowQuery("存档", "存档管理"))
        assertFalse(SearchUtil.canNarrowQuery("t=123", "t=1234"))
        assertFalse(SearchUtil.canNarrowQuery("存档", "存档App"))
        assertFalse(SearchUtil.canNarrowQuery("hello", "help"))
    }
}
