package live.hanab.client.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.HttpUrl.Companion.toHttpUrl
import live.hanab.client.game.Variants
import live.hanab.client.protocol.GameSummary
import live.hanab.client.protocol.GamePage
import live.hanab.client.protocol.ProtocolJson
import live.hanab.client.protocol.PublicPageTableProfile
import kotlinx.serialization.builtins.ListSerializer
import live.hanab.client.protocol.VariantBestScores
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** One finished game in a player's history, as the site's `/api/v1/history/<name>` lists it (a [GameSummary]). */
data class HistoryRow(
    val id: Int = 0,
    val numPlayers: Int = 0,
    val score: Int = 0,
    /** The variant's recipe, which is how the site identifies it. */
    val recipe: String = "",
    /** The variant's name, as the site gives it with the game. */
    val variantName: String = "",
    /** Everyone at the table. */
    val playerNames: List<String> = emptyList(),
    /** Like "2026-10-25T01:44:52.123Z". */
    val finishedAt: String = "",
) {
    val date: String get() = finishedAt.substringBefore("T")
    fun others(me: String): List<String> = playerNames.filter { it.isNotBlank() && !it.equals(me, ignoreCase = true) }

    companion object {
        fun of(g: GameSummary) = HistoryRow(g.gameId, g.playerNames.size, g.score, g.options.variantRecipe, g.variantName, g.playerNames, g.finishedAt)
    }
}

data class HistoryPage(val total: Int, val rows: List<HistoryRow>)

/** A player's best score in a variant at one table size; [max] is the most that variant allows. */
data class BestScore(
    val score: Int,
    val max: Int,
    /** The score was made with an option (e.g. empty clues) that keeps it counting as a normal one. */
    val modified: Boolean = false,
)

/** One row of the stats grid: how a player did in one variant. */
data class VariantRow(
    val variant: String,
    /** Games played in the variant; 0 when the page does not say (see [ProfilePage.hasGames]). */
    val games: Int,
    /** Best scores for 2 to 5 players, in that order. */
    val best: List<BestScore>,
    /** Null when there is no finished game to average. */
    val average: Double?,
    val strikeoutRate: Double?,
)

/** What the website's profile page ("/scores/<name>") shows: the facts at the top and the grid of variants. */
data class ProfilePage(
    val facts: List<Pair<String, String>>,
    val rows: List<VariantRow>,
    /** False when the rows have no [VariantRow.average] or [VariantRow.strikeoutRate] to show (the website's page). */
    val hasAverages: Boolean = true,
    /** False when the rows have no [VariantRow.games] to show (the website's best scores page does not count them). */
    val hasGames: Boolean = true,
)

/** The site says this (HTTP 404) when the name is not a player. */
class NoSuchPlayer : Exception("That player does not exist.")

/**
 * The public, read-only side of hanab.live (no sign-in needed): game history and stats both come from its JSON API.
 */
object ProfileApi {
    const val HISTORY_PAGE_SIZE = 20

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private fun get(url: String, json: Boolean = true): String {
        val request = Request.Builder().url(url).apply { if (json) header("Accept", "application/json") }.build()
        http.newCall(request).execute().use { resp ->
            if (resp.code == 404) throw NoSuchPlayer()
            if (!resp.isSuccessful) error("The server answered ${resp.code}")
            return resp.body?.string().orEmpty()
        }
    }

