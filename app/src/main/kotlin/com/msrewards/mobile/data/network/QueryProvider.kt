package com.msrewards.mobile.data.network

import com.msrewards.mobile.data.engine.RewardsParsers.asArr
import com.msrewards.mobile.data.engine.RewardsParsers.asObj
import com.msrewards.mobile.data.engine.RewardsParsers.strOrEmpty
import kotlinx.serialization.json.Json
import java.util.Locale

class QueryProvider(private val http: RewardsHttpClient) {

    private val json = Json { ignoreUnknownKeys = true }
    private val titleRegex = Regex("<title>(?:<!\\[CDATA\\[)?([^<\\]]+)(?:\\]\\]>)?</title>", RegexOption.IGNORE_CASE)

    suspend fun loadQueries(
        accountCountry: String = "",
        accountLanguage: String = ""
    ): List<String> {
        val collected = LinkedHashSet<String>()
        val cc = accountCountry.ifBlank { Locale.getDefault().country.ifBlank { "US" } }.uppercase()
        val lang = accountLanguage.ifBlank { Locale.getDefault().language.ifBlank { "en" } }
            .substringBefore('-')
            .lowercase()

        // 1. Google Trends RSS
        runCatching {
            val res = http.get("https://trends.google.com/trending/rss?geo=$cc")
            if (res.isSuccessful) {
                titleRegex.findAll(res.body)
                    .map { decodeXmlEntities(it.groupValues[1].trim()) }
                    .filter { it.length in 3..60 && !it.equals("Daily Search Trends", ignoreCase = true) }
                    .forEach { collected.add(it) }
            }
        }

        // 2. Wikipedia random titles in account language
        runCatching {
            val url = "https://$lang.wikipedia.org/w/api.php?action=query&format=json&list=random&rnnamespace=0&rnlimit=30"
            val res = http.get(url, mapOf("User-Agent" to http.deviceIdentity.desktopUserAgent))
            if (res.isSuccessful) {
                val root = json.parseToJsonElement(res.body).asObj()
                root?.get("query").asObj()?.get("random").asArr()?.forEach { item ->
                    val title = item.asObj()?.strOrEmpty("title")?.trim()
                    if (!title.isNullOrBlank() && title.length in 3..60) {
                        collected.add(title)
                    }
                }
            }
        }

        // 3. Hacker News front page
        runCatching {
            val res = http.get("https://hn.algolia.com/api/v1/search?tags=front_page&hitsPerPage=40")
            if (res.isSuccessful) {
                json.parseToJsonElement(res.body).asObj()?.get("hits").asArr()?.forEach { hit ->
                    val title = hit.asObj()?.strOrEmpty("title")?.trim()
                    if (!title.isNullOrBlank() && title.length in 5..70) {
                        collected.add(title)
                    }
                }
            }
        }

        // 4. Google News RSS localized to account country & language
        runCatching {
            val res = http.get("https://news.google.com/rss?hl=$lang&gl=$cc&ceid=$cc:$lang")
            if (res.isSuccessful) {
                titleRegex.findAll(res.body)
                    .map { decodeXmlEntities(it.groupValues[1].trim()).substringBefore(" - ") }
                    .filter { it.length in 4..65 && !it.contains("Google News", ignoreCase = true) }
                    .forEach { collected.add(it) }
            }
        }

        // 5. Reddit
        if (collected.size < 60) {
            for (sub in listOf("todayilearned", "worldnews", "technology")) {
                runCatching {
                    val res = http.get(
                        "https://www.reddit.com/r/$sub.json?limit=25",
                        mapOf("User-Agent" to http.deviceIdentity.desktopUserAgent)
                    )
                    if (res.isSuccessful) {
                        json.parseToJsonElement(res.body).asObj()
                            ?.get("data").asObj()
                            ?.get("children").asArr()
                            ?.forEach { child ->
                                val title = child.asObj()?.get("data").asObj()?.strOrEmpty("title")?.trim()
                                    ?.removePrefix("TIL ")?.removePrefix("that ")
                                if (!title.isNullOrBlank() && title.length in 5..70) {
                                    collected.add(title)
                                }
                            }
                    }
                }
            }
        }

        // 6. BBC & Guardian RSS
        for (feed in listOf(
            "https://feeds.bbci.co.uk/news/world/rss.xml",
            "https://www.theguardian.com/world/rss"
        )) {
            if (collected.size >= 100) break
            runCatching {
                val res = http.get(feed)
                if (res.isSuccessful) {
                    titleRegex.findAll(res.body)
                        .map { decodeXmlEntities(it.groupValues[1].trim()) }
                        .filter { it.length in 5..65 && !it.contains("BBC News", ignoreCase = true) && !it.contains("The Guardian", ignoreCase = true) }
                        .forEach { collected.add(it) }
                }
            }
        }

        // 7. Built-in fallback list
        collected.addAll(FALLBACK_QUERIES)

        return collected.shuffled()
    }

    private fun decodeXmlEntities(text: String): String =
        text.replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")

    companion object {
        private val FALLBACK_QUERIES = listOf(
            "weather forecast this week",
            "space telescope new images",
            "healthy meal prep ideas",
            "best hiking trails nearby",
            "electric car range comparison",
            "history of coffee beans",
            "solar panel efficiency 2026",
            "learn guitar chords beginner",
            "national parks travel guide",
            "renewable energy news",
            "classic books to read",
            "home workout routine",
            "mountain photography tips",
            "sourdough bread recipe",
            "world chess championship",
            "ocean conservation projects",
            "botanical gardens architecture",
            "astronomy night sky calendar",
            "mediterranean diet recipes",
            "urban gardening balcony",
            "vintage camera lenses",
            "minimalist desk setup",
            "cycling routes europe",
            "piano scales practice",
            "wildlife documentaries",
            "ceramic pottery techniques",
            "japan autumn travel itinerary",
            "podcast recommendations science",
            "indoor plants low light",
            "running marathon training plan",
            "origami geometric patterns",
            "artisan tea varieties",
            "volcano geology explained",
            "marine biology coral reefs",
            "northern lights forecast",
            "acoustic guitar maintenance",
            "historical castles europe",
            "vegetarian pasta dishes",
            "sustainable fashion brands",
            "espresso extraction guide"
        )
    }
}
