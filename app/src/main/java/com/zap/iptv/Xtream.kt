package com.zap.iptv

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder

/** Proveedores con enlaces tipo get.php?username=…&password=… */
object Xtream {

    data class Account(val base: String, val user: String, val pass: String) {
        private fun e(s: String) = URLEncoder.encode(s, "UTF-8")
        fun api(action: String, extra: String = "") =
            "$base/player_api.php?username=${e(user)}&password=${e(pass)}&action=$action$extra"
        fun live(id: String) = "$base/live/$user/$pass/$id.ts"
        fun movie(id: String, ext: String) = "$base/movie/$user/$pass/$id.$ext"
        fun episode(id: String, ext: String) = "$base/series/$user/$pass/$id.$ext"
        val host: String get() = Uri.parse(base).host ?: base

        companion object {
            fun parse(src: String?): Account? {
                if (src == null || !src.startsWith("http")) return null
                val u = Uri.parse(src)
                val path = u.path ?: return null
                if (!path.endsWith("get.php") && !path.endsWith("player_api.php")) return null
                val user = u.getQueryParameter("username") ?: return null
                val pass = u.getQueryParameter("password") ?: return null
                val prefix = path.substringBeforeLast('/')
                return Account("${u.scheme}://${u.encodedAuthority}$prefix", user, pass)
            }
        }
    }

    private val FILES = listOf(
        "live_cats" to "get_live_categories",
        "live" to "get_live_streams",
        "vod_cats" to "get_vod_categories",
        "vod" to "get_vod_streams",
        "series_cats" to "get_series_categories",
        "series" to "get_series",
    )

    fun hasCache(dir: File) = FILES.all { File(dir, "${it.first}.json").exists() }

    suspend fun download(acc: Account, dir: File) = coroutineScope {
        dir.mkdirs()
        FILES.map { (name, action) ->
            async(Dispatchers.IO) { Http.download(acc.api(action), File(dir, "$name.json.tmp")) }
        }.awaitAll()
        for ((name, _) in FILES) File(dir, "$name.json.tmp").renameTo(File(dir, "$name.json"))
    }

    private fun cats(file: File): Map<String, String> {
        val out = HashMap<String, String>()
        forEachFlatObject(file, setOf("category_id", "category_name")) { m ->
            m["category_id"]?.let { id -> out[id] = m["category_name"] ?: "" }
        }
        return out
    }

    /** Algunos proveedores dan el id de TMDb: sirve para emparejar con Plex sin depender del título. */
    private fun tmdb(m: Map<String, String>): List<String> {
        val id = (m["tmdb"] ?: m["tmdb_id"])?.trim()?.takeIf { it.isNotEmpty() && it != "0" && it.all { c -> c.isDigit() } }
        return if (id == null) emptyList() else listOf("tmdb://$id")
    }

