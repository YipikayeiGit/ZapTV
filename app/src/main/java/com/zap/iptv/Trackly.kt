package com.zap.iptv

import android.content.Context
import android.os.Build
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom

/**
 * Conexión con Trackly (la app del móvil).
 *
 * La tele no guarda ninguna cuenta ni clave: al vincularla, Trackly le da un identificador
 * aleatorio largo. Con él solo puede avisar de lo que se termina de ver (llega a la bandeja
 * "Visto en Zap TV" y allí el dueño decide si es suyo) y leer o cambiar "Tu lista Zap", que
 * es la misma "Mi lista" de Zap. Desde Trackly se puede desvincular cuando se quiera.
 */
object Trackly {
    private const val API = "https://track-all-verce.vercel.app/api/zap"
    private const val ABC = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val ESTRENO_DAYS = 21L
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()

    data class Item(
        val key: String,
        val type: String,
        val tmdbId: Int?,
        val title: String,
        val year: Int?,
        val poster: String?,
        val src: String,
        val from: String,
    ) {
        val show get() = type == "tv"
        val posterUrl get() = poster?.takeIf { it.startsWith("/") }?.let { "https://image.tmdb.org/t/p/w342$it" }
        fun asWatch() = WatchItem(
            null, title, year, if (show) "show" else "movie", posterUrl,
            extIds = listOfNotNull(tmdbId?.let { "tmdb://$it" }),
        )
    }

    @Volatile var items: List<Item> = emptyList()
        private set

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("trackly", Context.MODE_PRIVATE)

    fun linkId(ctx: Context): String? = prefs(ctx).getString("link", null)
    fun linked(ctx: Context) = linkId(ctx) != null
    fun deviceName(ctx: Context): String? = prefs(ctx).getString("device", null)

    /** Lo guardado la última vez, para que Mi lista salga al momento al abrir la app. */
    fun load(ctx: Context) {
        if (!linked(ctx)) { items = emptyList(); return }
        items = runCatching { parse(JSONArray(prefs(ctx).getString("items", "[]"))) }.getOrDefault(emptyList())
    }

    private fun call(op: String, body: JSONObject = JSONObject()): JSONObject =
        JSONObject(Http.postJson(API, body.put("op", op).toString(), timeout = 25_000))

    private fun parse(a: JSONArray?): List<Item> {
        if (a == null) return emptyList()
        val out = ArrayList<Item>()
        for (i in 0 until a.length()) {
            val o = a.optJSONObject(i) ?: continue
            val key = o.str("key") ?: continue
            out += Item(
                key, o.optString("type", "movie"), o.optInt("tmdbId").takeIf { it > 0 }, o.optString("title"),
                o.optInt("year").takeIf { it > 0 }, o.str("poster"), o.optString("src", ""), o.optString("from", ""),
            )
        }
        return out
    }

    private fun saveItems(ctx: Context, list: List<Item>) {
        items = list
        val a = JSONArray()
        for (x in list) a.put(
            JSONObject().put("key", x.key).put("type", x.type).put("tmdbId", x.tmdbId ?: 0).put("title", x.title)
                .put("year", x.year ?: 0).put("poster", x.poster ?: "").put("src", x.src).put("from", x.from)
        )
        prefs(ctx).edit().putString("items", a.toString()).apply()
    }

    private fun forget(ctx: Context) {
        prefs(ctx).edit().clear().apply()
        items = emptyList()
        Remote.stop()
    }

    // ---------- Vincular ----------

    private fun newCode(): String {
        val r = SecureRandom()
        return (1..6).map { ABC[r.nextInt(ABC.length)] }.joinToString("")
    }

    fun defaultName(): String {
        val model = listOfNotNull(Build.MANUFACTURER?.replaceFirstChar { it.uppercase() }, Build.MODEL)
            .joinToString(" ").trim()
        return (if (model.isBlank()) "Zap TV" else "Zap TV · $model").take(40)
    }

    /** Pide un código de 6 letras para escribirlo en Trackly. Se llama fuera del hilo de la pantalla. */
    fun startPairing(): String {
        repeat(6) {
            val code = newCode()
            val r = call("pair-start", JSONObject().put("code", code).put("device", defaultName()))
            if (r.optBoolean("ok")) return code
        }
        throw java.io.IOException("no se pudo crear el código")
    }

