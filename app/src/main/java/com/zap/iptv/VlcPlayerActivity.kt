package com.zap.iptv

import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout
import kotlin.math.abs

/**
 * Reproductor alternativo (VLC) para formatos que el principal no abre: AVI/DivX/XviD,
 * H.264 de 10 bits, etc. Decodifica en el propio dispositivo, sin pedir nada al servidor:
 * se ve el archivo original.
 *
 * Mando: ← → avanzan/retroceden (cada vez más), OK pausa, ↓ audio y subtítulos, ↑ información.
 */
class VlcPlayerActivity : AppCompatActivity() {

    private lateinit var libVlc: LibVLC
    private lateinit var mp: MediaPlayer
    private lateinit var label: TextView
    private lateinit var loading: View
    private lateinit var bar: View
    private val handler = Handler(Looper.getMainLooper())
    private val hideLabel = Runnable { label.animate().alpha(0f).setDuration(300).start() }
    private val hideBar = Runnable { if (mp.isPlaying) bar.isVisible = false }
    private val resume by lazy { getSharedPreferences("resume", MODE_PRIVATE) }

    private var item: PlayItem? = null
    private var startAt = 0L
    private var started = false
    private var tracksApplied = false
    private var scrobbled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val it = Playback.item
        if (it == null) {
            finish()
            return
        }
        item = it
        liveIndex = intent.getIntExtra(EXTRA_LIVE_INDEX, -1)
        liveNeedsResolve = intent.getBooleanExtra(EXTRA_LIVE_RESOLVE, false)
        startAt = if (live) 0L else Sofa.pendingStart?.also { Sofa.pendingStart = null }
            ?: intent.getLongExtra(EXTRA_START, -1L).takeIf { s -> s >= 0 }
            ?: if (it.fromStart) 0L else it.resumeKey?.let { k -> resume.getLong(k, 0L) } ?: 0L

        setContentView(R.layout.activity_vlc)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        label = findViewById(R.id.label)
        loading = findViewById(R.id.loading)
        bar = findViewById(R.id.bar)
        findViewById<TextView>(R.id.barTitle).text = it.title

        val options = arrayListOf(
            "--network-caching=5000",
            "--file-caching=5000",
            // Si el servidor corta la conexión, VLC la vuelve a abrir en vez de quedarse parado
            "--http-reconnect",
            // Ante un fotograma dañado, saltarlo en lugar de congelar la imagen
            "--avcodec-skip-frame=0",
            "--avcodec-hurry-up",
            // AVI con índice roto: VLC lo rehace en vez de quedarse parado en esos puntos
            "--avi-index=3",
            "--audio-time-stretch",
            "--sub-text-scale=${(SubStyle.get(this, SubStyle.SIZE).let { s -> listOf(80, 100, 125, 150)[s] })}",
        )
        libVlc = LibVLC(this, options)
        mp = MediaPlayer(libVlc)
        mp.attachViews(findViewById<VLCVideoLayout>(R.id.video), null, true, false)

        // Vídeos antiguos (DivX/XviD/MPEG-4 de AVI…): el chip del Firestick se atasca con ellos
        // en ciertos fotogramas, siempre en el mismo sitio. Son de baja resolución, así que
        // se decodifican por software, que va sobrado y no se para.
        hardware = !OLD_CODECS.containsMatchIn(it.techNote.orEmpty().lowercase())
        openMedia(it, hardware)

