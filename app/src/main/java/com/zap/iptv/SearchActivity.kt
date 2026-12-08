package com.zap.iptv

import android.content.Intent
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Buscar: teclado propio a la izquierda (no tapa nada) y a la derecha las últimas búsquedas,
 * las tendencias o los resultados, que se actualizan con cada letra.
 */
class SearchActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("zap", MODE_PRIVATE) }
    private lateinit var input: TextView
    private var text = ""
    private lateinit var home: View
    private lateinit var results: RecyclerView
    private lateinit var resultsBox: View
    private lateinit var people: RecyclerView
    private var peopleJob: Job? = null
    private lateinit var msg: TextView
    private var typing: Job? = null

    private val recentAdapter = ChipAdapter(noSelection = true) { pos -> recents().getOrNull(pos)?.let { setQuery(it) } }
    private val resultAdapter = PosterAdapter({ spans() }) { item -> open(item) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Plex.init(this)
        setContentView(R.layout.activity_search)
        input = findViewById(R.id.query)
        home = findViewById(R.id.home)
        results = findViewById(R.id.results)
        resultsBox = findViewById(R.id.resultsBox)
        people = findViewById<RecyclerView>(R.id.people).apply {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            isFocusable = false
        }
        msg = findViewById(R.id.msg)

        findViewById<RecyclerView>(R.id.recent).apply {
            layoutManager = LinearLayoutManager(context, RecyclerView.HORIZONTAL, false)
            adapter = recentAdapter
            isFocusable = false
        }
        results.layoutManager = GridLayoutManager(this, spans())
        results.adapter = resultAdapter
        results.isFocusable = false
        resultAdapter.showKind = true

        buildKeyboard()

        // Atrás: primero borra lo escrito; luego vuelve
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (text.isNotEmpty()) {
                    setQuery("")
                    firstKey?.requestFocus()
                } else {
                    finish()
                }
            }
        })

        showRecents()
        loadTrending()
        firstKey?.requestFocus()
    }

    // ---------- Teclado en pantalla ----------

    private var firstKey: View? = null

    private val voiceLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        val said = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()
        if (!said.isNullOrBlank()) setQuery(said.trim())
    }

    private fun voiceIntent() = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        .putExtra(RecognizerIntent.EXTRA_LANGUAGE, "es-ES")
        .putExtra(RecognizerIntent.EXTRA_PROMPT, "Di qué quieres ver")

    /** ¿Hay reconocimiento de voz en este aparato? (en Firestick normalmente no: la voz es de Alexa) */
    private val voiceAvailable by lazy { packageManager.queryIntentActivities(voiceIntent(), 0).isNotEmpty() }

    private fun startVoice() {
        if (!voiceAvailable) {
            android.widget.Toast.makeText(this, "Este aparato no permite dictar a las apps", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        runCatching { voiceLauncher.launch(voiceIntent()) }
    }

    private fun buildKeyboard() {
        val box = findViewById<LinearLayout>(R.id.keys)
        val rows = listOf("ABCDEF", "GHIJKL", "MNÑOPQ", "RSTUVW", "XYZ123", "456789")
        for (row in rows) box.addView(keyRow(row.map { c -> Key(c.toString(), 1) { type(c.toString()) } }))
        box.addView(keyRow(listOf(
            Key("0", 1) { type("0") },
            Key("␣ Espacio", 3) { type(" ") },
            Key("⌫", 2) { if (text.isNotEmpty()) setQuery(text.dropLast(1)) },
        )))
        box.addView(keyRow(buildList {
            add(Key("Borrar todo", 3) { setQuery("") })
            if (voiceAvailable) add(Key("🎤 Voz", 3) { startVoice() })
            else add(Key("Ver resultados ▶", 3) { goToResults() })
        }))
    }

    private class Key(val label: String, val span: Int, val action: () -> Unit)

    private fun keyRow(keys: List<Key>): LinearLayout {
        val d = resources.displayMetrics.density
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for (k in keys) {
            val v = TextView(this).apply {
                text = k.label
                gravity = Gravity.CENTER
                textSize = if (k.label.length == 1) 18f else 14f
                setTextColor(ContextCompat.getColorStateList(context, R.drawable.chip_text))
                background = ContextCompat.getDrawable(context, R.drawable.bg_chip)
                isFocusable = true
                isClickable = true
                setOnClickListener { k.action() }
            }
            row.addView(v, LinearLayout.LayoutParams(0, (44 * d).toInt(), k.span.toFloat()).apply {
                val m = (3 * d).toInt()
                setMargins(m, m, m, m)
            })
            if (firstKey == null) firstKey = v
        }
        return row
    }

    private fun type(s: String) = setQuery(text + s)

    private fun goToResults() {
        val target = if (resultsBox.isVisible) results.getChildAt(0) ?: people.getChildAt(0) else null
        target?.requestFocus()
    }

    /** Teclado físico (móvil, teclado bluetooth) y botón de búsqueda/micro del mando. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_SEARCH, KeyEvent.KEYCODE_VOICE_ASSIST -> {
                    startVoice()
                    return true
                }
                KeyEvent.KEYCODE_DEL -> {
                    if (text.isNotEmpty()) setQuery(text.dropLast(1))
                    return true
                }
            }
            val c = event.unicodeChar
            if (c > 0 && (Character.isLetterOrDigit(c) || c == ' '.code)) {
                type(String(Character.toChars(c)).uppercase())
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun spans(): Int {
        // El teclado ocupa 312 dp a la izquierda
        val dp = resources.displayMetrics.widthPixels / resources.displayMetrics.density - 312f
        // Carátulas más pequeñas para que quepan más resultados
        return (dp / 96f).toInt().coerceIn(3, 10)
    }

    // ---------- Búsquedas recientes (las 5 últimas) ----------

    private fun recents(): List<String> =
        prefs.getString("recent_searches", "").orEmpty().split('\u0001').filter { it.isNotBlank() }

    private fun remember(q: String) {
        val t = q.trim()
        if (t.length < 2) return
        val list = (listOf(t) + recents().filterNot { it.equals(t, ignoreCase = true) }).take(5)
        prefs.edit().putString("recent_searches", list.joinToString("\u0001")).apply()
        showRecents()
    }

    private fun showRecents() {
        val list = recents()
        recentAdapter.submit(list, select = -1)
        findViewById<View>(R.id.recentTitle).isVisible = list.isNotEmpty()
        findViewById<View>(R.id.recent).isVisible = list.isNotEmpty()
    }

    private fun setQuery(q: String) {
        text = q
        input.text = q
        typing?.cancel()
        typing = lifecycleScope.launch {
            delay(250)
            search(q.trim())
        }
    }

    // ---------- Tendencias ----------

    private fun loadTrending() {
        val view = findViewById<RecyclerView>(R.id.trending)
        val title = findViewById<TextView>(R.id.trendTitle)
        val dm = resources.displayMetrics
        val w = ((if (dm.widthPixels / dm.density > 700) 100 else 90) * dm.density).toInt()
        val adapter = PosterAdapter({ 1 }, w) { item -> open(item) }
        adapter.showKind = true
        view.layoutManager = LinearLayoutManager(this, RecyclerView.HORIZONTAL, false)
        view.adapter = adapter
        view.isFocusable = false

        lifecycleScope.launch {
            val items = withContext(Dispatchers.IO) {
                val trend = runCatching { Plex.trending() }.getOrDefault(emptyList())
                val mIdx = Watch.Index(Catalog.movies)
                val sIdx = Watch.Index(Catalog.shows)
                trend.mapNotNull { w -> if (w.type == "show") sIdx.find(w) else mIdx.find(w) }.distinct()
            }
            findViewById<View>(R.id.trendProgress).isVisible = false
            val list = items.ifEmpty {
                // Sin tendencias de Plex: lo mejor valorado y reciente de tu catálogo
                title.text = "Populares en tu catálogo"
                withContext(Dispatchers.Default) {
                    (Catalog.movies + Catalog.shows)
                        .filter { (it.rating ?: 0f) >= 7.5f }
                        .sortedWith(compareByDescending<CatalogItem> { it.year ?: 0 }.thenByDescending { it.rating ?: 0f })
                        .take(30)
                }
            }
            if (list.isNotEmpty()) {
                title.isVisible = true
                view.isVisible = true
                adapter.submit(list)
            }
        }
    }

    // ---------- Resultados ----------

    private fun search(q: String) {
        peopleJob?.cancel()
        if (q.isEmpty()) {
            resultsBox.isVisible = false
            msg.isVisible = false
            home.isVisible = true
            return
        }
        lifecycleScope.launch {
            val res = withContext(Dispatchers.Default) { Search.items(Catalog.movies + Catalog.shows, q).take(60) }
            home.isVisible = false
            resultAdapter.submit(res)
            results.isVisible = res.isNotEmpty()
            findViewById<View>(R.id.resultsTitle).isVisible = res.isNotEmpty()
            resultsBox.isVisible = true
            resultsBox.scrollTo(0, 0)
            showPeople(emptyList())
            msg.text = "No hay resultados para \"$q\""
            msg.isVisible = res.isEmpty()
        }
        // Gente (actores y directores) en Plex: a partir de 3 letras
        if (q.length >= 3 && Plex.loggedIn) {
            peopleJob = lifecycleScope.launch {
                val found = withContext(Dispatchers.IO) { runCatching { Plex.searchPeople(q) }.getOrDefault(emptyList()) }
                showPeople(found.take(20))
                if (found.isNotEmpty()) msg.isVisible = false
            }
        }
    }

    private fun showPeople(list: List<Person>) {
        people.adapter = CastAdapter(list) { p ->
            remember(text)
            Playback.person = p
            startActivity(Intent(this, PersonActivity::class.java))
        }
        people.isVisible = list.isNotEmpty()
        findViewById<View>(R.id.peopleTitle).isVisible = list.isNotEmpty()
    }

    private fun open(item: CatalogItem) {
        remember(text)
        Playback.selected = item
        startActivity(Intent(this, DetailActivity::class.java))
    }
}