    /** true cuando ya se ha escrito el código en Trackly (y queda vinculada); false si sigue esperando. */
    fun pollPairing(ctx: Context, code: String): Boolean? {
        val r = call("pair-poll", JSONObject().put("code", code))
        if (r.optBoolean("expired")) return null
        val link = r.str("linkId") ?: return false
        prefs(ctx).edit().clear().putString("link", link).putString("device", defaultName()).apply()
        items = emptyList()
        Remote.start(ctx.applicationContext)
        return true
    }

    /** Desvincular solo en esta tele (en Trackly sigue apareciendo hasta que la quites allí). */
    fun unlink(ctx: Context) = forget(ctx)

    // ---------- Avisos de "visto" ----------

    private fun tmdbOf(item: CatalogItem): Int? =
        item.ids.firstNotNullOfOrNull { id -> id.takeIf { it.startsWith("tmdb://") }?.removePrefix("tmdb://")?.toIntOrNull() }

    /** Se llama al llegar a los créditos de una película o un capítulo. */
    fun onWatched(ctx: Context, resumeKey: String) {
        if (!linked(ctx)) return
        val p = prefs(ctx)
        val now = System.currentTimeMillis()
        // El reproductor guarda cada poco: un mismo título solo se avisa una vez cada 6 horas
        if (now - p.getLong("sent:$resumeKey", 0L) < 6 * 60 * 60 * 1000L) return
        val ev = JSONObject().put("at", now)
        val item: CatalogItem = when {
            resumeKey.startsWith("movie:") -> {
                val k = resumeKey.removePrefix("movie:")
                Catalog.movies.firstOrNull { it.key == k } ?: return
            }
            resumeKey.startsWith("ep:") -> {
                val rest = resumeKey.removePrefix("ep:")
                val parts = rest.split(':')
                if (parts.size < 3) return
                val number = parts[parts.size - 1].toIntOrNull() ?: return
                val season = parts[parts.size - 2].toIntOrNull() ?: return
                val k = parts.dropLast(2).joinToString(":")
                ev.put("season", season).put("episode", number)
                Catalog.shows.firstOrNull { it.key == k } ?: return
            }
            else -> return
        }
        ev.put("type", if (item is Show) "tv" else "movie").put("title", item.title)
        item.year?.let { ev.put("year", it) }
        tmdbOf(item)?.let { ev.put("tmdbId", it) }
        if (item.age == "TP" || item.age == "7") ev.put("kids", true)
        p.edit().putLong("sent:$resumeKey", now).apply()
        synchronized(this) {
            val q = runCatching { JSONArray(p.getString("queue", "[]")) }.getOrDefault(JSONArray())
            q.put(ev)
            // Sin conexión mucho tiempo: se guardan los últimos 60 avisos
            val trimmed = JSONArray()
            for (i in maxOf(0, q.length() - 60) until q.length()) trimmed.put(q.get(i))
            p.edit().putString("queue", trimmed.toString()).apply()
        }
        scope.launch { runCatching { flush(ctx) } }
    }

    private fun flush(ctx: Context) {
        val link = linkId(ctx) ?: return
        val p = prefs(ctx)
        val q = synchronized(this) { runCatching { JSONArray(p.getString("queue", "[]")) }.getOrDefault(JSONArray()) }
        if (q.length() == 0) return
        var i = 0
        while (i < q.length()) {
            val batch = JSONArray()
            for (k in i until minOf(i + 20, q.length())) batch.put(q.get(k))
            val r = call("watched", JSONObject().put("link", link).put("items", batch))
            if (r.optBoolean("revoked")) { forget(ctx); return }
            i += 20
        }
        synchronized(this) {
            val now = runCatching { JSONArray(p.getString("queue", "[]")) }.getOrDefault(JSONArray())
            val rest = JSONArray()
            for (k in q.length() until now.length()) rest.put(now.get(k))
            p.edit().putString("queue", rest.toString()).apply()
        }
    }

    // ---------- Tu lista Zap = Mi lista ----------

    private fun watchKey(w: WatchItem, guidKeys: Map<String, String>): String? {
        val type = if (w.type == "show") "tv" else "movie"
        val tmdb = w.extIds.firstNotNullOfOrNull { it.takeIf { s -> s.startsWith("tmdb://") }?.removePrefix("tmdb://")?.toIntOrNull() }
        return tmdb?.let { "$type:$it" } ?: w.guid?.let { guidKeys[it] }
    }

    private fun stringSet(ctx: Context, name: String) = HashSet(prefs(ctx).getStringSet(name, emptySet()).orEmpty())

