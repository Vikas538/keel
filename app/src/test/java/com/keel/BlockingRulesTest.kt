package com.keel

import com.keel.blocking.BlockingRules
import org.junit.Assert.*
import org.junit.Test

class BlockingRulesTest {

    // ── URL blocking ──────────────────────────────────────────────────────────

    @Test fun blockedPornDomain() {
        assertTrue(BlockingRules.isBlockedUrl("https://www.pornhub.com/video/123"))
        assertTrue(BlockingRules.isBlockedUrl("pornhub.com"))
        assertTrue(BlockingRules.isBlockedUrl("https://xvideos.com/video"))
        assertTrue(BlockingRules.isBlockedUrl("https://xhamster.com"))
        assertTrue(BlockingRules.isBlockedUrl("https://onlyfans.com/user"))
        assertTrue(BlockingRules.isBlockedUrl("https://chaturbate.com"))
        assertTrue(BlockingRules.isBlockedUrl("https://nhentai.net"))
    }

    @Test fun blockedPornTld() {
        assertTrue(BlockingRules.isBlockedUrl("https://something.xxx"))
        assertTrue(BlockingRules.isBlockedUrl("https://something.porn"))
        assertTrue(BlockingRules.isBlockedUrl("https://something.adult"))
    }

    @Test fun blockedPornKeywordInDomain() {
        assertTrue(BlockingRules.isBlockedUrl("https://freeporn.example.com"))
        assertTrue(BlockingRules.isBlockedUrl("https://xporn.example.com"))
        assertTrue(BlockingRules.isBlockedUrl("https://hentai.example.com"))
    }

    @Test fun blockedRedditNsfwPath() {
        assertTrue(BlockingRules.isBlockedUrl("https://reddit.com/r/nsfw/"))
        assertTrue(BlockingRules.isBlockedUrl("https://www.reddit.com/r/gonewild"))
        assertTrue(BlockingRules.isBlockedUrl("https://reddit.com/r/nudes"))
        assertTrue(BlockingRules.isBlockedUrl("https://reddit.com/r/realgirls"))
    }

    @Test fun blockedRedditNsfwSearch() {
        assertTrue(BlockingRules.isBlockedUrl("https://reddit.com/search?q=porn"))
        assertTrue(BlockingRules.isBlockedUrl("https://reddit.com/search?q=nsfw+video"))
        assertTrue(BlockingRules.isBlockedUrl("https://reddit.com/r/pics/search?q=nude"))
    }

    @Test fun allowedSafeSites() {
        assertFalse(BlockingRules.isBlockedUrl("https://www.google.com"))
        assertFalse(BlockingRules.isBlockedUrl("https://reddit.com/r/programming"))
        assertFalse(BlockingRules.isBlockedUrl("https://reddit.com/r/androiddev"))
        assertFalse(BlockingRules.isBlockedUrl("https://twitter.com/home"))
        assertFalse(BlockingRules.isBlockedUrl("https://youtube.com/watch?v=abc"))
        assertFalse(BlockingRules.isBlockedUrl("https://github.com"))
    }

    // ── Reddit community blocking ─────────────────────────────────────────────

    @Test fun blockedRedditCommunityDescriptions() {
        assertTrue(BlockingRules.isBlockedRedditCommunity("nsfw"))
        assertTrue(BlockingRules.isBlockedRedditCommunity("r slash gonewild"))
        assertTrue(BlockingRules.isBlockedRedditCommunity("r slash nsfw2"))
        assertTrue(BlockingRules.isBlockedRedditCommunity("r slash nudes"))
        assertTrue(BlockingRules.isBlockedRedditCommunity("post title, blowjob video"))
        assertTrue(BlockingRules.isBlockedRedditCommunity("post title, cumshot gif"))
    }

    @Test fun allowedRedditCommunityDescriptions() {
        assertFalse(BlockingRules.isBlockedRedditCommunity("r slash programming"))
        assertFalse(BlockingRules.isBlockedRedditCommunity("r slash androiddev"))
        assertFalse(BlockingRules.isBlockedRedditCommunity("post title, cute puppy photo"))
    }

    // ── NSFW keyword detection ────────────────────────────────────────────────

    @Test fun detectNsfwSearchKeywords() {
        assertTrue(BlockingRules.containsNsfwSearchKeyword("watch porn online"))
        assertTrue(BlockingRules.containsNsfwSearchKeyword("hentai videos"))
        assertTrue(BlockingRules.containsNsfwSearchKeyword("nude pics leaked"))
        assertTrue(BlockingRules.containsNsfwSearchKeyword("onlyfans content"))
    }

    @Test fun ignoreCleanSearchKeywords() {
        assertFalse(BlockingRules.containsNsfwSearchKeyword("kotlin programming"))
        assertFalse(BlockingRules.containsNsfwSearchKeyword("android development"))
        assertFalse(BlockingRules.containsNsfwSearchKeyword("how to cook pasta"))
    }

