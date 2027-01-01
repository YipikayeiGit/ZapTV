package com.zap.iptv

import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

class DetailActivity : AppCompatActivity() {

    private lateinit var item: CatalogItem
    private lateinit var sourcesBox: LinearLayout
    private lateinit var seasonsView: RecyclerView
    private lateinit var episodesView: RecyclerView
    private lateinit var progress: View
    private lateinit var msg: TextView

    private var episodes: List<Episode> = emptyList()
    private var seasons: List<Int> = emptyList()
    private val plexDetails = HashMap<String, Plex.Details>()

    private val seasonAdapter = ChipAdapter { pos -> showSeason(pos) }
    private var knownBefore = 0
    private var lastCodeBefore = 0
    private var lastTimeBefore = 0L
    private val episodeAdapter = EpisodeAdapter(
        isNew = { ep -> Episodes.isNew(ep, lastCodeBefore, lastTimeBefore) },
        isWatched = { ep -> ep.watched || epKey(ep) in watchedKeys() },
        progress = { ep ->
            val pos = getSharedPreferences("resume", MODE_PRIVATE).getLong(epKey(ep), 0L).takeIf { it > 0 } ?: ep.offsetMs
            val dur = (ep.minutes ?: 0) * 60_000L
            if (pos > 0 && dur > 0) pos.toFloat() / dur else 0f
        },
    ) { ep -> pickSource(ep) }

    private fun epKey(ep: Episode) = "ep:${item.key}:${ep.season}:${ep.number}"

    private fun watchedKeys(): Set<String> =
        getSharedPreferences("watched", MODE_PRIVATE).getStringSet("keys", emptySet()).orEmpty()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Plex.init(this)
        val sel = Playback.selected
        if (sel == null) {
            finish()
            return
        }
        item = sel
        // Si era un NUEVO ESTRENO de Mi lista, al abrirlo deja de serlo
        Trackly.seen(this, sel)
        setContentView(if (sel is Movie) R.layout.activity_movie else R.layout.activity_detail)
        // Fondo con la imagen del título, como en Plex
        Backdrop(this).show(sel.art ?: sel.poster, 0)

        sourcesBox = findViewById(R.id.sources)
        findViewById<TextView>(R.id.title).text = item.title
        showMeta(null)
        findViewById<TextView>(R.id.plot).apply {
            text = item.plot
            isVisible = !item.plot.isNullOrBlank()
        }
        val poster = findViewById<ImageView>(R.id.poster)
        poster.clipToOutline = true
        item.poster?.let { url ->
            poster.load(Plex.fixUrl(url)) {
                crossfade(false)
                stableCache(url)
            }
        }