    private fun guidKeys(ctx: Context): MutableMap<String, String> =
        runCatching {
            val o = JSONObject(prefs(ctx).getString("guidKeys", "{}") ?: "{}")
            o.keys().asSequence().associateWith { o.getString(it) }.toMutableMap()
        }.getOrDefault(HashMap())

    private fun saveGuidKeys(ctx: Context, m: Map<String, String>) {
        val o = JSONObject()
        for ((k, v) in m) o.put(k, v)
        prefs(ctx).edit().putString("guidKeys", o.toString()).apply()
    }

    /**
     * Mi lista de Zap (la de Plex) y Tu lista Zap de Trackly, iguales en los dos lados.
     * Devuelve true si algo ha cambiado. Se llama fuera del hilo de la pantalla.
     */
    suspend fun sync(ctx: Context): Boolean = lock.withLock {
        val link = linkId(ctx) ?: return false
        runCatching { flush(ctx) }
        val got = call("list-get", JSONObject().put("link", link))
        if (got.optBoolean("revoked")) { forget(ctx); return true }
        var remote = parse(got.optJSONArray("items"))
        val before = items
        val last = stringSet(ctx, "last")
        val onlyHere = stringSet(ctx, "onlyTrackly")
        val gk = guidKeys(ctx)
        var plexChanged = false

        if (Plex.loggedIn) {
            val plexW = Catalog.plex.watchlist.filter { it.type == "movie" || it.type == "show" }
            var watch = plexW
            val remoteKeys = remote.map { it.key }.toHashSet()
            // Seguridad: si la lista de Plex llega vacía (fallo al leerla) no se borra nada en Trackly
            val canRemove = plexW.isNotEmpty() || (last - onlyHere).isEmpty()

            // Plex → Trackly
            for (w in plexW) {
                val k = watchKey(w, gk)
                if (k != null && k in remoteKeys) continue
                if (k != null && k in last && k !in onlyHere) {
                    // Se quitó en Trackly: se quita también de Plex
                    val ok = w.guid != null && runCatching { Plex.setWatchlist(w.guid, false) }.isSuccess
                    if (ok) { watch = watch.filter { it !== w }; plexChanged = true }
                    continue
                }
                val r = runCatching {
                    call(
                        "list-add",
                        JSONObject().put("link", link).put(
                            "item",
                            JSONObject().put("type", if (w.type == "show") "tv" else "movie").put("title", w.title)
                                .put("year", w.year ?: 0).put(
                                    "tmdbId",
                                    w.extIds.firstNotNullOfOrNull { it.takeIf { s -> s.startsWith("tmdb://") }?.removePrefix("tmdb://")?.toIntOrNull() } ?: 0,
                                ),
                        ),
                    )
                }.getOrNull() ?: continue
                if (r.optBoolean("revoked")) { forget(ctx); return true }
                remote = parse(r.optJSONArray("items")).ifEmpty { remote }
                r.optJSONObject("item")?.str("key")?.let { key ->
                    remoteKeys += key
                    w.guid?.let { gk[it] = key }
                }
            }

            // Trackly → Plex
            val plexKeys = watch.mapNotNull { watchKey(it, gk) }.toHashSet()
            val removals = remote.filter { it.key !in plexKeys && it.key in last && it.key !in onlyHere }
            if (canRemove && removals.size <= maxOf(5, remote.size / 2)) {
                for (x in removals) {
                    // Se quitó de Mi lista en la tele o en Plex: se quita también de Trackly
                    val r = runCatching { call("list-remove", JSONObject().put("link", link).put("key", x.key)) }.getOrNull() ?: continue
                    if (r.optBoolean("revoked")) { forget(ctx); return true }
                    remote = remote.filter { it.key != x.key }
                }
            }
            for (x in remote) {
                if (x.key in plexKeys || x.key in onlyHere || x.key in last) continue
                // Añadido desde Trackly: a Mi lista de Plex si Plex lo tiene; si no, se queda solo aquí
                val guid = runCatching { Plex.findGuid(x.title, x.year, x.show) }.getOrNull()
                val ok = guid != null && runCatching { Plex.setWatchlist(guid, true) }.isSuccess
                if (ok && guid != null) {
                    watch = listOf(x.asWatch().copy(guid = guid)) + watch
                    gk[guid] = x.key
                    plexChanged = true
                } else {
                    onlyHere += x.key
                }
            }
            if (plexChanged) {
                Catalog.plex = Catalog.plex.copy(watchlist = watch)
                Plex.saveCache(ctx, Catalog.plex)
            }
        }

        val keys = remote.map { it.key }.toHashSet()
        prefs(ctx).edit()
            .putStringSet("last", keys)
            .putStringSet("onlyTrackly", onlyHere.filterTo(HashSet()) { it in keys })
            .apply()
        saveGuidKeys(ctx, gk.filterValues { it in keys })
        saveItems(ctx, remote)
        runCatching { reportAvailability(ctx) }
        runCatching { uploadCatalog(ctx) }
        plexChanged || before != items
    }