    @Test fun detectDefiniteNsfwKeywords() {
        assertTrue(BlockingRules.containsNsfwDefiniteKeyword("cumshot video"))
        assertTrue(BlockingRules.containsNsfwDefiniteKeyword("blowjob clip"))
        assertTrue(BlockingRules.containsNsfwDefiniteKeyword("nude selfie"))
        assertTrue(BlockingRules.containsNsfwDefiniteKeyword("NSFW warning"))
        assertTrue(BlockingRules.containsNsfwDefiniteKeyword("XXX content"))
    }

    // ── Private browsing detection ────────────────────────────────────────────

    @Test fun detectPrivateBrowsing() {
        assertTrue(BlockingRules.isPrivateBrowsingTitle("New private tab"))
        assertTrue(BlockingRules.isPrivateBrowsingTitle("New Incognito Tab"))
        assertTrue(BlockingRules.isPrivateBrowsingTitle("Private tab — Brave"))
    }

    @Test fun ignoreNormalBrowsing() {
        assertFalse(BlockingRules.isPrivateBrowsingTitle("Google Chrome"))
        assertFalse(BlockingRules.isPrivateBrowsingTitle("reddit.com — Brave"))
    }

    // ── DNS-when-disabled blocking ────────────────────────────────────────────

    @Test fun blockedWhenDisabled() {
        assertTrue(BlockingRules.isBlockedWhenDisabled("twitter.com"))
        assertTrue(BlockingRules.isBlockedWhenDisabled("www.twitter.com"))
        assertTrue(BlockingRules.isBlockedWhenDisabled("api.twitter.com"))
        assertTrue(BlockingRules.isBlockedWhenDisabled("reddit.com"))
        assertTrue(BlockingRules.isBlockedWhenDisabled("www.reddit.com"))
        assertTrue(BlockingRules.isBlockedWhenDisabled("telegram.org"))
    }

    @Test fun notBlockedWhenDisabled() {
        assertFalse(BlockingRules.isBlockedWhenDisabled("google.com"))
        assertFalse(BlockingRules.isBlockedWhenDisabled("youtube.com"))
        assertFalse(BlockingRules.isBlockedWhenDisabled("github.com"))
    }

    // ── DNS packet hostname extraction ────────────────────────────────────────

    @Test fun extractHostnameFromDnsQuery() {
        // DNS query for "example.com" — standard wire format
        // 12 bytes header + labels: \x07example\x03com\x00
        val query = byteArrayOf(
            0,0, 0,0, 0,1, 0,0, 0,0, 0,0,     // 12-byte header
            7, 'e'.code.toByte(), 'x'.code.toByte(), 'a'.code.toByte(),
               'm'.code.toByte(), 'p'.code.toByte(), 'l'.code.toByte(), 'e'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0
        )
        assertEquals("example.com", BlockingRules.extractHostname(query))
    }

    @Test fun extractSubdomainHostname() {
        // DNS query for "api.twitter.com"
        val query = byteArrayOf(
            0,0, 0,0, 0,1, 0,0, 0,0, 0,0,
            3, 'a'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(),
            7, 't'.code.toByte(), 'w'.code.toByte(), 'i'.code.toByte(),
               't'.code.toByte(), 't'.code.toByte(), 'e'.code.toByte(), 'r'.code.toByte(),
            3, 'c'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte(),
            0
        )
        assertEquals("api.twitter.com", BlockingRules.extractHostname(query))
    }

    @Test fun rejectTooShortDnsQuery() {
        assertNull(BlockingRules.extractHostname(byteArrayOf(1, 2, 3)))
    }

    // ── Always-on DNS porn domain blocking ───────────────────────────────────

    @Test fun domainAlwaysBlockedForPornSites() {
        assertTrue(BlockingRules.isDomainAlwaysBlocked("pornhub.com"))
        assertTrue(BlockingRules.isDomainAlwaysBlocked("www.pornhub.com"))
        assertTrue(BlockingRules.isDomainAlwaysBlocked("xvideos.com"))
        assertTrue(BlockingRules.isDomainAlwaysBlocked("chaturbate.com"))
        assertTrue(BlockingRules.isDomainAlwaysBlocked("nhentai.net"))
        assertTrue(BlockingRules.isDomainAlwaysBlocked("some.xxx"))
        assertTrue(BlockingRules.isDomainAlwaysBlocked("site.porn"))
    }

    @Test fun domainNotAlwaysBlockedForNormalSites() {
        assertFalse(BlockingRules.isDomainAlwaysBlocked("google.com"))
        assertFalse(BlockingRules.isDomainAlwaysBlocked("reddit.com"))
        assertFalse(BlockingRules.isDomainAlwaysBlocked("twitter.com"))
        assertFalse(BlockingRules.isDomainAlwaysBlocked("youtube.com"))
    }
}
