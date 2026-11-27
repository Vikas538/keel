package com.keel.blocking

object BlockingRules {

    // ── Blocked porn domains ──────────────────────────────────────────────────

    val BLOCKED_DOMAINS = setOf(
        "pornhub.com", "xvideos.com", "xnxx.com", "redtube.com",
        "youporn.com", "tube8.com", "spankbang.com", "xhamster.com",
        "porn.com", "beeg.com", "eporner.com", "drtuber.com",
        "tnaflix.com", "txxx.com", "hclips.com", "nuvid.com",
        "hdzog.com", "icporn.com", "slutload.com", "cliphunter.com",
        "brazzers.com", "bangbros.com", "realitykings.com",
        "naughtyamerica.com", "mofos.com", "evilangel.com",
        "devilsfilm.com", "babes.com", "wicked.com",
        "chaturbate.com", "myfreecams.com", "livejasmin.com",
        "bongacams.com", "stripchat.com", "cam4.com", "camsoda.com",
        "onlyfans.com", "fansly.com", "manyvids.com", "clips4sale.com",
        "nhentai.net", "hentaifoundry.com", "rule34.xxx",
        "gelbooru.com", "e621.net", "e-hentai.org", "exhentai.org",
        "literotica.com", "qorno.com", "pornone.com",
        "pornpics.com", "pornmd.com", "porn300.com",
        "hellporno.com", "sunporno.com", "bigfuck.tv",
    )

    val BLOCKED_TLDS = setOf(".xxx", ".porn", ".adult", ".sex")

    val BLOCKED_DOMAIN_KEYWORDS = setOf(
        "porn", "xvideo", "hentai", "erotic", "nsfw",
        "xcafe", "xporn", "xxxx", "cumshot",
    )

    val BLOCKED_REDDIT_PATHS = setOf(
        "/r/nsfw", "/r/gonewild", "/r/realgirls", "/r/amateur",
        "/r/holdthemoan", "/r/cumsluts", "/r/boobs", "/r/tits",
        "/r/pussy", "/r/ass", "/r/sex", "/r/nsfw2", "/r/nsfwhardcore",
        "/r/pornhub", "/r/xvideos", "/r/celebnsfw", "/r/nudes",
        "/r/jerkofftocelebs", "/r/rateme", "/r/18_",
    )

    val BLOCKED_REDDIT_COMMUNITIES = setOf(
        "gonewild", "nsfw", "realgirls", "cumsluts", "holdthemoan",
        "celebnsfw", "nudes", "boobs", "jerkofftocelebs", "pornhub",
        "gooned", "nsfw2", "nsfwhardcore", "pornvids", "sex",
        "pussy", "ass", "tits", "naked", "onlyfans", "lewd",
        "hentai", "rule34", "ecchi", "erotica", "adult",
    )

    // ── NSFW keyword sets ─────────────────────────────────────────────────────

    val NSFW_DEFINITE = setOf(
        "cumshot", "cum shot", "blowjob", "blow job",
        "handjob", "hand job", "creampie", "pornstar", "porn star",
        "onlyfans", "only fans", "sex tape", "nude", "naked",
        "nsfw", "18+", "xxx",
    )

    val NSFW_SEARCH = setOf(
        "porn", "porno", "pornographic", "sex video", "sex clip",
        "nude", "nude video", "naked", "naked video", "hentai", "rule 34",
        "nsfw", "cumshot", "blowjob", "creampie", "pornstar",
        "onlyfans", "stripper", "camgirl", "leaked",
    )

    val PRIVATE_TITLE_SIGNALS = setOf(
        "new private tab", "new incognito tab",
        "private tab", "incognito tab",
    )

    val PRIVATE_SPLASH_SIGNALS = setOf(
        "you've gone private", "you've gone incognito",
        "you have gone private", "browsing privately",
    )

    // ── URL blocking logic ────────────────────────────────────────────────────

    fun isBlockedUrl(url: String): Boolean {
        val lower = url.lowercase().trim()
        if (BLOCKED_DOMAINS.any { lower.contains(it) }) return true
        if (BLOCKED_TLDS.any { lower.contains(it) }) return true
        if ("reddit.com" in lower && BLOCKED_REDDIT_PATHS.any { lower.contains(it) }) return true
        val domain = lower.removePrefix("https://").removePrefix("http://")
            .substringBefore("/").substringBefore("?")
        if (BLOCKED_DOMAIN_KEYWORDS.any { domain.contains(it) }) return true
        if ("reddit.com" in lower && ("search" in lower || "/r/" in lower)) {
            val query = lower.substringAfter("q=", "").substringBefore("&")
                .replace("+", " ").replace("%20", " ")
            if (NSFW_SEARCH.any { query.contains(it) }) return true
        }
        return false
    }

    fun isBlockedRedditCommunity(description: String): Boolean {
        val lower = description.lowercase()
        if (lower.equals("nsfw", ignoreCase = true)) return true
        if (lower.startsWith("r slash ")) {
            val sub = lower.removePrefix("r slash ").trim()
            if (BLOCKED_REDDIT_COMMUNITIES.any { sub.contains(it) }) return true
        }
        if (lower.startsWith("post title,")) {
            val title = lower.substringAfter(",")
            if (NSFW_DEFINITE.any { title.contains(it) }) return true
        }
        return false
    }

    fun containsNsfwSearchKeyword(text: String): Boolean {
        val lower = text.lowercase()
        return NSFW_SEARCH.any { lower.contains(it) }
    }

    fun containsNsfwDefiniteKeyword(text: String): Boolean {
        val lower = text.lowercase()
        return NSFW_DEFINITE.any { lower.contains(it) }
    }

    fun isPrivateBrowsingTitle(title: String): Boolean {
        val lower = title.lowercase()
        return PRIVATE_TITLE_SIGNALS.any { lower.contains(it) }
    }

    // ── DNS blocked-when-disabled domains ────────────────────────────────────

    val BLOCKED_WHEN_DISABLED = setOf(
        "twitter.com", "x.com", "t.co", "twimg.com", "abs.twimg.com",
        "reddit.com", "redd.it", "redditmedia.com", "redditstatic.com",
        "telegram.org", "t.me", "telegram.me", "telegra.ph",
    )

    fun isBlockedWhenDisabled(host: String): Boolean {
        val lower = host.lowercase()
        return BLOCKED_WHEN_DISABLED.any { lower == it || lower.endsWith(".$it") }
    }

    // Always-on DNS-level porn blocking (defense-in-depth, accessibility state doesn't matter)
    fun isDomainAlwaysBlocked(host: String): Boolean {
        val lower = host.lowercase()
        if (BLOCKED_DOMAINS.any { lower == it || lower.endsWith(".$it") }) return true
        if (BLOCKED_TLDS.any { lower.endsWith(it) }) return true
        if (BLOCKED_DOMAIN_KEYWORDS.any { lower.contains(it) }) return true
        return false
    }

    // ── DNS packet hostname extraction ────────────────────────────────────────

    fun extractHostname(query: ByteArray): String? {
        if (query.size < 13) return null
        val sb = StringBuilder()
        var pos = 12
        while (pos < query.size) {
            val len = query[pos++].toInt() and 0xFF
            if (len == 0) break
            if (pos + len > query.size) return null
            if (sb.isNotEmpty()) sb.append('.')
            sb.append(String(query, pos, len, Charsets.US_ASCII))
            pos += len
        }
        return sb.toString().lowercase().ifEmpty { null }
    }
}
