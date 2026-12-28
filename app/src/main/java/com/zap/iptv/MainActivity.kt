package com.zap.iptv

import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.edit
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private enum class Tab { HOME, MOVIES, SHOWS, WATCH, LIVE }

    private val prefs by lazy { getSharedPreferences("zap", MODE_PRIVATE) }

    private var tab = Tab.HOME
    /** Categorías del panel lateral: null = Todos, FAV = Favoritos. */
    private var sideKeys: List<String?> = emptyList()
    private var liveGroup: String? = null
    private val favorites = HashSet<String>()
    private sealed class VodFilter {
        object Home : VodFilter()
        object AZ : VodFilter()
        data class From(val origin: Origin) : VodFilter()
        data class Genre(val name: String) : VodFilter()
    }

    private var vodFilters: List<VodFilter> = listOf(VodFilter.Home)
    private var vodFilter: VodFilter = VodFilter.Home
    private var query = ""
    private lateinit var backdrop: Backdrop
    private lateinit var hero: View
    private lateinit var heroTitle: TextView
    private lateinit var heroMeta: TextView
    private lateinit var heroPlot: TextView
    private var heroOn = false
    private var typingJob: Job? = null
    private var filterJob: Job? = null
    private var busy = 0
    private val loadLock = Mutex()

    private lateinit var tabs: Map<Tab, TextView>
    private lateinit var chips: RecyclerView
    private lateinit var side: RecyclerView
    private lateinit var content: RecyclerView
    private lateinit var empty: View
    private lateinit var emptyText: TextView
    private lateinit var emptyAdd: View
    private lateinit var progress: View
    private lateinit var busyBar: View

    private val channelAdapter = ChannelAdapter(
        isFav = { it.url in favorites },
        epg = { Epg.nowNext(it.url) },
        requestEpg = { requestEpg(it) },
        onLong = { pos -> toggleFavorite(pos) },
    ) { pos -> openChannel(pos) }
    private val sideAdapter = ChipAdapter(R.layout.item_side) { pos -> onSide(pos) }
    private val posterAdapter = PosterAdapter({ spans() }) { item -> openDetail(item) }
    private val rowsAdapter = RowsAdapter { item -> openDetail(item) }
    /** Cuadrícula apaisada para la pestaña Series. */
    private val landAdapter = PosterAdapter({ spansLand() }, 0, true) { item -> openDetail(item) }
    private val chipAdapter = ChipAdapter { pos -> onChip(pos) }

    private val pickFile =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) {
                runCatching {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                setSource(uri.toString())
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Plex.init(this)
        Trackly.load(this)
        setContentView(R.layout.activity_main)
        backdrop = Backdrop(this)
        hero = findViewById(R.id.hero)
        heroTitle = findViewById(R.id.heroTitle)
        heroMeta = findViewById(R.id.heroMeta)
        heroPlot = findViewById(R.id.heroPlot)
        resources.displayMetrics.let { dm ->
            heroOn = dm.widthPixels / dm.density > 600
            // Altura fija: así las filas no saltan al cambiar de título
            hero.layoutParams = hero.layoutParams.apply { height = (dm.heightPixels * 0.25f).toInt() }
            // El texto ocupa la parte izquierda; a la derecha queda la imagen
            if (heroOn) hero.setPaddingRelative(hero.paddingStart, hero.paddingTop, (dm.widthPixels * 0.45f).toInt(), hero.paddingBottom)
        }

        tabs = mapOf(
            Tab.HOME to findViewById(R.id.tabHome),
            Tab.MOVIES to findViewById(R.id.tabMovies),
            Tab.SHOWS to findViewById(R.id.tabShows),
            Tab.WATCH to findViewById(R.id.tabWatch),
            Tab.LIVE to findViewById(R.id.tabLive),
        )
        chips = findViewById(R.id.chips)
        side = findViewById(R.id.side)
        side.layoutManager = LinearLayoutManager(this)
        side.adapter = sideAdapter
        side.isFocusable = false
        // Panel más estrecho en pantallas pequeñas (móvil)
        val widthDp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        side.layoutParams = side.layoutParams.apply {
            width = ((if (widthDp > 700) 220 else 120) * resources.displayMetrics.density).toInt()
        }
        favorites += prefs.getStringSet("favs", emptySet()).orEmpty()
        content = findViewById(R.id.content)
        empty = findViewById(R.id.empty)
        emptyText = findViewById(R.id.emptyText)
        emptyAdd = findViewById(R.id.emptyAdd)
        progress = findViewById(R.id.progress)
        busyBar = findViewById(R.id.busyBar)

        chips.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        chips.adapter = chipAdapter
        // Con el mando, el foco va a los elementos y no a la lista vacía
        chips.isFocusable = false
        content.isFocusable = false
        content.setHasFixedSize(true)
        content.setItemViewCacheSize(24)

        tab = runCatching { Tab.valueOf(prefs.getString("tab", "HOME")!!) }.getOrDefault(Tab.HOME)
        for ((t, v) in tabs) v.setOnClickListener { selectTab(t) }
        findViewById<View>(R.id.tabSearch).setOnClickListener {
            startActivity(Intent(this, SearchActivity::class.java))
        }

        findViewById<View>(R.id.settings).setOnClickListener { showSources() }
        findViewById<View>(R.id.reload).setOnClickListener { reloadAll() }
        emptyAdd.setOnClickListener { if (tab == Tab.LIVE) showAddDialog() else showSources() }
        setupBack()
        findViewById<EditText>(R.id.search).doAfterTextChanged { text ->
            query = text?.toString()?.trim().orEmpty()
            typingJob?.cancel()
            typingJob = lifecycleScope.launch {
                delay(150)
                refresh(scrollTop = true)
            }
        }

        // Con fuentes ya configuradas, al abrir se ve "Cargando" (no el botón de añadir fuente)
        startingUp = prefs.getString(KEY_SRC, null) != null || Plex.loggedIn
        selectTab(tab)
        showLastCrash()

        // Arranque instantáneo con lo guardado y actualización en segundo plano
        val handled = savedInstanceState == null && handleIntent(intent)
        lifecycleScope.launch {
            val src = prefs.getString(KEY_SRC, null)
            // Cada fuente se muestra en cuanto está lista, sin esperar a la otra
            val iptvJob = async(Dispatchers.IO) {
                if (handled) null else runCatching { Iptv.loadCached(this@MainActivity, src) }.getOrNull()
            }
            val plexJob = async(Dispatchers.IO) { runCatching { Plex.loadCached(this@MainActivity) }.getOrNull() }
            launch {
                plexJob.await()?.let {
                    Catalog.plex = it
                    rebuild()
                    // Dirección actual de los servidores, ya (sin esperar a recargar la biblioteca)
                    withContext(Dispatchers.IO) { runCatching { Plex.reconnect() } }
                }
            }
            launch {
                iptvJob.await()?.let {
                    Catalog.iptv = it
                    rebuild()
                }
            }
            val iptv = iptvJob.await()
            val plex = plexJob.await()
            startingUp = false
            if (iptv == null && plex == null) rebuild()
            updateEmpty()

            val now = System.currentTimeMillis()
            val needIptv = !handled && src != null && (iptv == null || now - prefs.getLong("iptv_time", 0) > STALE)
            val needPlex = Plex.loggedIn && (plex == null || now - prefs.getLong("plex_time", 0) > STALE)
            // Si ya hay algo que enseñar, la actualización por internet espera un poco
            // para no competir con las carátulas de la primera pantalla
            if ((needIptv && iptv != null) || (needPlex && plex != null)) delay(12_000)
            if (needIptv && src != null) refreshIptv(src, silent = iptv != null)
            if (needPlex) refreshPlex(silent = plex != null)
            if (now - prefs.getLong("update_check", 0) > STALE) checkUpdate(manual = false)
        }
    }

    /** Si la app se cerró la última vez, enseñar el motivo (para poder arreglarlo). */
    private fun showLastCrash() {
        val text = ZapApp.takeCrash(application) ?: return
        // Lo importante está en las primeras líneas
        val short = text.lineSequence().take(18).joinToString("\n")
        MaterialAlertDialogBuilder(this)
            .setTitle("La app se cerró inesperadamente")
            .setMessage("Haz una foto de esta pantalla para poder arreglarlo:\n\n$short")
            .setPositiveButton("Entendido", null)
            .show()
    }

    /**
     * Atrás: con una búsqueda → la borra y vuelve a Inicio; en otra pestaña → Inicio;
     * en Inicio → pregunta si quieres salir.
     */
    private fun setupBack() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val search = findViewById<EditText>(R.id.search)
                when {
                    query.isNotEmpty() || search.text.isNotEmpty() -> {
                        search.setText("")
                        query = ""
                        selectTab(Tab.HOME)
                        tabs[Tab.HOME]?.requestFocus()
                    }
                    tab != Tab.HOME -> {
                        selectTab(Tab.HOME)
                        tabs[Tab.HOME]?.requestFocus()
                    }
                    else -> MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("¿Salir de Zap?")
                        .setPositiveButton("Salir") { _, _ -> finish() }
                        .setNegativeButton("Cancelar", null)
                        .show()
                        .getButton(AlertDialog.BUTTON_NEGATIVE)?.requestFocus()
                }
            }
        })
    }

    // ---------- Pestañas y filtros ----------

    private fun spansLand(): Int {
        val dp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        return (dp / 240f).toInt().coerceIn(2, 5)
    }

    private fun spans(): Int {
        val dp = resources.displayMetrics.widthPixels / resources.displayMetrics.density
        return (dp / 130f).toInt().coerceIn(3, 8)
    }

    private fun selectTab(t: Tab) {
        if (t != tab) vodFilter = VodFilter.Home
        tab = t
        prefs.edit { putString("tab", t.name) }
        for ((k, v) in tabs) v.isSelected = k == t
        updateHero()
        renderChips()
        refresh(scrollTop = true)
    }

    /** Cambia la lista de contenido (canales, filas o cuadrícula) solo si hace falta. */
    private fun useAdapter(a: RecyclerView.Adapter<*>) {
        if (content.adapter === a) return
        content.layoutManager = when {
            a === posterAdapter -> GridLayoutManager(this, spans())
            a === landAdapter -> GridLayoutManager(this, spansLand())
            a === rowsAdapter -> RowsLayoutManager(this)
            else -> LinearLayoutManager(this)
        }
        content.adapter = a
        updateHero()
    }

    // ---------- Fondo y cabecera del título enfocado (estilo Plex) ----------

    private fun showHero(item: CatalogItem) {
        if (tab == Tab.LIVE) return
        backdrop.show(item.art ?: item.poster)
        heroTitle.text = item.title
        heroPlot.text = item.plot.orEmpty()
        heroItem = item
        loadRatings(item)
        updateHero()
    }

    // Notas de IMDb y Rotten Tomatoes (de Plex), se piden al enfocar y se guardan en memoria
    private var heroItem: CatalogItem? = null
    private var ratingsJob: Job? = null
    private val ratingsCache = object : LinkedHashMap<String, Plex.Ratings>(200, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Plex.Ratings>?) = size > 300
    }

    private fun plexRef(item: CatalogItem): Pair<String, String>? = when (item) {
        is Movie -> item.sources.firstOrNull { it.plexServer != null && it.plexKey != null }?.let { it.plexServer!! to it.plexKey!! }
        is Show -> item.plex.firstOrNull()?.let { it.server to it.key }
        else -> null
    }

    private fun heroMetaText(item: CatalogItem, r: Plex.Ratings?): String {
        val notes = ArrayList<String>()
        if (r != null && !r.empty) {
            r.imdb?.let { notes += "IMDb %.1f".format(it) }
            r.critics?.let { notes += (if (r.fresh) "🍅 " else "🥀 ") + "$it%" }
            r.audience?.let { notes += "🍿 $it%" }
            if (notes.isEmpty()) r.tmdb?.let { notes += "TMDB %.1f".format(it) }
        } else {
            item.rating?.let { notes += "★ %.1f".format(it) }
        }
        return (listOfNotNull(
            if (item is Show) "Serie" else "Película",
            item.year?.toString(),
            item.genres.take(2).joinToString(", ").ifEmpty { null },
            item.quality,
        ) + notes).joinToString("  ·  ")
    }

    private fun loadRatings(item: CatalogItem) {
        ratingsJob?.cancel()
        val ref = plexRef(item)
        val cached = ref?.let { ratingsCache["${it.first}/${it.second}"] }
        heroMeta.text = heroMetaText(item, cached)
        if (ref == null || cached != null) return
        ratingsJob = lifecycleScope.launch {
            delay(450) // solo si te paras en el título
            val r = withContext(Dispatchers.IO) { runCatching { Plex.ratings(ref.first, ref.second) }.getOrNull() } ?: return@launch
            ratingsCache["${ref.first}/${ref.second}"] = r
            if (heroItem === item) heroMeta.text = heroMetaText(item, r)
        }
    }

    /** Sin nada enfocado en las filas: la cabecera y el fondo muestran el primer título. */
    private fun heroForFirst(rows: List<Row>) {
        if (content.hasFocus()) return
        rows.firstOrNull()?.items?.firstOrNull()?.let { showHero(it) }
    }

    private fun updateHero() {
        if (!::hero.isInitialized) return
        if (tab == Tab.LIVE) backdrop.hide()
        hero.isVisible = heroOn && tab != Tab.LIVE && content.adapter === rowsAdapter && heroTitle.text.isNotEmpty()
    }

    private fun renderChips() {
        side.isVisible = tab == Tab.LIVE && Catalog.live.isNotEmpty()
        if (tab == Tab.LIVE) {
            chips.isVisible = false
            renderSide()
        } else if (tab == Tab.HOME || tab == Tab.WATCH) {
            chips.isVisible = false
        } else {
            val list: List<CatalogItem> = if (tab == Tab.MOVIES) Catalog.movies else Catalog.shows
            val genres = if (tab == Tab.MOVIES) Catalog.movieGenres else Catalog.showGenres
            val both = list.any { Origin.PLEX in it.origins } && list.any { Origin.IPTV in it.origins }
            vodFilters = buildList {
                add(VodFilter.Home)
                add(VodFilter.AZ)
                if (both) {
                    add(VodFilter.From(Origin.PLEX))
                    add(VodFilter.From(Origin.IPTV))
                }
                genres.take(40).forEach { add(VodFilter.Genre(it)) }
            }
            if (vodFilter !in vodFilters) vodFilter = VodFilter.Home
            val labels = vodFilters.map { f ->
                when (f) {
                    VodFilter.Home -> "Inicio"
                    VodFilter.AZ -> "Todo A–Z"
                    is VodFilter.From -> "Solo ${f.origin.label}"
                    is VodFilter.Genre -> f.name
                }
            }
            chipAdapter.submit(labels, vodFilters.indexOf(vodFilter).coerceAtLeast(0))
            chips.isVisible = list.isNotEmpty()
        }
    }

    private fun onChip(pos: Int) {
        vodFilter = vodFilters.getOrElse(pos) { VodFilter.Home }
        refresh(scrollTop = true)
    }

    // ---------- TV en directo: categorías y favoritos ----------

    private fun renderSide() {
        val groups = Catalog.live.map { it.group }.distinct()
        val hasFavs = Catalog.live.any { it.url in favorites }
        sideKeys = buildList {
            if (hasFavs) add(FAV)
            add(null)
            addAll(groups)
        }
        val lg = liveGroup
        if (lg !in sideKeys) liveGroup = null
        sideAdapter.submit(
            sideKeys.map { k -> when (k) { FAV -> "★ Favoritos"; null -> "Todos"; else -> k } },
            sideKeys.indexOf(liveGroup).coerceAtLeast(0),
        )
    }

    private fun onSide(pos: Int) {
        liveGroup = sideKeys.getOrNull(pos)
        refresh(scrollTop = true)
    }

    // ---------- Guía de programación de los favoritos ----------

    private val epgLoading = HashSet<String>()
    private val epgLimit = kotlinx.coroutines.sync.Semaphore(4)

    private fun requestEpg(ch: Channel) {
        val acc = Xtream.Account.parse(prefs.getString("src", null)) ?: return
        if (!epgLoading.add(ch.url)) return
        lifecycleScope.launch {
            epgLimit.acquire()
            try {
                withContext(Dispatchers.IO) { Epg.fetch(acc, ch.url) }
            } finally {
                epgLimit.release()
                epgLoading.remove(ch.url)
            }
            val i = channelAdapter.items.indexOfFirst { it.url == ch.url }
            if (i >= 0) channelAdapter.notifyItemChanged(i, "epg")
        }
    }

    /** Cada minuto se actualiza la barra de progreso y el programa que toca. */
    private val epgTicker = object : Runnable {
        override fun run() {
            if (tab == Tab.LIVE && content.adapter === channelAdapter && channelAdapter.itemCount > 0) {
                channelAdapter.notifyItemRangeChanged(0, channelAdapter.itemCount, "epg")
            }
            content.postDelayed(this, 60_000)
        }
    }

    private fun toggleFavorite(pos: Int) {
        val ch = channelAdapter.items.getOrNull(pos) ?: return
        if (!favorites.remove(ch.url)) {
            favorites += ch.url
            toast("★ ${ch.name} añadido a favoritos")
        } else {
            toast("${ch.name} quitado de favoritos")
        }
        prefs.edit { putStringSet("favs", HashSet(favorites)) }
        renderSide()
        refresh()
    }

    /**
     * Seguir viendo: pelis a medias y series que estás viendo (aunque hayas
     * terminado el último capítulo), de lo más reciente a lo más antiguo.
     */
    private fun resumeItems(t: Tab): List<CatalogItem> {
        val resume = getSharedPreferences("resume", MODE_PRIVATE).all.keys
        val times = getSharedPreferences("resume_t", MODE_PRIVATE)
        val series = getSharedPreferences("series", MODE_PRIVATE)
        val movies = Catalog.movies.associateBy { it.key }
        val shows = Catalog.shows.associateBy { it.key }
        val entries = ArrayList<Pair<CatalogItem, Long>>()
        if (t != Tab.SHOWS) {
            for (k in resume) if (k.startsWith("movie:")) {
                movies[k.removePrefix("movie:")]?.let { entries += it to times.getLong(k, 0L) }
            }
        }
        if (t != Tab.MOVIES) {
            // Series terminadas (viste el último capítulo hasta el final): fuera, como una peli acabada
            val done = HashMap<String, Boolean>()
            fun finished(key: String) = done.getOrPut(key) { Episodes.finished(this, key) }
            for (k in resume) if (k.startsWith("ep:")) {
                val key = k.removePrefix("ep:").substringBefore(':')
                if (finished(key)) continue
                shows[key]?.let { entries += it to times.getLong(k, 0L) }
            }
            val since = System.currentTimeMillis() - 60L * 24 * 60 * 60 * 1000
            for ((k, v) in series.all) if (k.startsWith("t:") && v is Long && v > since) {
                val key = k.removePrefix("t:")
                if (finished(key)) continue
                shows[key]?.let { entries += it to v }
            }
            // Capítulo nuevo: cuenta como "visto ahora" el día que salió el aviso
            for (show in Catalog.newEpisodes) {
                val at = Episodes.newSince(this, show.key)
                if (at > 0 && shows.containsKey(show.key)) entries += show to at
            }
        }
        // Títulos de Mi lista que estaban sin fuentes y ya han llegado (NUEVO ESTRENO)
        for ((item, at) in Trackly.estrenos(this)) {
            if ((item is Show && t != Tab.MOVIES) || (item is Movie && t != Tab.SHOWS)) entries += item to at
        }
        return entries.sortedByDescending { it.second }.map { it.first }.distinct().take(25)
    }

    private fun refresh(scrollTop: Boolean = false) {
        val t = tab
        val q = query
        val g = liveGroup
        val f = vodFilter
        filterJob?.cancel()
        filterJob = lifecycleScope.launch {
            if (t == Tab.LIVE) {
                val src = Catalog.live
                val favs = HashSet(favorites)
                val res = withContext(Dispatchers.Default) {
                    val inGroup = when (g) {
                        FAV -> src.filter { it.url in favs }
                        // En "Todos", los favoritos primero
                        null -> if (favs.isEmpty()) src else src.filter { it.url in favs } + src.filter { it.url !in favs }
                        else -> src.filter { it.group == g }
                    }
                    if (q.isEmpty()) inGroup else Search.channels(inGroup, q)
                }
                useAdapter(channelAdapter)
                channelAdapter.submit(res)
            } else if (q.isNotEmpty()) {
                // La búsqueda encuentra pelis y series estés en la pestaña que estés
                val res = withContext(Dispatchers.Default) { Search.items(Catalog.movies + Catalog.shows, q) }
                useAdapter(posterAdapter)
                posterAdapter.showKind = true
                posterAdapter.submit(res)
            } else if (t == Tab.WATCH) {
                useAdapter(posterAdapter)
                posterAdapter.showKind = true
                posterAdapter.submit(Catalog.watchAll)
            } else if (t == Tab.HOME || f == VodFilter.Home) {
                // Filas (Inicio, Películas, Series): lo último calculado se enseña al instante
                // y se recalcula en segundo plano; solo se repinta si algo ha cambiado
                val cached = rowsCache[t]
                if (cached != null) {
                    showRows(t, cached)
                    if (scrollTop) content.scrollToPosition(0)
                    updateEmpty()
                }
                val rows = withContext(Dispatchers.Default) { computeRows(t) }
                rowsCache[t] = rows
                showRows(t, rows)
                if (cached != null) {
                    updateEmpty()
                    warmRows()
                    return@launch
                }
                warmRows()
            } else {
                val shows = t == Tab.SHOWS
                val src: List<CatalogItem> = if (shows) Catalog.shows else Catalog.movies
                run {
                    val res = withContext(Dispatchers.Default) {
                        when {
                            f is VodFilter.From -> src.filter { f.origin in it.origins }.sortedByDescending { it.added }
                            f is VodFilter.Genre -> Home.byGenre(src, f.name)
                            else -> src
                        }
                    }
                    val grid = posterAdapter
                    useAdapter(grid)
                    grid.showKind = false
                    grid.submit(res)
                }
            }
            if (scrollTop) content.scrollToPosition(0)
            updateEmpty()
        }
    }

    // ---------- Filas precalculadas por pestaña (para cambiar de pestaña sin esperas) ----------

    private val rowsCache = java.util.concurrent.ConcurrentHashMap<Tab, List<Row>>()
    private var warmJob: Job? = null

    /** Todo el cálculo pesado, fuera del hilo de la pantalla. */
    private fun computeRows(t: Tab): List<Row> = when (t) {
        Tab.HOME -> {
            val genres = (Catalog.movieGenres + Catalog.showGenres).distinctBy { Titles.genreKey(it) }
            Home.rows(Catalog.movies + Catalog.shows, resumeItems(Tab.HOME), genres, emptyList(), Catalog.newEpisodes, trendingItems())
        }
        Tab.SHOWS -> Home.rows(Catalog.shows, resumeItems(t), Catalog.showGenres, emptyList(), Catalog.newEpisodes, trendingItems())
        else -> Home.rows(Catalog.movies, resumeItems(t), Catalog.movieGenres, emptyList(), emptyList(), trendingItems())
    }

    private fun showRows(t: Tab, rows: List<Row>) {
        useAdapter(rowsAdapter)
        rowsAdapter.showKind = t == Tab.HOME
        rowsAdapter.submit(rows)
        heroForFirst(rows)
    }

    /** Con la app parada, se dejan preparadas las otras pestañas de filas. */
    private fun warmRows() {
        warmJob?.cancel()
        warmJob = lifecycleScope.launch {
            delay(1_500)
            for (t in listOf(Tab.HOME, Tab.MOVIES, Tab.SHOWS)) {
                if (t == tab) continue
                rowsCache[t] = withContext(Dispatchers.Default) { computeRows(t) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        PosterAdapter.onFocus = { showHero(it) }
        PosterAdapter.progressOf = { Progress.of(this, it) }
        content.removeCallbacks(epgTicker)
        content.postDelayed(epgTicker, 60_000)
        // Al volver del reproductor, actualizar "Seguir viendo"
        // y "Mi lista" por si has añadido o quitado algo desde una ficha
        if (query.isEmpty() && (content.adapter === rowsAdapter || tab == Tab.WATCH)) {
            refresh()
        }
        syncTrackly()
        Remote.ensure(this)
    }

    override fun onPause() {
        super.onPause()
        PosterAdapter.onFocus = null
        content.removeCallbacks(epgTicker)
    }

    private var startingUp = false

    private fun updateEmpty() {
        val count = content.adapter?.itemCount ?: 0
        val nothing = when (tab) {
            Tab.LIVE -> Catalog.live.isEmpty()
            Tab.MOVIES -> Catalog.movies.isEmpty()
            Tab.SHOWS -> Catalog.shows.isEmpty()
            Tab.HOME -> Catalog.movies.isEmpty() && Catalog.shows.isEmpty()
            Tab.WATCH -> Catalog.watchAll.isEmpty()
        }
        progress.isVisible = (busy > 0 || startingUp) && nothing
        busyBar.isVisible = loudBusy > 0 && !nothing
        empty.isVisible = busy == 0 && !(startingUp && nothing) && (nothing || count == 0)
        emptyAdd.isVisible = nothing
        emptyText.text = when {
            !nothing -> "Sin resultados"
            tab == Tab.LIVE -> "Añade una lista IPTV para ver canales"
            tab == Tab.WATCH && !Plex.loggedIn && !Trackly.linked(this) -> "Conecta tu cuenta de Plex o Trackly para ver tu lista"
            tab == Tab.WATCH -> "Tu lista está vacía.\nAñade títulos desde su ficha (aquí o en Trackly)."
            else -> "Añade una lista IPTV o conecta Plex"
        }
        emptyAdd.isVisible = nothing && !(tab == Tab.WATCH && (Plex.loggedIn || Trackly.linked(this)))
        // Si el foco se ha quedado en algo que ya no se ve, llevarlo al botón
        if (emptyAdd.isShown) {
            val f = currentFocus
            if (f == null || !f.isShown || f === content) emptyAdd.requestFocus()
        }
    }

    // Botón ☰ (menú) del mando: abrir las fuentes
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU) {
            showSources()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private val rebuildLock = Mutex()

    private fun rebuild() {
        lifecycleScope.launch {
            try {
                rebuildLock.withLock {
                    withContext(Dispatchers.Default) {
                        Catalog.rebuild()
                        // Tu "Seguir viendo" de Plex
                        runCatching { PlexSync.importProgress(this@MainActivity) }
                    }
                }
            } catch (e: OutOfMemoryError) {
                toast("Sin memoria suficiente para preparar el catálogo")
                return@launch
            }
            renderChips()
            refresh()
            checkNewEpisodes()
            loadTrending()
            syncTrackly(force = true)
        }
    }

    // ---------- Trackly (Tu lista Zap y avisos de lo que ves) ----------

    private var tracklyJob: Job? = null
    private var tracklyAt = 0L

    /** Mi lista igual en Zap y en Trackly, y qué títulos de la lista acaban de llegar. */
    private fun syncTrackly(force: Boolean = false) {
        if (!Trackly.linked(this)) return
        if (tracklyJob?.isActive == true) return
        if (!force && System.currentTimeMillis() - tracklyAt < 2 * 60 * 1000L) return
        tracklyAt = System.currentTimeMillis()
        tracklyJob = lifecycleScope.launch {
            val before = Trackly.estrenos(this@MainActivity).map { it.first.key }.toSet()
            val changed = withContext(Dispatchers.IO) { runCatching { Trackly.sync(this@MainActivity) }.getOrDefault(false) }
            val now = Trackly.estrenos(this@MainActivity)
            val fresh = now.filter { it.first.key !in before }
            if (changed || fresh.isNotEmpty()) {
                withContext(Dispatchers.Default) { Catalog.rebuildWatch() }
                rowsCache.clear()
                if (query.isEmpty() && tab != Tab.LIVE) refresh()
            }
            if (fresh.isNotEmpty()) {
                toast(
                    if (fresh.size == 1) "Nuevo estreno de Mi lista: ${fresh[0].first.title} (en Seguir viendo)"
                    else "${fresh.size} títulos de Mi lista ya se pueden ver (en Seguir viendo)"
                )
            }
        }
    }

    // ---------- Tendencias (lo más visto ahora en Plex) ----------

    @Volatile private var trendRaw: List<WatchItem> = emptyList()
    @Volatile private var trendCache: Pair<List<Any>, List<CatalogItem>>? = null
    private var trendJob: Job? = null
    private val trendFile by lazy { java.io.File(filesDir, "trending.txt") }

    /** Las tendencias que están en tu catálogo (se recalcula solo si cambia algo). */
    private fun trendingItems(): List<CatalogItem> {
        val raw = trendRaw
        if (raw.isEmpty()) return emptyList()
        val movies = Catalog.movies
        val shows = Catalog.shows
        val stamp = listOf<Any>(raw, movies, shows)
        trendCache?.let { (k, v) -> if (k.size == 3 && k.indices.all { k[it] === stamp[it] }) return v }
        val mIdx = Watch.Index(movies)
        val sIdx = Watch.Index(shows)
        val list = raw.mapNotNull { w -> if (w.type == "show") sIdx.find(w) else mIdx.find(w) }.distinct()
        trendCache = stamp to list
        return list
    }

    /** Lee las tendencias guardadas y, como mucho cada 6 horas, las pide de nuevo a Plex. */
    private fun loadTrending() {
        if (trendRaw.isEmpty()) {
            trendRaw = runCatching {
                trendFile.readLines().mapNotNull { l ->
                    val p = l.split('\t')
                    if (p.size < 4) null
                    else WatchItem(p[0].ifEmpty { null }, p[1], p[2].toIntOrNull(), p[3])
                }
            }.getOrDefault(emptyList())
            if (trendRaw.isNotEmpty() && (tab == Tab.HOME || tab == Tab.MOVIES || tab == Tab.SHOWS)) refresh()
        }
        if (!Plex.loggedIn || trendJob?.isActive == true) return
        if (trendFile.exists() && System.currentTimeMillis() - trendFile.lastModified() < 6 * 60 * 60 * 1000L) return
        trendJob = lifecycleScope.launch {
            delay(15_000)
            val fresh = withContext(Dispatchers.IO) { runCatching { Plex.trending() }.getOrDefault(emptyList()) }
            if (fresh.isEmpty()) return@launch
            withContext(Dispatchers.IO) {
                runCatching {
                    trendFile.writeText(fresh.joinToString("\n") { w ->
                        listOf(w.guid.orEmpty(), w.title.replace('\t', ' '), w.year?.toString().orEmpty(), w.type)
                            .joinToString("\t")
                    })
                }
            }
            trendRaw = fresh
            if (tab == Tab.HOME || tab == Tab.MOVIES || tab == Tab.SHOWS) refresh()
        }
    }

    private var newEpisodesJob: Job? = null

    /** Series que estabas viendo con capítulos nuevos (se revisa como mucho cada 2 horas). */
    private fun checkNewEpisodes() {
        val shows = Catalog.shows
        if (shows.isEmpty()) return
        val byKey = shows.associateBy { it.key }
        Catalog.newEpisodes = Episodes.newKeys(this).mapNotNull { byKey[it] }
        if (newEpisodesJob?.isActive == true) return
        if (System.currentTimeMillis() - Episodes.lastCheck(this) < 2 * 60 * 60 * 1000L) return
        newEpisodesJob = lifecycleScope.launch {
            // Sin prisa: primero que carguen las imágenes de la pantalla
            delay(20_000)
            val keys = withContext(Dispatchers.IO) {
                runCatching { Episodes.checkNew(this@MainActivity, shows) }.getOrNull()
            } ?: return@launch
            val found = keys.mapNotNull { byKey[it] }
            val changed = found.map { it.key }.toSet() != Catalog.newEpisodes.map { it.key }.toSet()
            Catalog.newEpisodes = found
            // Repintar ya las filas (antes la etiqueta no salía hasta cambiar de pestaña o volver a la app)
            if (changed) {
                rowsCache.clear()
                if (tab == Tab.HOME || tab == Tab.SHOWS) refresh()
            }
            if (found.isNotEmpty()) {
                toast(
                    if (found.size == 1) "Nuevo capítulo de ${found[0].title} (en Seguir viendo)"
                    else "Nuevos capítulos de ${found.size} series que estás viendo (en Seguir viendo)"
                )
            }
            if (tab == Tab.SHOWS || tab == Tab.HOME) refresh()
        }
    }

    // ---------- Abrir contenido ----------

    private fun openChannel(pos: Int) {
        Playback.live = channelAdapter.items
        startActivity(
            Intent(this, PlayerActivity::class.java)
                .putExtra(PlayerActivity.EXTRA_MODE, PlayerActivity.MODE_LIVE)
                .putExtra(PlayerActivity.EXTRA_INDEX, pos)
        )
    }

    private fun openDetail(item: CatalogItem) {
        Playback.selected = item
        startActivity(Intent(this, DetailActivity::class.java))
    }

    // ---------- Carga de fuentes ----------

    /** Las actualizaciones automáticas en segundo plano no enseñan la barra de arriba. */
    private fun setBusy(delta: Int, silent: Boolean = false) {
        busy = (busy + delta).coerceAtLeast(0)
        if (!silent) loudBusy = (loudBusy + delta).coerceAtLeast(0)
        updateEmpty()
    }

    private var loudBusy = 0

    private fun reloadAll() {
        val src = prefs.getString(KEY_SRC, null)
        if (src == null && !Plex.loggedIn) {
            showSources()
            return
        }
        src?.let { refreshIptv(it) }
        if (Plex.loggedIn) refreshPlex()
    }

    private fun setSource(src: String, preloaded: String? = null) {
        prefs.edit { putString(KEY_SRC, src) }
        refreshIptv(src, preloaded)
    }

    private fun refreshIptv(src: String, preloaded: String? = null, silent: Boolean = false) {
        setBusy(1, silent)
        lifecycleScope.launch {
            try {
                val data = loadLock.withLock {
                    withContext(Dispatchers.IO) { Iptv.refresh(this@MainActivity, src, preloaded) }
                }
                Catalog.iptv = data
                prefs.edit { putLong("iptv_time", System.currentTimeMillis()) }
                rebuild()
                if (!silent) toast("IPTV: ${data.live.size} canales · ${data.movies.size} pelis · ${data.shows.size} series")
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                toast("La lista es demasiado grande para la memoria de este dispositivo")
            } catch (e: Exception) {
                toast("No se pudo cargar la lista: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                setBusy(-1, silent)
            }
        }
    }

    private fun refreshPlex(silent: Boolean = false) {
        setBusy(1, silent)
        lifecycleScope.launch {
            try {
                val data = loadLock.withLock {
                    withContext(Dispatchers.IO) { Plex.refresh(this@MainActivity, Catalog.plex) }
                }
                Catalog.plex = data
                prefs.edit { putLong("plex_time", System.currentTimeMillis()) }
                rebuild()
                if (!silent) {
                    if (data.movies.isEmpty() && data.shows.isEmpty()) {
                        MaterialAlertDialogBuilder(this@MainActivity)
                            .setTitle("Plex no ha devuelto contenido")
                            .setMessage(Plex.status)
                            .setPositiveButton("Entendido", null)
                            .show()
                    }
                    else toast("Plex: ${data.movies.size} pelis · ${data.shows.size} series")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                toast("La biblioteca de Plex es demasiado grande para la memoria de este dispositivo")
            } catch (e: Exception) {
                if (e is HttpException && e.code == 401) {
                    Plex.logout(this@MainActivity)
                    Catalog.plex = PlexData.EMPTY
                    rebuild()
                    toast("La sesión de Plex ha caducado. Vuelve a conectar.")
                } else {
                    toast("No se pudo cargar Plex: ${e.message ?: e.javaClass.simpleName}")
                }
            } finally {
                setBusy(-1, silent)
            }
        }
    }

    // ---------- Recibir listas (QR, compartir, abrir archivo) ----------

    private fun receive(payload: String) {
        val text = payload.trim()
        val url = URL_RE.find(text)?.value
        if (!text.contains("#EXTINF", ignoreCase = true) && url != null) setSource(url)
        else setSource(Iptv.LOCAL, text)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?): Boolean {
        intent ?: return false
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_VIEW -> intent.data
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT)
                if (!text.isNullOrBlank()) {
                    receive(text)
                    return true
                }
                if (Build.VERSION.SDK_INT >= 33) {
                    intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
                }
            }
            else -> null
        }
        uri ?: return false
        if (uri.scheme == "http" || uri.scheme == "https") {
            setSource(uri.toString())
            return true
        }
        setBusy(1)
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { Source.read(this@MainActivity, uri.toString()) }.getOrNull()
            }
            setBusy(-1)
            if (text != null) receive(text) else toast("No se pudo abrir el archivo")
        }
        return true
    }

    // ---------- Diálogos ----------

    private fun showSources() {
        val iptv = Iptv.describe(prefs.getString(KEY_SRC, null))
        val plex = if (Plex.loggedIn) "Conectado" + (Plex.user?.let { " · $it" } ?: "") else "Sin conectar"
        val version = runCatching { Updater.versionName(this) }.getOrDefault("")
        MaterialAlertDialogBuilder(this)
            .setTitle("Ajustes")
            .setItems(
                arrayOf(
                    "Lista IPTV\n$iptv",
                    "Plex\n$plex",
                    "Audio por defecto\n${Languages.audioLabel(this)}",
                    "Subtítulos por defecto\n${Languages.subsLabel(this)}",
                    "Formato de subtítulos\n${SubStyle.summary(this)}",
                    "Sonido\n${AudioMode.label(this)}",
                    "🛋 Ver en compañía\n" + (Sofa.code?.let { "Sesión $it activa" } ?: "Ver lo mismo a la vez que otra tele"),
                    "Trackly\n" + (if (Trackly.linked(this)) "Conectado: lo que veas llega a tu bandeja de Trackly" else "Conectar con Trackly"),
                    "Actualizar app\nVersión $version",
                )
            ) { _, which ->
                when (which) {
                    0 -> showAddDialog()
                    1 -> if (Plex.loggedIn) showPlexMenu() else plexLogin()
                    2 -> pickLanguage(audio = true)
                    3 -> pickLanguage(audio = false)
                    4 -> showSubStyle()
                    5 -> showAudioMode()
                    6 -> showSofa()
                    7 -> showTrackly()
                    else -> checkUpdate(manual = true)
                }
            }
            .show()
    }

    // ---------- Sonido ----------

    private fun showAudioMode() {
        val on = AudioMode.passthrough(this)
        MaterialAlertDialogBuilder(this)
            .setTitle("Sonido de pelis y series")
            .setSingleChoiceItems(
                arrayOf(
                    "Convertido en Zap (recomendado)\nEl audio va siempre a la par con la imagen",
                    "Sin convertir\nSolo si tienes barra de sonido o amplificador con Dolby/DTS y lo notas mejor",
                ),
                if (on) 1 else 0,
            ) { d, which ->
                AudioMode.set(this, which == 1)
                d.dismiss()
                toast(if (which == 1) "Sonido sin convertir (se aplica en el próximo vídeo)" else "Sonido convertido en Zap (se aplica en el próximo vídeo)")
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    // ---------- Trackly ----------

    private fun showTrackly() {
        if (Trackly.linked(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Trackly")
                .setMessage(
                    "Esta tele está conectada con Trackly.\n\n" +
                        "• Lo que termines de ver llega a la bandeja «Visto en Zap TV» de Trackly, y allí decides si es tuyo.\n" +
                        "• Mi lista es la misma que «Tu lista Zap» de Trackly: lo que añadas en una app sale en la otra.\n\n" +
                        "Zap no guarda tu cuenta ni tu contraseña de Trackly."
                )
                .setPositiveButton("Listo", null)
                .setNegativeButton("Desconectar") { _, _ ->
                    Trackly.unlink(this)
                    lifecycleScope.launch {
                        withContext(Dispatchers.Default) { Catalog.rebuildWatch() }
                        rowsCache.clear()
                        refresh()
                    }
                    toast("Desconectada de Trackly. Quítala también en Trackly › Ajustes › Zap TV.")
                }
                .show()
            return
        }
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Conectar con Trackly")
            .setMessage("Pidiendo un código…")
            .setNegativeButton("Cancelar", null)
            .show()
        lifecycleScope.launch {
            val code = withContext(Dispatchers.IO) { runCatching { Trackly.startPairing() }.getOrNull() }
            if (code == null) {
                dialog.setMessage("No se pudo pedir un código. Comprueba la conexión a internet e inténtalo de nuevo.")
                return@launch
            }
            val spaced = code.toCharArray().joinToString("  ")
            dialog.setMessage(
                "Escribe este código en Trackly:\n\n        $spaced\n\n" +
                    "En el móvil: Trackly › Ajustes › Zap TV › Conectar.\n\n⌛ Esperando… (caduca en 15 min)"
            )
            val until = System.currentTimeMillis() + 15 * 60 * 1000L
            while (dialog.isShowing && System.currentTimeMillis() < until) {
                delay(3_000)
                val r = withContext(Dispatchers.IO) { runCatching { Trackly.pollPairing(this@MainActivity, code) }.getOrDefault(false) }
                if (r == null) break
                if (r) {
                    dialog.dismiss()
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("✓ Conectada con Trackly")
                        .setMessage(
                            "A partir de ahora, lo que termines de ver aquí llegará a tu bandeja de Trackly " +
                                "y Mi lista será la misma en las dos apps."
                        )
                        .setPositiveButton("Listo", null)
                        .show()
                    syncTrackly(force = true)
                    return@launch
                }
            }
            if (dialog.isShowing) dialog.setMessage("El código ha caducado. Vuelve a abrir Ajustes › Trackly para pedir otro.")
        }
    }

    // ---------- Ver en compañía ----------

    private fun showSofa() {
        val code = Sofa.code
        if (code != null) {
            MaterialAlertDialogBuilder(this)
                .setTitle("🛋 Sesión $code")
                .setMessage(
                    (if (Sofa.peerOnline) "La otra tele está conectada." else "La otra tele no está conectada ahora.") +
                        "\n\nTodo lo que pongáis cualquiera de los dos se abrirá también en la otra tele."
                )
                .setPositiveButton("Seguir") { _, _ -> }
                .setNegativeButton("Salir de la sesión") { _, _ ->
                    Sofa.leave()
                    Toast.makeText(this, "Has salido de ver en compañía", Toast.LENGTH_SHORT).show()
                }
                .show()
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("🛋 Ver en compañía")
            .setItems(arrayOf("Crear sesión\nTe doy un código para la otra tele", "Unirme con un código\nMe lo da la otra tele")) { _, which ->
                if (which == 0) createSofa() else joinSofa()
            }
            .show()
    }

    private fun createSofa() {
        val code = Sofa.create(this)
        val text = "Código:  $code\n\nDáselo a la otra persona (Ajustes → Ver en compañía → Unirme).\n\n" +
            "Cuando se una, elige cualquier película o capítulo y se abrirá también en su tele.\n\n"
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("🛋 Sesión creada")
            .setMessage(text + "⌛ Esperando a que se una…")
            .setPositiveButton("Listo") { _, _ -> }
            .setNegativeButton("Cancelar sesión") { _, _ -> Sofa.leave() }
            .show()
        Sofa.onPeer = { if (dialog.isShowing) dialog.setMessage(text + "✓ La otra tele se ha unido") }
    }

    private fun joinSofa() {
        val input = android.widget.EditText(this).apply {
            hint = "Código (4 letras o números)"
            isSingleLine = true
            filters = arrayOf(android.text.InputFilter.AllCaps(), android.text.InputFilter.LengthFilter(4))
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
        }
        val box = android.widget.FrameLayout(this).apply {
            val pad = (24 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("🛋 Unirme")
            .setView(box)
            .setPositiveButton("Unirme") { _, _ ->
                val wait = MaterialAlertDialogBuilder(this)
                    .setMessage("Buscando la otra tele…")
                    .setCancelable(false)
                    .show()
                Sofa.join(this, input.text.toString()) { error ->
                    wait.dismiss()
                    if (error != null) {
                        Toast.makeText(this, error, Toast.LENGTH_LONG).show()
                    } else {
                        Toast.makeText(
                            this,
                            "🛋 Te has unido a ${Sofa.code}. Lo que ponga la otra tele se abrirá aquí.",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
            .setNegativeButton("Cancelar", null)
            .show()
        input.requestFocus()
    }

    /** Menú del formato de subtítulos: cada opción abre su lista y vuelve aquí. */
    private fun showSubStyle() {
        val items = SubStyle.ALL.map { "${it.title}\n${SubStyle.label(this, it)}" }.toTypedArray()
        MaterialAlertDialogBuilder(this)
            .setTitle("Formato de subtítulos")
            .setItems(items) { _, which ->
                val o = SubStyle.ALL[which]
                MaterialAlertDialogBuilder(this)
                    .setTitle(o.title)
                    .setSingleChoiceItems(o.values.toTypedArray(), SubStyle.get(this, o)) { d, v ->
                        SubStyle.set(this, o, v)
                        d.dismiss()
                        showSubStyle()
                    }
                    .setNegativeButton("Atrás") { _, _ -> showSubStyle() }
                    .show()
            }
            .setPositiveButton("Listo", null)
            .show()
    }

    private fun pickLanguage(audio: Boolean) {
        val none = if (audio) "El del dispositivo" else "Desactivados"
        val codes = listOf("") + Languages.options.map { it.first }
        val names = listOf(none) + Languages.options.map { it.second }
        val current = if (audio) Languages.audio(this) else Languages.subs(this)
        MaterialAlertDialogBuilder(this)
            .setTitle(if (audio) "Audio por defecto" else "Subtítulos por defecto")
            .setSingleChoiceItems(names.toTypedArray(), codes.indexOf(current).coerceAtLeast(0)) { d, which ->
                if (audio) Languages.setAudio(this, codes[which]) else Languages.setSubs(this, codes[which])
                toast((if (audio) "Audio: " else "Subtítulos: ") + names[which])
                d.dismiss()
            }
            .show()
    }

    // ---------- Actualizaciones ----------

    private fun checkUpdate(manual: Boolean) {
        lifecycleScope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Updater.latest() }.getOrNull() }
            prefs.edit { putLong("update_check", System.currentTimeMillis()) }
            val current = runCatching { Updater.currentBuild(this@MainActivity) }.getOrDefault(Long.MAX_VALUE)
            when {
                r == null -> if (manual) toast("No se pudo comprobar si hay actualizaciones")
                r.build <= current -> if (manual) toast("Ya tienes la última versión")
                !manual && prefs.getLong("update_offered", 0) == r.build -> Unit
                else -> {
                    prefs.edit { putLong("update_offered", r.build) }
                    val mb = if (r.size > 0) " · %.1f MB".format(r.size / 1_048_576.0) else ""
                    MaterialAlertDialogBuilder(this@MainActivity)
                        .setTitle("Nueva versión disponible")
                        .setMessage("Hay una actualización de Zap (versión ${r.build}$mb).")
                        .setPositiveButton("Actualizar") { _, _ -> startUpdate(r) }
                        .setNegativeButton("Ahora no", null)
                        .show()
                        .getButton(AlertDialog.BUTTON_POSITIVE)?.requestFocus()
                }
            }
        }
    }

    private fun startUpdate(r: Updater.Release) {
        if (!Updater.canInstall(this)) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Permitir actualizaciones")
                .setMessage(
                    "Para instalar la nueva versión, Zap necesita permiso para instalar apps.\n\n" +
                        "Actívalo en la pantalla que se abrirá y vuelve a pulsar Actualizar."
                )
                .setPositiveButton("Abrir ajustes") { _, _ ->
                    if (!Updater.openInstallPermission(this)) {
                        MaterialAlertDialogBuilder(this)
                            .setTitle("Permitir actualizaciones")
                            .setMessage(
                                "En Fire TV: Ajustes → Mi Fire TV → Opciones para desarrolladores → " +
                                    "Instalar aplicaciones desconocidas → activa Zap."
                            )
                            .setPositiveButton("Entendido", null)
                            .show()
                    }
                }
                .setNegativeButton("Cancelar", null)
                .show()
            return
        }

        val view = LayoutInflater.from(this).inflate(R.layout.dialog_progress, null)
        val bar = view.findViewById<LinearProgressIndicator>(R.id.bar)
        val text = view.findViewById<TextView>(R.id.text)
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Descargando actualización")
            .setView(view)
            .setCancelable(false)
            .show()

        lifecycleScope.launch {
            try {
                val file = withContext(Dispatchers.IO) {
                    Updater.download(this@MainActivity, r) { p ->
                        runOnUiThread {
                            bar.setProgressCompat(p, true)
                            text.text = "$p %"
                        }
                    }
                }
                dialog.dismiss()
                Updater.install(this@MainActivity, file)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                dialog.dismiss()
                toast("No se pudo descargar: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun showPlexMenu() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Plex")
            .setItems(arrayOf("Estado de la conexión", "Recargar biblioteca", "Cerrar sesión")) { _, which ->
                when (which) {
                    0 -> MaterialAlertDialogBuilder(this)
                        .setTitle("Estado de Plex")
                        .setMessage(Plex.status)
                        .setPositiveButton("Recargar") { _, _ -> refreshPlex() }
                        .setNegativeButton("Cerrar", null)
                        .show()
                    1 -> refreshPlex()
                    else -> {
                        Plex.logout(this)
                        Catalog.plex = PlexData.EMPTY
                        rebuild()
                    }
                }
            }
            .show()
    }

    private fun plexLogin() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_plex, null)
        val code = view.findViewById<TextView>(R.id.code)
        view.findViewById<ImageView>(R.id.qr).setImageBitmap(Qr.bitmap("https://plex.tv/link"))

        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Conectar con Plex")
            .setView(view)
            .setNegativeButton("Cancelar", null)
            .show()

        val job = lifecycleScope.launch {
            try {
                val pin = withContext(Dispatchers.IO) { Plex.createPin() }
                code.text = pin.code
                val deadline = System.currentTimeMillis() + 15 * 60_000
                while (System.currentTimeMillis() < deadline) {
                    delay(2_000)
                    val tok = withContext(Dispatchers.IO) { runCatching { Plex.checkPin(pin.id) }.getOrNull() }
                    if (tok != null) {
                        Plex.token = tok
                        withContext(Dispatchers.IO) { Plex.user = Plex.fetchUser() }
                        toast("Conectado a Plex")
                        refreshPlex()
                        dialog.dismiss()
                        return@launch
                    }
                }
                dialog.dismiss()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("No se pudo conectar con Plex: ${e.message ?: e.javaClass.simpleName}")
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener { job.cancel() }
    }

    private fun showAddDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add, null)
        val input = view.findViewById<EditText>(R.id.url)
        val qr = view.findViewById<ImageView>(R.id.qr)
        val qrHint = view.findViewById<TextView>(R.id.qrHint)
        val qrAddr = view.findViewById<TextView>(R.id.qrAddr)

        // Enlace copiado en el portapapeles, o el último usado
        val clip = runCatching {
            (getSystemService(CLIPBOARD_SERVICE) as ClipboardManager)
                .primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        }.getOrNull()?.let { URL_RE.find(it)?.value }
        (clip ?: prefs.getString(KEY_SRC, null)?.takeIf { it.startsWith("http") })
            ?.let { input.setText(it) }

        var dialog: AlertDialog? = null
        val server = LanServer { payload ->
            runOnUiThread {
                dialog?.dismiss()
                receive(payload)
            }
        }
        val ip = LanServer.localIp()
        if (ip != null && server.start()) {
            val address = "http://$ip:${server.port}"
            qr.setImageBitmap(Qr.bitmap(address))
            qrAddr.text = address
        } else {
            qr.isVisible = false
            qrHint.isVisible = false
            qrAddr.isVisible = false
        }

        dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Lista IPTV")
            .setView(view)
            .setPositiveButton("Cargar") { _, _ ->
                val url = input.text.toString().trim()
                if (url.isNotEmpty()) setSource(url)
            }
            .setNeutralButton("Archivo") { _, _ -> pickFile.launch(arrayOf("*/*")) }
            .setNegativeButton("Cancelar", null)
            .setOnDismissListener { server.stop() }
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    companion object {
        private const val KEY_SRC = "src"
        private const val FAV = "\u0000favoritos"
        private const val STALE = 12 * 60 * 60 * 1000L
        private val URL_RE = Regex("""https?://\S+""")
    }
}

/**
 * Lista de filas: al cambiar de fila con el mando, la fila enfocada se coloca siempre arriba
 * con un desplazamiento suave, tanto al bajar como al subir (antes al subir solo se movía a veces).
 */
class RowsLayoutManager(ctx: android.content.Context) : LinearLayoutManager(ctx) {
    override fun requestChildRectangleOnScreen(
        parent: RecyclerView,
        child: android.view.View,
        rect: android.graphics.Rect,
        immediate: Boolean,
        focusedChildVisible: Boolean,
    ): Boolean {
        val dy = child.top - parent.paddingTop
        if (dy == 0) return false
        if (immediate) parent.scrollBy(0, dy) else parent.smoothScrollBy(0, dy)
        return true
    }
}