        remotePlay = intent.getBooleanExtra(EXTRA_REMOTE_PLAY, false)
        when (val x = item) {
            is Movie -> showMovie(x)
            is Show -> showSeries(x)
        }
        // Abierta por "Ver en compañía": arrancar directamente lo que está viendo la otra tele
        sofaEp = intent.getIntExtra(EXTRA_SOFA_SEASON, -2).takeIf { it != -2 }
            ?.let { it to intent.getIntExtra(EXTRA_SOFA_EPISODE, -1) }
        val m = item as? Movie
        if (remotePlay && m != null) {
            remotePlay = false
            val sorted = m.sources.sortedBy { it.origin.ordinal }
            sorted.firstOrNull()?.let { src -> startPlayback(m.title, src, "movie:${m.key}", fromStart = false, others = sorted) }
        }
        if (sofaEp != null && m != null) {
            sofaEp = null
            m.sources.sortedBy { it.origin.ordinal }.firstOrNull()?.let { src ->
                startPlayback(m.title, src, "movie:${m.key}", fromStart = true, others = m.sources)
            }
        }
    }

    private var sofaEp: Pair<Int, Int>? = null
    private var remotePlay = false

    companion object {
        const val EXTRA_SOFA_SEASON = "sofa_season"
        const val EXTRA_SOFA_EPISODE = "sofa_episode"
        /** Abierta desde Trackly ("ver en la tele"): reproducir por donde ibas. */
        const val EXTRA_REMOTE_PLAY = "remote_play"
    }

    /** Año · duración · valoración · clasificación · géneros · fuentes */
    private fun showMeta(info: Info?) {
        val genres = (info?.genres?.takeIf { it.isNotEmpty() } ?: item.genres).take(3)
        val minutes = info?.minutes
        findViewById<TextView>(R.id.meta).text = listOfNotNull(
            item.year?.toString(),
            minutes?.let { if (it >= 60) "${it / 60} h ${it % 60} min" else "$it min" },
            (info?.rating ?: item.rating)?.let { "★ %.1f".format(it) },
            info?.contentRating,
            genres.joinToString(", ").ifEmpty { null },
            item.badge,
        ).joinToString("  ·  ")
    }

    // ---------- Película: fuentes, ficha, reparto y parecidas ----------

    private fun showMovie(m: Movie) {
        // Plex primero: suele tener mejor calidad
        val sources = m.sources.sortedBy { it.origin.ordinal }
        val buttons = sources.map { src -> addSourceButton(src.label) { play(m.title, src, "movie:${m.key}", sources) } }
        if (sources.isEmpty()) {
            findViewById<TextView>(R.id.credits).apply {
                text = "No está en tus fuentes (Plex o IPTV)"
                isVisible = true
            }
        }
        addWatchlistButton()
        (buttons.firstOrNull() ?: sourcesBox.getChildAt(0))?.requestFocus()

        var infoShown = false
        var plexTried = 0
        val plexCount = sources.count { it.origin == Origin.PLEX }
        // Completar las etiquetas de Plex con idiomas y subtítulos, y la ficha (con un reintento)
        sources.forEachIndexed { i, src ->
            if (src.origin != Origin.PLEX) return@forEachIndexed
            lifecycleScope.launch {
                val d = withContext(Dispatchers.IO) {
                    var result: Plex.Details? = null
                    for (attempt in 1..2) {
                        result = runCatching {
                            Plex.ensure(src.plexServer!!)
                            Plex.details(src.plexServer!!, src.plexKey!!)
                        }.getOrNull()
                        if (result != null) break
                        delay(1_500)
                    }
                    result
                }
                plexTried++
                if (d == null) {
                    // Plex no ha respondido: ficha del proveedor IPTV si la hay
                    if (plexTried == plexCount && !infoShown) {
                        infoShown = true
                        showIptvInfo(m, sources)
                    }
                    return@launch
                }
                plexDetails[src.plexKey!!] = d
                buttons[i].text = d.label
                if (!infoShown) {
                    infoShown = true
                    showInfo(m, d.info)
                    // Tráileres por separado
                    val trailers = withContext(Dispatchers.IO) {
                        runCatching { Plex.trailersFor(src.plexServer!!, src.plexKey!!) }.getOrDefault(emptyList())
                    }
                    if (trailers.isNotEmpty()) showTrailers(m, trailers)
                }
            }
        }

        // Varios enlaces IPTV: ponerles en la etiqueta lo que los distingue (calidad, formato, idioma)
        labelIptvSources(sources, buttons)

        // Sin Plex: ficha del proveedor IPTV
        if (plexCount == 0) {
            infoShown = true
            showIptvInfo(m, sources)
        }
    }

    private fun labelIptvSources(sources: List<SourceRef>, buttons: List<TextView>) {
        val iptv = sources.indices.filter { sources[it].origin == Origin.IPTV }
        if (iptv.isEmpty()) return
        val acc = Xtream.Account.parse(getSharedPreferences("zap", MODE_PRIVATE).getString("src", null)) ?: return
        lifecycleScope.launch {
            val labels = iptv.map { i ->
                async(Dispatchers.IO) {
                    val src = sources[i]
                    val id = src.url?.let { Xtream.movieId(it) } ?: return@async src.label
                    val ext = src.url.substringAfterLast('.', "").substringBefore('?').ifBlank { "mp4" }
                    runCatching { Xtream.vodLabel(acc, id, ext) }.getOrNull() ?: src.label
                }
            }.awaitAll()
            // Si aun así quedan iguales, numerarlos para poder distinguirlos
            val count = labels.groupingBy { it }.eachCount()
            val seen = HashMap<String, Int>()
            iptv.forEachIndexed { k, i ->
                val l = labels[k]
                val text = if ((count[l] ?: 0) > 1) "$l · enlace ${seen.merge(l, 1, Int::plus)}" else l
                if (i < buttons.size && !isFinishing) buttons[i].text = text
            }
        }
    }

    private fun showIptvInfo(m: Movie, sources: List<SourceRef>) {
        run {
            val acc = Xtream.Account.parse(getSharedPreferences("zap", MODE_PRIVATE).getString("src", null))
            val id = sources.firstNotNullOfOrNull { it.url?.let { u -> Xtream.movieId(u) } }
            lifecycleScope.launch {
                val info = if (acc == null || id == null) null else withContext(Dispatchers.IO) {
                    runCatching { Xtream.vodInfo(acc, id) }.getOrNull()
                }
                showInfo(m, info ?: Info())
            }
        }
    }

    private fun showInfo(m: Movie, info: Info) {
        showMeta(info)
        findViewById<TextView>(R.id.tagline).apply {
            text = info.tagline
            isVisible = !info.tagline.isNullOrBlank()
        }
        if (item.plot.isNullOrBlank() && !info.plot.isNullOrBlank()) {
            findViewById<TextView>(R.id.plot).apply {
                text = info.plot
                isVisible = true
            }
        }
        val credits = listOfNotNull(
            info.writers.takeIf { it.isNotEmpty() }?.let { "Guion: " + it.take(3).joinToString(", ") },
            info.studio?.let { "Estudio: $it" },
        )
        findViewById<TextView>(R.id.credits).apply {
            text = credits.joinToString("\n")
            isVisible = credits.isNotEmpty()
        }

        // Dirección y reparto (se puede pulsar para ver sus otras películas)
        val people = info.directorPeople.map { it.copy(role = "Dirección") }.ifEmpty {
            info.directors.map { Person(it, "Dirección", null, kind = "director") }
        } + info.cast
        if (people.isNotEmpty()) {
            val castView = findViewById<RecyclerView>(R.id.cast)
            castView.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
            castView.adapter = CastAdapter(people.take(30)) { p -> openPerson(p) }
            castView.isFocusable = false
            castView.isVisible = true
            findViewById<View>(R.id.castTitle).isVisible = true
        }

        // Tráileres (los de IPTV vienen aquí; los de Plex llegan después, aparte)
        if (info.trailers.isNotEmpty()) showTrailers(m, info.trailers)

        // Más como esta: las que sugiere Plex y, después, las de géneros parecidos
        lifecycleScope.launch {
            val similar = withContext(Dispatchers.Default) { similarTo(m, info) }
            if (similar.isEmpty()) return@launch
            val view = findViewById<RecyclerView>(R.id.similar)
            val dm = resources.displayMetrics
            val w = ((if (dm.widthPixels / dm.density > 700) 120 else 100) * dm.density).toInt()
            view.layoutManager = LinearLayoutManager(this@DetailActivity, RecyclerView.HORIZONTAL, false)
            view.adapter = PosterAdapter({ 1 }, w) { other -> openOther(other) }.apply { submit(similar) }
            view.isFocusable = false
            view.isVisible = true
            findViewById<View>(R.id.similarTitle).isVisible = true
        }
    }

    private fun similarTo(m: Movie, info: Info): List<CatalogItem> {
        val all = Catalog.movies
        val byKey = all.groupBy { it.key }
        val out = LinkedHashSet<CatalogItem>()
        for (t in info.similar) {
            byKey[Titles.key(t)]?.firstOrNull()?.let { if (it.key != m.key) out += it }
        }
        val keys = HashSet(m.genreKeys).apply { info.genres.forEach { add(Titles.genreKey(it)) } }
        if (keys.isNotEmpty() && out.size < 20) {
            all.asSequence()
                .filter { it.key != m.key && it !in out }
                .map { it to it.genreKeys.count { g -> g in keys } }
                .filter { it.second > 0 }
                .sortedWith(
                    compareByDescending<Pair<Movie, Int>> { it.second }
                        .thenByDescending { it.first.rating ?: 0f }
                        .thenByDescending { it.first.added }
                )
                .take(20 - out.size)
                .forEach { out += it.first }
        }
        return out.toList()
    }

    private fun showTrailers(m: Movie, trailers: List<Trailer>) {
        val tv = findViewById<RecyclerView>(R.id.trailers)
        tv.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        tv.adapter = TrailerAdapter(trailers) { t -> playTrailer(m, t) }
        tv.isFocusable = false
        tv.isVisible = true
        findViewById<View>(R.id.trailersTitle).isVisible = true
    }

    private fun openPerson(p: Person) {
        if (p.id == null || p.server == null) {
            Toast.makeText(this, "Solo se pueden ver las películas de ${p.name} en títulos de Plex", Toast.LENGTH_SHORT).show()
            return
        }
        Playback.person = p
        startActivity(Intent(this, PersonActivity::class.java))
    }

    private fun playTrailer(m: Movie, t: Trailer) {
        val yt = t.youtube
        if (yt != null) {
            // Tráiler de YouTube: se abre con la app de YouTube del dispositivo
            try {
                startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.youtube.com/watch?v=$yt")))
            } catch (e: Exception) {
                Toast.makeText(this, "Instala la app de YouTube para ver este tráiler", Toast.LENGTH_LONG).show()
            }
            return
        }
        val url = Plex.fixUrl(t.url) ?: return
        Playback.item = PlayItem("${m.title} · ${t.title}", url)
        startActivity(
            Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_MODE, PlayerActivity.MODE_VOD)
        )
    }

    private fun openOther(other: CatalogItem) {
        Playback.selected = other
        startActivity(Intent(this, DetailActivity::class.java))
    }

    private fun addSourceButton(label: String, onClick: () -> Unit): TextView {
        val b = LayoutInflater.from(this).inflate(R.layout.item_source, sourcesBox, false) as TextView
        b.text = label
        b.setOnClickListener { onClick() }
        sourcesBox.addView(b)
        return b
    }

    // ---------- Serie: temporadas y capítulos de todas las fuentes ----------

    private fun showSeries(s: Show) {
        seasonsView = findViewById(R.id.seasons)
        episodesView = findViewById(R.id.episodes)
        progress = findViewById(R.id.progress)
        msg = findViewById(R.id.msg)
        seasonsView.isFocusable = false
        episodesView.isFocusable = false
        seasonsView.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        seasonsView.adapter = seasonAdapter
        // Capítulos en fila horizontal, como en Plex
        episodesView.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        episodesView.adapter = episodeAdapter
        episodesView.isVisible = true
        progress.isVisible = true
        addWatchlistButton()

        // Capítulos que existían la última vez: los posteriores se marcan como NUEVO
        knownBefore = Episodes.known(this, s)
        lastCodeBefore = Episodes.lastCode(this, s)
        lastTimeBefore = Episodes.lastTime(this, s)
        val watching = Episodes.watching(this, s)

        lifecycleScope.launch {
            episodes = Episodes.load(this@DetailActivity, s)
            progress.isVisible = false
            if (episodes.isEmpty()) {
                msg.text = if (s.available) "No se encontraron capítulos" else "Esta serie no está en tus fuentes (Plex o IPTV)"
                msg.isVisible = true
                return@launch
            }
            seasons = episodes.map { it.season }.distinct()
            seasonAdapter.submit(seasons.map { if (it == 0) "Especiales" else "Temporada $it" })
            seasonsView.isVisible = seasons.size > 1

            // Seleccionar el siguiente al último visto (o el que esté a medias)
            val firstNew = if (watching) episodes.firstOrNull { Episodes.isNew(it, lastCodeBefore, lastTimeBefore) } else null
            val target = nextToWatch(s) ?: firstNew ?: episodes.first()
            val pos = seasons.indexOf(target.season).coerceAtLeast(0)
            seasonAdapter.submit(seasons.map { if (it == 0) "Especiales" else "Temporada $it" }, pos)
            showSeason(pos, focus = target)
            if (firstNew != null) {
                Toast.makeText(
                    this@DetailActivity,
                    "Nuevo: T${firstNew.season}E${firstNew.number} de ${s.title} ya disponible",
                    Toast.LENGTH_LONG,
                ).show()
            }
            Episodes.markSeen(this@DetailActivity, s, Episodes.maxCode(episodes))
            sofaEp?.let { (season, number) ->
                sofaEp = null
                val ep = episodes.firstOrNull { it.season == season && it.number == number }
                val src = ep?.sources?.sortedBy { it.origin.ordinal }?.firstOrNull()
                if (ep == null || src == null) {
                    Sofa.send("missing") { put("t", "${s.title} T${season}E$number") }
                    Toast.makeText(this@DetailActivity, "No tienes ese capítulo en tu Zap", Toast.LENGTH_LONG).show()
                } else {
                    startPlayback("${s.title} · T${ep.season}E${ep.number}", src, epKey(ep), fromStart = true, others = ep.sources)
                }
            }
            if (remotePlay) {
                remotePlay = false
                val src = target.sources.sortedBy { it.origin.ordinal }.firstOrNull()
                if (src != null) {
                    startPlayback("${s.title} · T${target.season}E${target.number}", src, epKey(target), fromStart = false, others = target.sources)
                }
            }
        }
    }

    /**
     * El capítulo por el que vas: el que tienes a medias si es posterior al último visto;
     * si no, el siguiente al último visto (o ese mismo si era el último). Null si no has visto nada.
     */
    /**
     * El capítulo que te toca: el que tienes a medias (el último que pusiste) o,
     * si lo terminaste, el siguiente.
     */
    private fun nextToWatch(s: Show): Episode? {
        val resume = getSharedPreferences("resume", MODE_PRIVATE)
        val times = getSharedPreferences("resume_t", MODE_PRIVATE)
        val lastCode = getSharedPreferences("series", MODE_PRIVATE).getInt("p:${s.key}", 0)
        val watched = watchedKeys()
        fun inProgress(e: Episode) = resume.getLong(epKey(e), 0L) > 0 || (e.offsetMs > 0 && !e.watched)
        // A medias: el que pusiste más recientemente
        val half = episodes.indices.filter { inProgress(episodes[it]) }
            .maxByOrNull { times.getLong(epKey(episodes[it]), 0L) }
        // Terminados: marcados como vistos, o anteriores al último que pusiste (si no está a medias)
        val done = episodes.indexOfLast { e ->
            e.watched || epKey(e) in watched || (lastCode > 0 && Episodes.code(e) <= lastCode && !inProgress(e))
        }
        val idx = when {
            half != null && half >= done -> half
            done >= 0 -> (done + 1).coerceAtMost(episodes.lastIndex)
            half != null -> half
            else -> return null
        }
        return episodes[idx]
    }

    private fun showSeason(pos: Int, focus: Episode? = null) {
        val season = seasons.getOrNull(pos) ?: return
        val list = episodes.filter { it.season == season }
        episodeAdapter.submit(list)
        val idx = focus?.let { list.indexOf(it) }?.takeIf { it >= 0 } ?: 0
        val lm = episodesView.layoutManager as LinearLayoutManager
        lm.scrollToPositionWithOffset(idx, (24 * resources.displayMetrics.density).toInt())
        // Dejar el foco del mando en ese capítulo (no al cambiar de temporada con las pastillas)
        if (focus != null) episodesView.post {
            episodesView.post { episodesView.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus() }
        }
    }

    private fun pickSource(ep: Episode) {
        val title = "${item.title} · T${ep.season}E${ep.number}"
        val key = "ep:${item.key}:${ep.season}:${ep.number}"
        val sources = ep.sources.sortedBy { it.origin.ordinal }
        val start = { src: SourceRef ->
            Episodes.markWatched(this, item, ep, Episodes.maxCode(episodes))
            play(title, src, key, sources)
        }
        if (sources.size == 1) {
            start(sources[0])
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Episodio ${ep.number}")
            .setItems(sources.map { it.label }.toTypedArray()) { _, which -> start(sources[which]) }
            .show()
    }

    // ---------- Mi lista de Plex ----------

    private fun addWatchlistButton() {
        val withTrackly = Trackly.linked(this)
        if (!Plex.loggedIn && !withTrackly) return
        val b = addSourceButton("") { }
        b.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
        val where = when {
            Plex.loggedIn && withTrackly -> "Mi lista (Plex y Trackly)"
            Plex.loggedIn -> "Mi lista de Plex"
            else -> "Mi lista (Trackly)"
        }
        fun inAny() = Watch.contains(item) || Trackly.inList(item)
        fun label(inList: Boolean = inAny()) {
            b.text = if (inList) "✓  En $where (quitar)" else "＋  Añadir a $where"
        }
        label()
        var busy = false
        b.setOnClickListener {
            // Mientras se guarda, más pulsaciones no hacen nada (y el botón no pierde el foco)
            if (busy) return@setOnClickListener
            busy = true
            val add = !inAny()
            // Respuesta inmediata: se marca ya, y si Plex falla se deshace
            label(add)
            lifecycleScope.launch {
                val result = withContext(Dispatchers.IO) {
                    runCatching {
                        // Trackly primero (si está conectado): así Mi lista se guarda aunque Plex no tenga el título
                        if (withTrackly) Trackly.setInList(this@DetailActivity, item, add)
                        if (!Plex.loggedIn) return@runCatching null
                        val guid = Watch.plexGuid(item)
                            ?: Plex.findGuid(item.title, item.year, item is Show)
                        if (guid == null) {
                            if (withTrackly) return@runCatching null
                            throw IOException("no se ha encontrado este título en Plex")
                        }
                        Plex.setWatchlist(guid, add)
                        guid
                    }
                }
                busy = false
                result.onSuccess { guid ->
                    val type = if (item is Show) "show" else "movie"
                    val p = Catalog.plex
                    val list = if (guid == null) {
                        // Solo Trackly: si se quita, también fuera de lo que había de Plex con ese título
                        if (add) p.watchlist else p.watchlist.filter { w -> !(Titles.key(w.title) == item.key && (w.year == null || w.year == item.year)) }
                    } else if (add) {
                        p.watchlist + WatchItem(guid, item.title, item.year, type, item.poster?.takeIf { it.startsWith("http") })
                    } else {
                        p.watchlist.filter { w ->
                            w.guid != guid && !(Titles.key(w.title) == item.key && (w.year == null || w.year == item.year))
                        }
                    }
                    Catalog.plex = p.copy(watchlist = list)
                    withContext(Dispatchers.Default) { Catalog.rebuildWatch() }
                    withContext(Dispatchers.IO) { Plex.saveCache(this@DetailActivity, Catalog.plex) }
                    label()
                    Toast.makeText(
                        this@DetailActivity,
                        if (add) "Añadido a Mi lista" else "Quitado de Mi lista",
                        Toast.LENGTH_SHORT,
                    ).show()
                }.onFailure { e ->
                    label()
                    Toast.makeText(
                        this@DetailActivity,
                        "No se pudo cambiar Mi lista: ${e.message ?: e.javaClass.simpleName}",
                        Toast.LENGTH_LONG,
                    ).show()
                }
            }
        }
    }

    // ---------- Reproducir ----------

    /** Si ya lo empezaste: continuar o empezar desde el principio. */
    private fun play(title: String, src: SourceRef, resumeKey: String, others: List<SourceRef> = emptyList()) {
        val saved = getSharedPreferences("resume", MODE_PRIVATE).getLong(resumeKey, 0L)
        if (saved <= 0L) {
            startPlayback(title, src, resumeKey, fromStart = false, others = others)
            return
        }
        val m = saved / 60_000
        val time = if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min"
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setItems(arrayOf("▶  Continuar ($time)", "⟲  Empezar desde el principio")) { _, which ->
                startPlayback(title, src, resumeKey, fromStart = which == 1, others = others)
            }
            .show()
    }

    /** Evita que varias pulsaciones abran el vídeo varias veces. */
    private var starting = false
    /** Se abrió el reproductor desde aquí (al volver, saltar al capítulo que toca). */
    private var backFromPlayer = false

    override fun onResume() {
        super.onResume()
        starting = false
        // Al volver del reproductor: actualizar ✓ y barras de progreso, y ponerte en el capítulo que te toca
        if (::item.isInitialized && item is Show) {
            episodeAdapter.refreshMarks()
            if (backFromPlayer && episodes.isNotEmpty()) {
                val next = nextToWatch(item as Show)
                if (next != null) {
                    val pos = seasons.indexOf(next.season).coerceAtLeast(0)
                    seasonAdapter.submit(seasons.map { if (it == 0) "Especiales" else "Temporada $it" }, pos)
                    showSeason(pos, focus = next)
                }
            }
        }
        backFromPlayer = false
    }

    private fun startPlayback(
        title: String,
        src: SourceRef,
        resumeKey: String,
        fromStart: Boolean,
        others: List<SourceRef> = emptyList(),
    ) {
        if (starting) return
        starting = true
        backFromPlayer = true
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_loading, null)
        view.findViewById<TextView>(R.id.text).text = "Cargando $title…"
        val loading = MaterialAlertDialogBuilder(this).setView(view).setCancelable(false).show()
        lifecycleScope.launch {
            var problem: String? = null
            var isAvi = false
            val playItem = try {
                withContext(Dispatchers.IO) {
                    if (src.origin == Origin.IPTV) {
                        // La dirección final la resuelve la app (algunas teles no pueden con las redirecciones del proveedor)
                        PlayItem(title, Http.resolve(src.url!!), resumeKey = resumeKey, fromStart = fromStart)
                    } else {
                        // Comprobar que el servidor responde (o buscar su dirección nueva) antes de abrir
                        Plex.ensure(src.plexServer!!) ?: throw IOException("el servidor de Plex no responde ahora")
                        val d = Plex.details(src.plexServer!!, src.plexKey!!)
                        problem = Codecs.problem(d.videoCodec, d.videoProfile, d.bitDepth)
                        isAvi = d.container.equals("avi", true) ||
                            d.videoCodec?.lowercase() in setOf("mpeg4", "msmpeg4", "msmpeg4v3", "divx", "xvid", "wmv3", "vc1")
                        // AVI antiguos: como la app de Plex, se pide al servidor que los "reempaquete"
                        // copiando el vídeo sin tocarlo (misma calidad), que se reproduce sin parones
                        val remux = if (isAvi) runCatching { Plex.remux(src.plexServer!!, src.plexKey!!) }.getOrNull() else null
                        val tech = listOfNotNull(
                            d.container?.uppercase(), d.videoCodec, d.videoProfile, "${d.bitDepth} bits",
                            remux?.let { "reempaquetado por Plex (vídeo original)" },
                        ).joinToString(" · ")
                        PlayItem(
                            title, remux ?: d.url, d.subs, resumeKey = resumeKey, fromStart = fromStart,
                            plexServer = src.plexServer, plexKey = src.plexKey,
                            techNote = "Archivo: $tech",
                            introStart = d.introStart, introEnd = d.introEnd, creditsAt = d.creditsAt,
                        )
                    }
                }
            } catch (e: CancellationException) {
                loading.dismiss()
                starting = false
                throw e
            } catch (e: Exception) {
                loading.dismiss()
                starting = false
                Toast.makeText(
                    this@DetailActivity,
                    "No se pudo abrir: ${e.message ?: e.javaClass.simpleName}",
                    Toast.LENGTH_LONG,
                ).show()
                return@launch
            }
            loading.dismiss()
            // Formatos con los que el reproductor normal no puede (AVI antiguos, 10 bits…): directamente VLC,
            // que reproduce el archivo original tal cual
            launchPlayer(playItem, vlc = problem != null || isAvi)
        }
    }

    private fun launchPlayer(playItem: PlayItem, vlc: Boolean = false) {
        starting = false
        Playback.item = playItem
        // Ver en compañía: se le abre también a la otra tele, en el mismo punto
        if (Sofa.active) {
            val start = Sofa.pendingStart ?: if (playItem.fromStart) 0L
            else getSharedPreferences("resume", MODE_PRIVATE).getLong(playItem.resumeKey, 0L)
            Sofa.announce(item, playItem.resumeKey, start)
        }
        if (vlc) {
            startActivity(Intent(this, VlcPlayerActivity::class.java))
            return
        }
        startActivity(
            Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_MODE, PlayerActivity.MODE_VOD)
        )
    }
}