    /** The website's export of a finished game (players, deck and every action), as text. */
    /** The website's list of its variants (name and recipe): it has more than the bundled copy of its data. */
    suspend fun variantList(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val root = ProtocolJson.parseToJsonElement(get("https://$BASE_HOST/api/v1/variants")) as kotlinx.serialization.json.JsonArray
        root.mapNotNull { e ->
            val o = e as? kotlinx.serialization.json.JsonObject ?: return@mapNotNull null
            val name = (o["name"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            val recipe = (o["recipe"] as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (name != null && recipe != null) name to recipe else null
        }
    }

    suspend fun export(id: Long): String = withContext(Dispatchers.IO) { WireAdapter.legacyExport(get("https://$BASE_HOST/export/$id", json = false)) }

    /** The names of the variants to filter the games by: the app's own list. */
    fun variantNames(): List<String> = Variants.allNames().values.toList()

    /**
     * The stats of [name]: the facts from the site's profile JSON, and the best scores from its best scores JSON.
     * Without the scores the facts are still shown.
     */
    suspend fun scores(name: String): ProfilePage = withContext(Dispatchers.IO) {
        val url = "https://$BASE_HOST/api/v1/profile".toHttpUrl().newBuilder().addPathSegment(name).build()
        val facts = ProtocolJson.decodeFromString(PublicPageTableProfile.serializer(), get(url.toString()))
        val scoresUrl = "https://$BASE_HOST/api/v1/best-scores".toHttpUrl().newBuilder().addPathSegment(name).build()
        val rows = runCatching { parseBestScores(get(scoresUrl.toString())) }.getOrNull().orEmpty()
        profileOf(facts, rows)
    }

    /**
     * One page ([HISTORY_PAGE_SIZE] games, counting from page 0) of [name]'s games, newest first, optionally only
     * those with this many players and/or this variant.
     */
    suspend fun history(name: String, page: Int, players: Int? = null, recipe: String? = null): HistoryPage =
        withContext(Dispatchers.IO) {
            val url = "https://$BASE_HOST/api/v1/history".toHttpUrl().newBuilder()
                .addPathSegment(name)
                .addQueryParameter("offset", (page * HISTORY_PAGE_SIZE).toString())
                .addQueryParameter("limit", HISTORY_PAGE_SIZE.toString())
                .apply {
                    if (players != null) addQueryParameter("filter[numPlayers]", players.toString())
                    if (recipe != null) addQueryParameter("filter[recipe]", recipe)
                }
                .build()
            val page = ProtocolJson.decodeFromString(GamePage.serializer(), get(url.toString()))
            HistoryPage(page.total.toInt(), page.games.map(HistoryRow::of))
        }
}

/** The rows of the site's best scores answer (`/api/v1/best-scores/<name>`). */
fun parseBestScores(json: String): List<VariantRow> =
    ProtocolJson.decodeFromString(ListSerializer(VariantBestScores.serializer()), json).map(::variantRow)

/** The facts the website's profile shows (from `/api/v1/profile/<name>`), with the [rows] of the best scores grid. */
fun profileOf(profile: PublicPageTableProfile, rows: List<VariantRow> = emptyList()): ProfilePage {
    val s = profile.statistics
    val facts = buildList {
        add("Date joined" to s.dateJoined.substringBefore("T"))
        add("Games played" to "${s.numGames} (${s.numGamesNormal} finished normally)")
        add("Time spent playing" to durationText(s.timePlayedSeconds * 1000))
        if (s.timeReviewedSeconds > 0) add("Time spent reviewing" to durationText(s.timeReviewedSeconds * 1000))
        s.bestStreak?.let { add("Longest streak" to "${it.length} max scores in a row (${it.numPlayers} players, ${it.variantName})") }
        // The site shows the max scores of the curated variants in its best scores table: count them from its rows.
        if (rows.isNotEmpty()) {
            add("Total max scores" to "${rows.sumOf { r -> r.best.count { it.score > 0 && it.score == it.max } }}")
            (2..live.hanab.client.protocol.ProtocolConstants.MAX_PLAYERS).forEach { n ->
                add("Max scores at $n players" to "${rows.count { r -> r.best[n - 2].let { it.score > 0 && it.score == it.max } }}")
            }
        }
        val done = profile.achievements.count { it.dateUnlocked != null }
        if (profile.achievements.isNotEmpty()) add("Achievements" to "$done of ${profile.achievements.size}")
    }
    return ProfilePage(facts, rows, hasAverages = false, hasGames = false)
}

/** One variant of the site's grid, with a row for each table size (2 to 5 players, in that order). */
private fun variantRow(v: VariantBestScores): VariantRow {
    val best = (2..live.hanab.client.protocol.ProtocolConstants.MAX_PLAYERS).map { n ->
        val b = v.scores.firstOrNull { it.numPlayers.toInt() == n }
        BestScore(b?.score?.toInt() ?: 0, v.maxScore.toInt(), modified = false)
    }
    return VariantRow(v.variantName, 0, best, average = null, strikeoutRate = null)
}