        mp.setEventListener { ev ->
            when (ev.type) {
                MediaPlayer.Event.Playing -> {
                    loading.isVisible = false
                    if (!started) {
                        started = true
                        if (startAt > 0) mp.setTime(startAt)
                        showLabel(it.title)
                    }
                }
                MediaPlayer.Event.Buffering -> loading.isVisible = ev.buffering < 100f
                MediaPlayer.Event.ESAdded -> if (!tracksApplied) handler.postDelayed({ applyLanguages() }, 800)
                MediaPlayer.Event.EndReached -> {
                    if (live) {
                        // Un directo no "termina": se ha cortado, volver a conectar
                        handler.postDelayed({ if (!isFinishing) switchChannel(0) }, 1_000)
                    } else {
                        savePosition(finished = true)
                        finish()
                    }
                }
                MediaPlayer.Event.EncounteredError -> {
                    loading.isVisible = false
                    val what = if (live) "este canal" else "este archivo"
                    showLabel("No se puede reproducir $what ni con el reproductor alternativo · comprobando…", sticky = true)
                    // Averiguar por qué, para no adivinar
                    val url = item?.url?.let { u -> Plex.fixUrl(u) ?: u }
                    if (url != null && url.startsWith("http")) lifecycleScope.launch {
                        val why = withContext(Dispatchers.IO) { Http.probe(url) }
                        if (!isFinishing) showLabel("No se puede reproducir $what · $why", sticky = true)
                    }
                }
            }
        }
        mp.play()
        handler.postDelayed(freezeWatch, 2_000)
        setupSofa()
        val s = it.introStart
        val e = it.introEnd
        if (s != null && e != null && e > s) {
            intro = IntroSkip(this, findViewById(android.R.id.content), s, e, { mp.time }) { to ->
                mp.setTime(to)
                sofa?.userSeeked(to)
            }
        }
    }

    private var hardware = true

    // ---------- TV en directo (cuando el reproductor normal no puede con los canales) ----------

    private var liveIndex = -1
    /** El reproductor normal tuvo que resolver la dirección para conectar en esta tele. */
    private var liveNeedsResolve = false
    private val live get() = liveIndex >= 0

    /** Cambiar de canal: +1 / -1 (0 = volver a conectar el mismo). */
    private fun switchChannel(step: Int) {
        val list = Playback.live
        if (list.isEmpty()) return
        liveIndex = ((liveIndex + step) % list.size + list.size) % list.size
        val ch = list[liveIndex]
        showLabel("${liveIndex + 1}  ${ch.name}")
        findViewById<TextView>(R.id.barTitle).text = ch.name
        val want = liveIndex
        lifecycleScope.launch {
            // Igual que el reproductor normal: la dirección de la lista tal cual, salvo que
            // esta tele necesitara la dirección resuelta por la app para conectar
            val url = if (liveNeedsResolve) withContext(Dispatchers.IO) { Http.resolve(ch.url) } else ch.url
            if (want != liveIndex || isFinishing) return@launch
            val it = PlayItem(ch.name, url)
            item = it
            Playback.item = it
            started = false
            tracksApplied = false
            mp.stop()
            openMedia(it, hardware)
            mp.play()
        }
    }
    private var sofa: SofaController? = null

    private fun setupSofa() {
        if (!Sofa.active || sofa != null) return
        sofa = SofaController(this, findViewById(android.R.id.content), object : SofaPlayer {
            override fun position() = mp.time
            override fun isPlaying() = mp.isPlaying
            override fun isBuffering() = loading.isVisible
            override fun play() = mp.play()
            override fun pause() = mp.pause()
            override fun seek(ms: Long) {
                mp.setTime(ms.coerceAtLeast(0))
            }
            override fun setRate(rate: Float) {
                mp.rate = rate
            }
        })
    }
    private var intro: IntroSkip? = null
    private var cache: LocalCache? = null
    private var localUrl: String? = null
    private var cacheNote: String? = null

    /**
     * Archivos antiguos (AVI…): se descargan en segundo plano al aparato y se reproducen
     * desde ahí, para que los saltos internos del archivo no dependan de internet.
     */
    private fun sourceUri(it: PlayItem): Uri {
        val remote = Plex.fixUrl(it.url) ?: it.url
        if (live) return Uri.parse(remote) // un directo no se descarga
        localUrl?.let { return Uri.parse(it) }
        // Siempre que se pueda: el archivo se baja al aparato mientras se ve
        // (si no cabe, LocalCache lo detecta y lo sirve directo de internet)
        val free = cacheDir.usableSpace / 1_048_576
        cacheNote = when {
            !remote.startsWith("http") -> "directa (no es un enlace web)"
            ".m3u8" in remote -> "directa (emisión por partes)"
            free < 400 -> "directa (solo quedan $free MB libres en el aparato)"
            else -> null
        }
        if (cacheNote == null) {
            try {
                val c = LocalCache(remote, java.io.File(cacheDir, "playing.bin"))
                localUrl = c.start()
                cache = c
            } catch (e: Exception) {
                cacheNote = "directa (error: ${e.message ?: e.javaClass.simpleName})"
            }
        }
        return Uri.parse(localUrl ?: remote)
    }

    private fun openMedia(it: PlayItem, hw: Boolean) {
        val media = Media(libVlc, sourceUri(it))
        media.setHWDecoderEnabled(hw, false)
        media.addOption(":http-user-agent=${Http.UA}")
        media.addOption(":http-reconnect")
        // AVI/DivX: se leen con el lector de FFmpeg (el mismo motor que usa la app de Plex),
        // que aguanta mejor los archivos viejos con el índice o el intercalado mal hechos
        if (OLD_CODECS.containsMatchIn(it.techNote.orEmpty().lowercase())) media.addOption(":demux=avformat,any")
        mp.setMedia(media)
        media.release()
        for (s in it.subtitles) mp.addSlave(IMedia.Slave.Type.Subtitle, Uri.parse(s.url), false)
    }

    // ---------- Vídeo congelado: probar sin el chip de vídeo y, si sigue, saltar el trozo dañado ----------

    private var lastTime = -1L
    private var frozenSecs = 0

    private val freezeWatch = object : Runnable {
        override fun run() {
            handler.postDelayed(this, 1_000)
            if (live || !::mp.isInitialized || !started || !mp.isPlaying || loading.isVisible || seekOffset != 0L) {
                frozenSecs = 0
                lastTime = -1L
                return
            }
            val t = mp.time
            // Imagen congelada con el sonido siguiendo: el tiempo avanza pero no se pinta ningún fotograma nuevo
            val shown = framesShown()
            videoStuckSecs = if (shown != null && shown == lastShown && t != lastTime && hasVideo()) videoStuckSecs + 1 else 0
            if (shown != null) lastShown = shown
            if (videoStuckSecs >= 3) {
                videoStuckSecs = 0
                reopen(t, if (hardware) "La imagen se ha congelado · reproduciendo en modo compatible…" else "La imagen se ha congelado · recuperándola…")
                return
            }
            frozenSecs = if (t == lastTime) frozenSecs + 1 else 0
            lastTime = t
            if (frozenSecs < 4) return
            frozenSecs = 0
            if (hardware) {
                reopen(t + 500, "Se ha atascado · reproduciendo en modo compatible…")
            } else if (cache?.done == false) {
                // Aún descargando: es la conexión, no el archivo; se espera sin saltar nada
                showLabel("Cargando…")
            } else {
                // Trozo dañado del archivo: se salta un poco
                showLabel("Saltando una parte dañada del archivo…")
                mp.setTime(t + 3_000)
            }
        }
    }

    private var videoStuckSecs = 0
    private var lastShown = -1
    private var reopens = 0

    /** Fotogramas pintados hasta ahora (null si VLC no lo dice). */
    private fun framesShown(): Int? {
        val m = mp.media ?: return null
        return try { m.stats?.displayedPictures } finally { m.release() }
    }

    private fun framesLost(): Int? {
        val m = mp.media ?: return null
        return try { m.stats?.lostPictures } finally { m.release() }
    }

    private fun hasVideo() = (mp.videoTracksCount) > 0

    /**
     * Vuelve a abrir el vídeo en [at]. La primera vez deja de usar el chip de vídeo del aparato
     * (que es el que se cuelga), luego solo reabre; como mucho unas pocas veces.
     */
    private fun reopen(at: Long, message: String) {
        val it = item ?: return
        if (reopens >= 4) return
        reopens++
        hardware = false
        showLabel(message)
        startAt = at.coerceAtLeast(0)
        started = false
        tracksApplied = false
        lastShown = -1
        mp.stop()
        openMedia(it, false)
        mp.play()
    }

    // ---------- Idiomas por defecto (por el nombre de la pista) ----------

    private fun applyLanguages() {
        if (tracksApplied) return
        tracksApplied = true
        val key = item?.resumeKey
        val audio = SeriesTracks.audio(this, key)?.lang ?: Languages.audioOrDevice(this)
        // Entre varias del mismo idioma, la mejor: castellano antes que latino (o al revés si elegiste latino)
        mp.audioTracks?.filter { it.id >= 0 && matches(it.name, audio) }
            ?.minByOrNull { Languages.penalty(androidx.media3.common.Format.Builder().setLabel(it.name).build(), audio, audio = true) }
            ?.let { mp.setAudioTrack(it.id) }
        val saved = SeriesTracks.subs(this, key)
        val subs = if (saved?.off == true) "" else saved?.lang ?: Languages.subs(this)
        val spu = mp.spuTracks?.filter { it.id >= 0 }.orEmpty()
        if (subs.isEmpty()) {
            mp.setSpuTrack(-1)
        } else {
            fun forced(n: String?) = n.orEmpty().let { it.contains("forz", true) || it.contains("forced", true) }
            val wantForced = saved?.forced == true
            spu.filter { matches(it.name, subs) }
                .minByOrNull { if (forced(it.name) == wantForced) 0 else 1 }
                ?.let { mp.setSpuTrack(it.id) }
        }
    }

    private fun matches(name: String?, code: String): Boolean {
        val f = androidx.media3.common.Format.Builder().setLabel(name).build()
        return Languages.matches(f, code)
    }

    // ---------- Mando ----------

    private val swallowed = HashSet<Int>()

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP && swallowed.remove(code)) return true
        if (intro?.handleKey(event) == true) {
            swallowed += code
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (sofa?.handleKey(event) == true) {
            swallowed += code
            return true
        }
        if (live) {
            when (code) {
                // Igual que en el reproductor normal: ↓ siguiente canal, ↑ anterior
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_UP -> { switchChannel(+1); swallowed += code; return true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_DOWN -> { switchChannel(-1); swallowed += code; return true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> { swallowed += code; return true }
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                    showLabel("${liveIndex + 1}  ${item?.title.orEmpty()}")
                    swallowed += code
                    return true
                }
                KeyEvent.KEYCODE_MENU -> { showTracksMenu(); swallowed += code; return true }
            }
        }
        val handled = when (code) {
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekStep(+1); true }
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { seekStep(-1); true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                if (event.repeatCount == 0) togglePause()
                true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (event.repeatCount == 0) showTracksMenu()
                true
            }
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (event.repeatCount == 0) showLabel(techInfo(), sticky = false, long = true)
                true
            }
            KeyEvent.KEYCODE_BACK -> {
                if (bar.isVisible) {
                    if (event.repeatCount == 0) {
                        bar.isVisible = false
                        if (!mp.isPlaying) {
                            if (sofa?.ready == true) sofa?.userPlayRequested() else mp.play()
                        }
                    }
                    true
                } else {
                    false
                }
            }
            else -> false
        }
        if (handled) {
            swallowed += code
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun togglePause() {
        commitSeek()
        val s = sofa
        if (s != null && s.ready) {
            if (mp.isPlaying) {
                mp.pause()
                showBar(stay = true)
                s.userPaused()
            } else {
                bar.isVisible = false
                s.userPlayRequested()
            }
            return
        }
        if (mp.isPlaying) {
            mp.pause()
            showBar(stay = true)
        } else {
            mp.play()
            showBar(stay = false)
        }
    }

    private fun showBar(stay: Boolean) {
        val len = mp.length
        val pos = mp.time
        findViewById<ProgressBar>(R.id.barProgress).progress = if (len > 0) (pos * 1000 / len).toInt() else 0
        findViewById<TextView>(R.id.barTime).text =
            "${clock(pos)} / ${clock(len)}" + if (!mp.isPlaying) "   ·   Pausa (OK para seguir · ↓ audio y subtítulos)" else ""
        bar.isVisible = true
        handler.removeCallbacks(hideBar)
        if (!stay) handler.postDelayed(hideBar, 3_000)
    }

    private fun showTracksMenu() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Audio y subtítulos")
            .setItems(arrayOf("Audio", "Subtítulos")) { _, which ->
                if (which == 0) pickTrack(audio = true) else pickTrack(audio = false)
            }
            .show()
    }

    private fun pickTrack(audio: Boolean) {
        val tracks = (if (audio) mp.audioTracks else mp.spuTracks)?.toList().orEmpty()
        if (tracks.isEmpty()) {
            showLabel(if (audio) "No hay otras pistas de audio" else "Este vídeo no tiene subtítulos")
            return
        }
        val current = if (audio) mp.audioTrack else mp.spuTrack
        val names = tracks.map { if (it.id < 0) "Desactivados" else it.name }
        MaterialAlertDialogBuilder(this)
            .setTitle(if (audio) "Audio" else "Subtítulos")
            .setSingleChoiceItems(names.toTypedArray(), tracks.indexOfFirst { it.id == current }) { d, which ->
                if (audio) mp.setAudioTrack(tracks[which].id) else mp.setSpuTrack(tracks[which].id)
                // En una serie se recuerda para el resto de capítulos
                SeriesTracks.pickOfName(tracks[which].name, tracks[which].id)?.let {
                    SeriesTracks.save(this, item?.resumeKey, audio, it)
                }
                d.dismiss()
            }
            .setNegativeButton("Cerrar", null)
            .show()
    }

    // ---------- Avanzar / retroceder (igual que el reproductor principal) ----------

    private var seekDir = 0
    private var seekCount = 0
    private var seekOffset = 0L
    private val seekCommit = Runnable { commitSeek() }
    /** Barra de tiempo abajo mientras avanzas o retrocedes. */
    private val seekBar by lazy { SeekOverlay(this) }

    private fun seekStep(dir: Int) {
        if (dir != seekDir && seekOffset != 0L) commitSeek()
        seekDir = dir
        seekCount++
        val step = when {
            seekCount <= 3 -> 30_000L
            seekCount <= 6 -> 60_000L
            seekCount <= 9 -> 120_000L
            else -> 300_000L
        }
        seekOffset += dir * step
        val sign = if (seekOffset >= 0) "⏩  +" else "⏪  −"
        showLabel("$sign${clock(abs(seekOffset))}   →   ${clock(seekTarget())}")
        seekBar.show(mp.time, seekTarget(), mp.length)
        handler.removeCallbacks(seekCommit)
        handler.postDelayed(seekCommit, 700)
    }

    private fun seekTarget(): Long {
        val len = mp.length
        var t = (mp.time + seekOffset).coerceAtLeast(0L)
        if (len > 0) t = t.coerceAtMost(len - 1_000L)
        return t
    }

    private fun commitSeek() {
        handler.removeCallbacks(seekCommit)
        if (seekOffset != 0L) {
            val t = seekTarget()
            mp.setTime(t)
            seekBar.show(t, t, mp.length, keepMs = 2_000)
            sofa?.userSeeked(t)
        }
        seekOffset = 0L
        seekCount = 0
        seekDir = 0
    }

    // ---------- Progreso (en Zap y en tu cuenta de Plex) ----------

    private val reporter = object : Runnable {
        override fun run() {
            reportPlex(stopped = false)
            handler.postDelayed(this, 15_000)
        }
    }

    private fun savePosition(finished: Boolean = false) {
        val it = item ?: return
        val key = it.resumeKey ?: return
        val len = mp.length
        val pos = if (finished) len else mp.time
        if (len <= 0) return
        Progress.save(this, key, pos, len, it.creditsAt)
    }

    private fun reportPlex(stopped: Boolean) {
        val it = item ?: return
        val server = it.plexServer ?: return
        val key = it.plexKey ?: return
        val len = mp.length.takeIf { l -> l > 0 } ?: return
        val pos = mp.time
        val state = when {
            stopped -> "stopped"
            mp.isPlaying -> "playing"
            else -> "paused"
        }
        val finished = !scrobbled && pos > len * 0.9
        if (finished) scrobbled = true
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { Plex.timeline(server, key, state, pos, len) }
            if (finished) runCatching { Plex.scrobble(server, key) }
        }
    }

    // ---------- Etiquetas ----------

    private fun techInfo(): String = listOfNotNull(
        "Reproductor alternativo (VLC)",
        item?.techNote,
        "${clock(mp.time)} / ${clock(mp.length)}",
        "Lectura: " + (cache?.status() ?: cacheNote ?: "directa"),
        framesShown()?.let { "Fotogramas: $it mostrados · ${framesLost() ?: 0} perdidos" + if (reopens > 0) " · recuperado $reopens ${if (reopens == 1) "vez" else "veces"}" else "" },
        Plex.lastRemuxNote?.let { "Plex: $it" },
        "Origen: " + (if (item?.plexServer != null) "Plex" else "IPTV") + " · decodificación " + (if (hardware) "por chip" else "por software") +
            (if (OLD_CODECS.containsMatchIn(item?.techNote.orEmpty().lowercase())) " · lector FFmpeg" else ""),
        mp.audioTracks?.firstOrNull { it.id == mp.audioTrack }?.let { "Audio: ${it.name}" },
        mp.spuTracks?.firstOrNull { it.id == mp.spuTrack && it.id >= 0 }?.let { "Subtítulos: ${it.name}" },
    ).joinToString("\n")

    private fun clock(ms: Long): String {
        val total = ms.coerceAtLeast(0) / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val sec = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun showLabel(text: String, sticky: Boolean = false, long: Boolean = false) {
        label.text = text
        label.animate().cancel()
        label.alpha = 1f
        handler.removeCallbacks(hideLabel)
        if (!sticky) handler.postDelayed(hideLabel, if (long) 6_000 else 2_500)
    }

    // ---------- Ciclo de vida ----------

    override fun onStart() {
        super.onStart()
        if (::mp.isInitialized && started) mp.play()
        if (item?.plexKey != null) {
            handler.removeCallbacks(reporter)
            handler.postDelayed(reporter, 10_000)
        }
    }

    override fun onPause() {
        super.onPause()
        // Antes de que la ficha se actualice al volver (para que salga el ✓ al momento)
        if (::mp.isInitialized && started) savePosition()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(reporter)
        if (::mp.isInitialized) {
            savePosition()
            reportPlex(stopped = true)
            mp.pause()
        }
    }

    override fun onDestroy() {
        sofa?.release()
        handler.removeCallbacksAndMessages(null)
        handler.removeCallbacks(freezeWatch)
        intro?.release()
        cache?.close()
        cache = null
        if (::mp.isInitialized) {
            mp.stop()
            mp.detachViews()
            mp.release()
            libVlc.release()
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_START = "start"
        const val EXTRA_LIVE_INDEX = "live_index"
        const val EXTRA_LIVE_RESOLVE = "live_resolve"
        private val OLD_CODECS = Regex("avi|mpeg4|msmpeg|divx|xvid|wmv|vc1|mpeg2|h263")
    }
}