    /** Todas las categorías de un título: la principal y las extra (category_ids). */
    private fun catIds(m: Map<String, String>): List<String> {
        val extra = m["category_ids"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        val main = m["category_id"]?.takeIf { it.isNotEmpty() }
        return if (main == null) extra.distinct() else (listOf(main) + extra).distinct()
    }

    private fun genresFor(ids: List<String>, names: Map<String, List<String>>): List<String> = when (ids.size) {
        0 -> emptyList()
        1 -> names[ids[0]] ?: emptyList()
        else -> ids.flatMap { names[it] ?: emptyList() }.distinct()
    }

    private fun rating(v: String?): Float? = v?.replace(',', '.')?.toFloatOrNull()?.takeIf { it > 0f && it <= 10f }

    fun parse(dir: File, acc: Account): IptvData {
        val liveCats = cats(File(dir, "live_cats.json"))
        val vodCats = cats(File(dir, "vod_cats.json"))
        val seriesCats = cats(File(dir, "series_cats.json"))
        // Una sola lista de categoría por id, compartida por todos sus elementos
        val vodGenre = vodCats.mapValues { listOfNotNull(Titles.category(it.value)) }
        val seriesGenre = seriesCats.mapValues { listOfNotNull(Titles.category(it.value)) }

        val live = ArrayList<Channel>()
        forEachFlatObject(File(dir, "live.json"), setOf("stream_id", "name", "stream_icon", "category_id")) { m ->
                val id = m["stream_id"] ?: return@forEachFlatObject
                live += Channel(
                    name = m["name"].orEmpty().trim(),
                    url = acc.live(id),
                    logo = m["stream_icon"]?.takeIf { it.isNotBlank() },
                    group = liveCats[m["category_id"]]?.takeIf { it.isNotBlank() } ?: "Sin grupo",
                )
            }

        val movies = ArrayList<Movie>()
        forEachFlatObject(
            File(dir, "vod.json"),
            setOf("stream_id", "name", "stream_icon", "container_extension", "year", "added", "rating", "category_id", "category_ids", "tmdb", "tmdb_id"),
        ) { m ->
            val id = m["stream_id"] ?: return@forEachFlatObject
            val catIds = catIds(m)
            val name = m["name"]?.takeIf { it.isNotBlank() } ?: return@forEachFlatObject
            val ext = m["container_extension"]?.takeIf { it.isNotBlank() } ?: "mp4"
            val c = Titles.clean(name)
            movies += Movie(
                title = c.title,
                year = m["year"]?.take(4)?.toIntOrNull() ?: c.year,
                poster = m["stream_icon"]?.takeIf { it.isNotBlank() },
                sources = listOf(
                    SourceRef(
                        Origin.IPTV, "IPTV · ${ext.uppercase()}", url = acc.movie(id, ext),
                        quality = Quality.fromText(name, *catIds.map { vodCats[it] }.toTypedArray()),
                        extIds = tmdb(m),
                    )
                ),
                added = m["added"]?.toLongOrNull() ?: 0L,
                rating = rating(m["rating"]),
                genres = genresFor(catIds, vodGenre),
            )
        }

        val shows = ArrayList<Show>()
        forEachFlatObject(
            File(dir, "series.json"),
            setOf("series_id", "name", "cover", "plot", "year", "releaseDate", "last_modified", "rating", "category_id", "category_ids", "tmdb", "tmdb_id", "backdrop_path"),
        ) { m ->
            val id = m["series_id"] ?: return@forEachFlatObject
            val catIds = catIds(m)
            val name = m["name"]?.takeIf { it.isNotBlank() } ?: return@forEachFlatObject
            val c = Titles.clean(name)
            shows += Show(
                title = c.title,
                year = m["year"]?.take(4)?.toIntOrNull()
                    ?: m["releaseDate"]?.take(4)?.toIntOrNull()
                    ?: c.year,
                poster = m["cover"]?.takeIf { it.isNotBlank() },
                plot = m["plot"]?.takeIf { it.isNotBlank() },
                xtreamIds = listOf(id),
                added = m["last_modified"]?.toLongOrNull() ?: 0L,
                rating = rating(m["rating"]),
                genres = genresFor(catIds, seriesGenre),
                quality = Quality.fromText(name, *catIds.map { seriesCats[it] }.toTypedArray()),
                art = m["backdrop_path"]?.split(',')?.map { it.trim() }?.firstOrNull { it.startsWith("http") },
                extIds = tmdb(m),
            )
        }
        return IptvData(live, movies, shows)
    }

    /** Ficha de una película del proveedor (director, reparto…). */
    fun vodInfo(acc: Account, streamId: String): Info? {
        val j = JSONObject(Http.get(acc.api("get_vod_info", "&vod_id=$streamId"), timeout = 20_000))
        val i = j.optJSONObject("info") ?: return null
        fun list(vararg names: String): List<String> = names.firstNotNullOfOrNull { i.str(it) }
            ?.split(',', '/')?.map { it.trim() }?.filter { it.isNotEmpty() } ?: emptyList()
        val secs = i.optLong("duration_secs").takeIf { it > 0 }
            ?: i.str("duration")?.split(':')?.mapNotNull { it.trim().toLongOrNull() }
                ?.takeIf { it.size == 3 }?.let { it[0] * 3600 + it[1] * 60 + it[2] }
        return Info(
            plot = i.str("plot") ?: i.str("description"),
            minutes = secs?.let { (it / 60).toInt() }?.takeIf { it > 0 },
            contentRating = i.str("mpaa_rating") ?: i.str("age"),
            rating = i.str("rating")?.replace(',', '.')?.toFloatOrNull()?.takeIf { it in 0.1f..10f },
            directors = list("director"),
            cast = list("cast", "actors").take(20).map { Person(it, null, null) },
            genres = list("genre"),
            trailers = youtube(i.str("youtube_trailer"))?.let {
                listOf(Trailer("Tráiler (YouTube)", "https://img.youtube.com/vi/$it/hqdefault.jpg", youtube = it))
            } ?: emptyList(),
        )
    }

    /**
     * Lo que distingue un enlace de otro de la misma peli: calidad, formato, audio e idioma.
     * Sale de la ficha técnica del proveedor y de las etiquetas del nombre ("[4K]", "LAT", "VOSE"…).
     */
    fun vodLabel(acc: Account, streamId: String, ext: String): String? {
        val j = JSONObject(Http.get(acc.api("get_vod_info", "&vod_id=$streamId"), timeout = 15_000))
        val i = j.optJSONObject("info")
        val name = j.optJSONObject("movie_data")?.str("name").orEmpty()
        val video = i?.optJSONObject("video")
        val audio = i?.optJSONObject("audio")
        val h = video?.optInt("height") ?: 0
        val w = video?.optInt("width") ?: 0
        val res = when {
            h >= 1600 || w >= 3000 -> "4K"
            h >= 1000 || w >= 1800 -> "1080p"
            h >= 700 || w >= 1200 -> "720p"
            h > 0 -> "SD"
            else -> Quality.fromText(name)?.let { if (it == "HD") null else it }
        }
        val vcodec = video?.str("codec_name")?.lowercase()?.let {
            when {
                "hevc" in it || "265" in it -> "HEVC"
                "264" in it || "avc" in it -> "H.264"
                "av1" in it -> "AV1"
                else -> null
            }
        }
        val acodec = audio?.str("codec_name")?.lowercase()?.let {
            when (it) {
                "eac3" -> "E-AC3"
                "ac3" -> "AC3"
                "aac" -> "AAC"
                "dts" -> "DTS"
                "truehd" -> "TrueHD"
                else -> null
            }
        }
        val langTag = audio?.optJSONObject("tags")?.str("language")?.lowercase()?.let {
            when (it) { "spa", "es", "esp" -> "ES"; "eng", "en" -> "EN"; "lat" -> "LAT"; else -> null }
        }
        val n = name.uppercase()
        val nameLang = when {
            Regex("\\b(MULTI|DUAL)\\b").containsMatchIn(n) -> "Dual"
            Regex("\\bVOSE\\b|\\bSUB\\b").containsMatchIn(n) -> "VOSE"
            Regex("\\bLAT(INO)?\\b").containsMatchIn(n) -> "LAT"
            Regex("\\bCAST(ELLANO)?\\b|\\bESP\\b").containsMatchIn(n) -> "ES"
            else -> null
        }
        val parts = listOfNotNull(res, vcodec, acodec, nameLang ?: langTag)
        if (parts.isEmpty()) return null
        return (listOf("IPTV") + parts + ext.uppercase()).distinct().joinToString(" · ")
    }

    /** El proveedor da el tráiler como id de YouTube o como enlace completo. */
    private fun youtube(v: String?): String? {
        val t = v?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val id = when {
            "v=" in t -> t.substringAfter("v=").substringBefore('&')
            "youtu.be/" in t -> t.substringAfter("youtu.be/").substringBefore('?')
            else -> t
        }
        return id.takeIf { it.length in 6..20 && it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' } }
    }

    /** El id de una peli Xtream sale de su enlace: …/movie/usuario/clave/ID.ext */
    fun movieId(url: String): String? =
        url.takeIf { "/movie/" in it }?.substringAfterLast('/')?.substringBefore('.')?.takeIf { it.isNotEmpty() }

    fun episodes(acc: Account, seriesId: String): List<Episode> {
        val j = JSONObject(Http.get(acc.api("get_series_info", "&series_id=$seriesId"), timeout = 30_000))
        val out = ArrayList<Episode>()
        val showName = j.optJSONObject("info")?.str("name")

        fun add(e: JSONObject) {
            val id = e.str("id") ?: return
            val season = e.optInt("season", -1)
            val num = e.optInt("episode_num", -1)
            if (season < 0 || num < 0) return
            val ext = e.str("container_extension") ?: "mp4"
            val info = e.optJSONObject("info")
            out += Episode(
                season, num, Titles.episode(e.str("title") ?: info?.str("name"), showName),
                listOf(SourceRef(Origin.IPTV, "IPTV · ${ext.uppercase()}", url = acc.episode(id, ext))),
                thumb = info?.str("movie_image")?.takeIf { it.startsWith("http") },
                summary = info?.str("plot"),
                minutes = info?.optLong("duration_secs")?.takeIf { it > 0 }?.let { (it / 60).toInt() },
                aired = parseDate(info?.str("releasedate") ?: info?.str("air_date") ?: info?.str("releaseDate"))
                    .takeIf { it > 0 } ?: ((e.str("added")?.toLongOrNull() ?: 0L) * 1000),
                added = (e.str("added")?.toLongOrNull() ?: 0L) * 1000,
            )
        }

        fun addAll(arr: JSONArray) {
            for (i in 0 until arr.length()) {
                when (val x = arr.opt(i)) {
                    is JSONObject -> add(x)
                    is JSONArray -> addAll(x)
                }
            }
        }

        when (val eps = j.opt("episodes")) {
            is JSONObject -> eps.keys().forEach { k -> eps.optJSONArray(k)?.let { addAll(it) } }
            is JSONArray -> addAll(eps)
        }
        return out
    }
}