    /** Qué títulos de la lista tienes ya en el catálogo (para "Sin fuentes" y NUEVO ESTRENO). */
    private fun matchAll(): Map<String, CatalogItem?> {
        val mIdx = Watch.Index(Catalog.movies)
        val sIdx = Watch.Index(Catalog.shows)
        return items.associate { x -> x.key to (if (x.show) sIdx.find(x.asWatch()) else mIdx.find(x.asWatch()))?.takeIf { it.available } }
    }

    private fun reportAvailability(ctx: Context) {
        val link = linkId(ctx) ?: return
        if (Catalog.movies.isEmpty() && Catalog.shows.isEmpty()) return
        val found = matchAll()
        val avail = JSONObject()
        var differs = false
        val now = System.currentTimeMillis()
        val pending = stringSet(ctx, "pending")
        val firstTime = !prefs(ctx).contains("pending")
        val e = prefs(ctx).edit()
        val nowPending = HashSet<String>()
        for (x in items) {
            val c = found[x.key]
            val src = if (c == null) "" else listOfNotNull(
                "plex".takeIf { Origin.PLEX in c.origins },
                "iptv".takeIf { Origin.IPTV in c.origins },
            ).joinToString("+")
            avail.put(x.key, src)
            if (src != x.src) differs = true
            if (c == null) nowPending += x.key
            // Estaba sin fuentes y ya se puede ver: NUEVO ESTRENO
            else if (!firstTime && x.key in pending) e.putLong("estreno:${x.key}", now)
        }
        e.putStringSet("pending", nowPending).apply()
        if (differs) {
            val r = call("list-avail", JSONObject().put("link", link).put("avail", avail))
            if (r.optBoolean("revoked")) { forget(ctx); return }
            r.optJSONArray("items")?.let { a -> parse(a).takeIf { it.isNotEmpty() }?.let { saveItems(ctx, it) } }
        }
    }

    // ---------- Lo que tiene esta tele, para "Dónde verla" en Trackly ----------

    /**
     * Índice compacto: "m603=p4,ih;t1399=i" → película 603 en Plex 4K e IPTV HD; serie 1399 en IPTV.
     * Solo se sube cuando cambia (o una vez al día).
     */
    private fun uploadCatalog(ctx: Context) {
        val link = linkId(ctx) ?: return
        if (Catalog.movies.isEmpty() && Catalog.shows.isEmpty()) return
        fun q(list: List<SourceRef>) = when (Quality.best(list.map { it.quality })) {
            "4K" -> "4"
            "HD" -> "h"
            else -> ""
        }
        val out = java.util.TreeMap<String, String>()
        fun addAll(list: List<CatalogItem>, prefix: Char) {
            for (it in list) {
                if (!it.available) continue
                val id = tmdbOf(it) ?: continue
                val (plexQ, iptvQ) = if (it is Movie) {
                    q(it.sources.filter { s -> s.origin == Origin.PLEX }) to q(it.sources.filter { s -> s.origin == Origin.IPTV })
                } else {
                    val one = when (it.quality) { "4K" -> "4"; "HD" -> "h"; else -> "" }
                    one to one
                }
                val parts = listOfNotNull(
                    ("p$plexQ").takeIf { _ -> Origin.PLEX in it.origins },
                    ("i$iptvQ").takeIf { _ -> Origin.IPTV in it.origins },
                )
                if (parts.isNotEmpty()) out["$prefix$id"] = parts.joinToString(",")
            }
        }
        addAll(Catalog.movies, 'm')
        addAll(Catalog.shows, 't')
        val idx = out.entries.joinToString(";") { "${it.key}=${it.value}" }.take(890_000)
        val hash = idx.hashCode().toString()
        val p = prefs(ctx)
        val fresh = System.currentTimeMillis() - p.getLong("catalogAt", 0L) < 24 * 60 * 60 * 1000L
        if (fresh && p.getString("catalogHash", null) == hash) return
        val r = call("catalog", JSONObject().put("link", link).put("idx", idx).put("count", out.size))
        if (r.optBoolean("revoked")) { forget(ctx); return }
        if (r.optBoolean("ok")) p.edit().putString("catalogHash", hash).putLong("catalogAt", System.currentTimeMillis()).apply()
    }

    /** El título que pide Trackly (por su id de TMDB, o por título y año). */
    fun find(type: String, tmdbId: Int?, title: String, year: Int?): CatalogItem? {
        val show = type == "tv"
        val w = WatchItem(null, title, year, if (show) "show" else "movie", extIds = listOfNotNull(tmdbId?.let { "tmdb://$it" }))
        return Watch.Index(if (show) Catalog.shows else Catalog.movies).find(w)?.takeIf { it.available }
    }

    // ---------- Para la pantalla ----------

    /** Lo de Trackly que no está ya en Mi lista de Plex (en el orden de Trackly). */
    fun extraWatch(plexWatch: List<WatchItem>): List<WatchItem> {
        val list = items
        if (list.isEmpty()) return emptyList()
        val plexIds = plexWatch.flatMap { listOfNotNull(it.guid) + it.extIds }.toHashSet()
        val plexTitles = plexWatch.map { Titles.key(it.title) to it.year }
        return list.map { it.asWatch() }.filter { w ->
            w.extIds.none { it in plexIds } &&
                plexTitles.none { (t, y) -> t == Titles.key(w.title) && (y == null || w.year == null || kotlin.math.abs(y - w.year) <= 1) }
        }
    }

    private fun keyFor(item: CatalogItem): String? {
        val type = if (item is Show) "tv" else "movie"
        tmdbOf(item)?.let { return "$type:$it" }
        val k = Titles.key(item.title)
        return items.firstOrNull { it.show == (item is Show) && Titles.key(it.title) == k }?.key
    }

    /** Títulos de la lista que acaban de llegar a tus fuentes, con la fecha del aviso. */
    fun estrenos(ctx: Context): List<Pair<CatalogItem, Long>> {
        if (!linked(ctx)) return emptyList()
        val p = prefs(ctx)
        val since = System.currentTimeMillis() - ESTRENO_DAYS * 24 * 60 * 60 * 1000L
        val found = matchAll()
        return items.mapNotNull { x ->
            val at = p.getLong("estreno:${x.key}", 0L)
            val c = found[x.key]
            if (at > since && c != null) c to at else null
        }
    }

    fun isEstreno(ctx: Context, item: CatalogItem): Boolean {
        val k = keyFor(item) ?: return false
        val at = prefs(ctx).getLong("estreno:$k", 0L)
        return at > System.currentTimeMillis() - ESTRENO_DAYS * 24 * 60 * 60 * 1000L
    }

    /** Al abrir la ficha, deja de ser "nuevo". */
    fun seen(ctx: Context, item: CatalogItem) {
        val k = keyFor(item) ?: return
        if (prefs(ctx).contains("estreno:$k")) prefs(ctx).edit().remove("estreno:$k").apply()
    }

    fun inList(item: CatalogItem): Boolean {
        val k = keyFor(item) ?: return false
        return items.any { it.key == k }
    }

    /** Añadir o quitar desde la ficha de Zap (cuando no hay Plex, o además de Plex). */
    fun setInList(ctx: Context, item: CatalogItem, add: Boolean) {
        val link = linkId(ctx) ?: return
        val type = if (item is Show) "tv" else "movie"
        if (add) {
            val body = JSONObject().put("type", type).put("title", item.title).put("year", item.year ?: 0)
                .put("tmdbId", tmdbOf(item) ?: 0)
            val r = call("list-add", JSONObject().put("link", link).put("item", body))
            if (r.optBoolean("revoked")) { forget(ctx); throw java.io.IOException("Trackly ya no está conectado") }
            parse(r.optJSONArray("items")).takeIf { it.isNotEmpty() }?.let { saveItems(ctx, it) }
            r.optJSONObject("item")?.str("key")?.let { k ->
                val last = stringSet(ctx, "last").apply { add(k) }
                prefs(ctx).edit().putStringSet("last", last).apply()
            }
        } else {
            val k = keyFor(item) ?: return
            val r = call("list-remove", JSONObject().put("link", link).put("key", k))
            if (r.optBoolean("revoked")) { forget(ctx); throw java.io.IOException("Trackly ya no está conectado") }
            saveItems(ctx, parse(r.optJSONArray("items")))
            val last = stringSet(ctx, "last").apply { remove(k) }
            prefs(ctx).edit().putStringSet("last", last).apply()
        }
    }
}
