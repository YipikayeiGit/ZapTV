package com.zap.iptv

import android.content.Intent
import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import kotlin.math.abs

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var player: ExoPlayer
    private lateinit var playerView: PlayerView
    private lateinit var label: TextView

    private val handler = Handler(Looper.getMainLooper())
    private val hideLabel = Runnable { label.animate().alpha(0f).setDuration(300).start() }
    private val resume by lazy { getSharedPreferences("resume", MODE_PRIVATE) }

    private var live = true
    private val channels get() = Playback.live
    private var index = 0
    private var triedHls = false
    /** Ya se probó con la dirección final resuelta por la app (solo hace falta en algunas teles). */
    private var triedResolved = false
    /** El canal llegó a verse (para reconectar si el proveedor corta a mitad). */
    private var livePlayed = false
    private var liveRetries = 0
    private var liveRetryAt = 0L

    private var item: PlayItem? = null

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        live = intent.getStringExtra(EXTRA_MODE) != MODE_VOD
        item = if (live) null else Playback.item
        if ((live && channels.isEmpty()) || (!live && item == null)) {
            finish()
            return
        }
        setContentView(R.layout.activity_player)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        playerView = findViewById(R.id.player)
        label = findViewById(R.id.label)

        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(Http.UA)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(20_000)
        // Si el Fire TV no sabe decodificar un audio (DTS, TrueHD…), lo hace FFmpeg en la app.
        // Sonido (Ajustes › Sonido): por defecto todo va tal cual a la tele, salvo el AC3, que se convierte
        // aquí (tal cual se descuadraba con la imagen en algunos Fire TV). Convertir E-AC3 en 4K da tirones.
        val audioMode = AudioMode.mode(this)
        val renderers = object : DefaultRenderersFactory(this) {
            @Suppress("DEPRECATION")
            override fun buildAudioSink(
                context: android.content.Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): androidx.media3.exoplayer.audio.AudioSink {
                val b = if (audioMode == AudioMode.ALL) {
                    // Sin contexto, la salida solo acepta audio normal (PCM): se convierte todo
                    androidx.media3.exoplayer.audio.DefaultAudioSink.Builder()
                        .setAudioCapabilities(androidx.media3.exoplayer.audio.AudioCapabilities.DEFAULT_AUDIO_CAPABILITIES)
                } else {
                    androidx.media3.exoplayer.audio.DefaultAudioSink.Builder(context)
                }
                val sink = b
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
                if (audioMode != AudioMode.AUTO) return sink
                // Automático: la salida dice que no admite AC3 "tal cual", así que ese lo descomprime el aparato
                return object : androidx.media3.exoplayer.audio.ForwardingAudioSink(sink) {
                    private fun ac3(f: Format) = f.sampleMimeType == MimeTypes.AUDIO_AC3
                    override fun supportsFormat(format: Format) = !ac3(format) && super.supportsFormat(format)
                    override fun getFormatSupport(format: Format) =
                        if (ac3(format)) androidx.media3.exoplayer.audio.AudioSink.SINK_FORMAT_UNSUPPORTED
                        else super.getFormatSupport(format)
                }
            }
        }
            .setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON)
            .setEnableDecoderFallback(true)
        player = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(DefaultDataSource.Factory(this, http)))
            .build()
        // Idiomas elegidos en Ajustes (si el vídeo los tiene)
        val subLang = Languages.subs(this)
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setPreferredAudioLanguage(Languages.audioOrDevice(this))
            .apply {
                if (subLang.isNotEmpty()) {
                    setPreferredTextLanguage(subLang)
                    setSelectUndeterminedTextLanguage(false)
                }
            }
            .build()

        player.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) = handleError(error)

            override fun onPlaybackStateChanged(state: Int) {
                // Había que seguir por donde ibas pero el archivo no deja saltar: abrir en VLC ahí
                if (live && state == Player.STATE_READY) livePlayed = true
                // Un directo no "termina": si el proveedor corta la emisión, volver a conectar
                if (live && state == Player.STATE_ENDED && livePlayed && liveRetries < 5) {
                    liveRetries++
                    playChannel(index, forceHls = triedHls, resolved = triedResolved, retry = true)
                    return
                }
                if (!live && state == Player.STATE_READY && !resumeChecked) {
                    resumeChecked = true
                    val want = item?.let { savedPosition(it) } ?: 0L
                    if (want > 0 && !player.isCurrentMediaItemSeekable && switchToVlc(want)) return
                }
                // Se ha parado mucho antes del final: casi siempre es un formato que el dispositivo no puede con él
                if (!live && state == Player.STATE_ENDED) {
                    val dur = player.duration
                    // Termina sin haber durado nada (p. ej. AVI que ExoPlayer no entiende)
                    if ((dur == C.TIME_UNSET || dur <= 0 || player.videoFormat == null) &&
                        player.currentPosition < 60_000 && switchToVlc()
                    ) return
                    if (dur != C.TIME_UNSET && dur > 60_000 && player.currentPosition < dur - 60_000 && switchToVlc()) return
                    if (dur != C.TIME_UNSET && dur > 60_000 && player.currentPosition < dur - 60_000) {
                        showLabel("La reproducción se ha detenido antes de tiempo.\n${techInfo()}", sticky = true)
                    }
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (!live && !tracksApplied && !tracks.groups.isEmpty()) {
                    tracksApplied = true
                    applyLanguages(tracks)
                }
            }
        })
        playerView.player = player
        player.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
            ) {
                videoDecoder = decoderName
            }

            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String, initializedTimestampMs: Long, initializationDurationMs: Long,
            ) {
                audioDecoder = decoderName
            }
        })
        // Al darle a play no se muestra la interfaz: solo con OK
        playerView.controllerAutoShow = false
        playerView.controllerShowTimeoutMs = 4_000
        playerView.hideController()
        // Formato de subtítulos elegido en Ajustes
        playerView.subtitleView?.let { SubStyle.apply(this, it) }
        // Audio y subtítulos: ventana grande y clara en lugar de los menús pequeños de abajo
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_subtitle)?.setOnClickListener {
            TrackDialog.show(this, player, C.TRACK_TYPE_TEXT) { f -> rememberTrack(false, f) }
        }
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_settings)?.setOnClickListener {
            TrackDialog.show(this, player, C.TRACK_TYPE_AUDIO) { f -> rememberTrack(true, f) }
        }
        // El reproductor recibe las teclas del mando (OK, flechas, play/pausa)
        playerView.isFocusable = true
        playerView.requestFocus()

        if (live) setupLive() else startVod()
    }

    // ---------- Directo ----------

    @SuppressLint("ClickableViewAccessibility")
    private fun setupLive() {
        playerView.setShowFastForwardButton(false)
        playerView.setShowRewindButton(false)
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { v ->
                if (v == View.VISIBLE) showLabel("${index + 1}  ${channels[index].name}")
            }
        )
        // Deslizar arriba/abajo para cambiar de canal
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null) return false
                val dy = e2.y - e1.y
                val dx = e2.x - e1.x
                if (abs(dy) > abs(dx) && abs(dy) > 120 && abs(vy) > 400) {
                    playChannel(if (dy < 0) index + 1 else index - 1)
                    return true
                }
                return false
            }
        })
        playerView.setOnTouchListener { _, e -> detector.onTouchEvent(e) }
        playChannel(intent.getIntExtra(EXTRA_INDEX, 0))
    }

    private fun playChannel(i: Int, forceHls: Boolean = false, resolved: Boolean = false, retry: Boolean = false) {
        val size = channels.size
        val newIndex = ((i % size) + size) % size
        if (newIndex != index || (!forceHls && !resolved && !retry)) {
            // Canal nuevo: empezar de cero
            liveRetries = 0
            triedResolved = false
        }
        index = newIndex
        triedHls = forceHls
        if (resolved) triedResolved = true
        livePlayed = false
        val ch = channels[index]
        val raw = if (forceHls && ch.url.endsWith(".ts")) ch.url.dropLast(3) + ".m3u8" else ch.url
        if (!forceHls && !resolved && !retry) showLabel("${index + 1}  ${ch.name}")
        val want = index
        channelJob?.cancel()
        channelJob = lifecycleScope.launch {
            // Normalmente la dirección de la lista tal cual (el proveedor da un enlace nuevo en cada conexión).
            // Solo si la tele no consigue conectar, la app resuelve antes las redirecciones y el https.
            val url = if (resolved) withContext(Dispatchers.IO) { Http.resolve(raw) } else raw
            if (want != index || isFinishing) return@launch
            liveUrl = url
            val mi = MediaItem.Builder().setUri(url).apply {
                if (forceHls) setMimeType(MimeTypes.APPLICATION_M3U8)
            }.build()
            player.setMediaItem(mi)
            player.prepare()
            player.playWhenReady = true
        }
    }

    // ---------- Pelis y series ----------

    private fun startVod() {
        val it = item ?: return
        setupIntro()
        val start = Sofa.pendingStart?.also { Sofa.pendingStart = null } ?: savedPosition(it)
        setupSofa()
        playVod(it.url, startAt = start)
        if (start > 0) {
            val m = start / 60_000
            showLabel("${it.title} · sigue en ${m / 60}:${"%02d".format(m % 60)}")
        } else {
            showLabel(it.title)
        }
    }

    private fun playVod(url: String, startAt: Long) = quiet { playVodInner(url, startAt) }

    private fun playVodInner(url: String, startAt: Long) {
        val it = item ?: return
        val subs = it.subtitles.map { s ->
            MediaItem.SubtitleConfiguration.Builder(Uri.parse(s.url))
                .setMimeType(s.mime)
                .setLanguage(s.lang)
                .setLabel(s.label)
                .setSelectionFlags(if (s.forced) C.SELECTION_FLAG_FORCED else 0)
                .build()
        }
        val mi = MediaItem.Builder().setUri(url).setSubtitleConfigurations(subs).apply {
            if (url.contains(".m3u8")) setMimeType(MimeTypes.APPLICATION_M3U8)
        }.build()
        player.setMediaItem(mi, startAt)
        player.prepare()
        player.playWhenReady = true
    }

    private var tracksApplied = false

    /**
     * El reproductor solo entiende códigos de idioma ("es"); muchas pistas vienen sin él
     * y solo con un nombre ("Spanish", "Castellano"). Aquí se eligen también por el nombre.
     */
    private fun applyLanguages(tracks: Tracks) {
        val builder = player.trackSelectionParameters.buildUpon()
        var changed = false

        fun choose(type: Int, code: String, wantForced: Boolean = false) {
            fun score(f: Format) = Languages.penalty(f, code, audio = type == C.TRACK_TYPE_AUDIO) -
                if (wantForced && Languages.isForced(f)) 8 else 0
            val groups = tracks.groups.filter { it.type == type }
            val candidates = groups.flatMap { g ->
                (0 until g.length).filter { i -> g.isTrackSupported(i) && Languages.matches(g.getTrackFormat(i), code) }
                    .map { i -> g to i }
            }
            val best = candidates.minByOrNull { (g, i) -> score(g.getTrackFormat(i)) } ?: return
            val bestPenalty = score(best.first.getTrackFormat(best.second))
            // Solo se deja la que eligió el reproductor si es igual de buena (p. ej. no forzada)
            val alreadyOk = candidates.any { (g, i) ->
                g.isTrackSelected(i) && score(g.getTrackFormat(i)) == bestPenalty
            }
            if (alreadyOk) return
            builder.setTrackTypeDisabled(type, false)
            builder.setOverrideForType(TrackSelectionOverride(best.first.mediaTrackGroup, best.second))
            changed = true
        }

        val key = item?.resumeKey
        val seriesAudio = SeriesTracks.audio(this, key)
        choose(C.TRACK_TYPE_AUDIO, seriesAudio?.lang ?: Languages.audioOrDevice(this))
        val seriesSubs = SeriesTracks.subs(this, key)
        when {
            seriesSubs?.off == true -> if (!player.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
                builder.clearOverridesOfType(C.TRACK_TYPE_TEXT).setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                changed = true
            }
            seriesSubs != null -> choose(C.TRACK_TYPE_TEXT, seriesSubs.lang, seriesSubs.forced)
            else -> Languages.subs(this).takeIf { it.isNotEmpty() }?.let { choose(C.TRACK_TYPE_TEXT, it) }
        }
        if (changed) player.trackSelectionParameters = builder.build()
    }

    /** En una serie, la pista elegida a mano se queda para el resto de capítulos. */
    private fun rememberTrack(audio: Boolean, f: Format?) {
        val key = item?.resumeKey ?: return
        val pick = SeriesTracks.pickOf(f) ?: return
        SeriesTracks.save(this, key, audio, pick)
    }

    private fun savedPosition(it: PlayItem): Long =
        if (it.fromStart) 0L else it.resumeKey?.let { k -> resume.getLong(k, 0L) } ?: 0L

    private fun savePosition() {
        val key = item?.resumeKey ?: return
        val dur = player.duration
        if (dur == C.TIME_UNSET || dur <= 0) return
        Progress.save(this, key, player.currentPosition, dur, item?.creditsAt)
    }

    // ---------- Plan B: reproductor VLC ----------

    private var switchedToVlc = false
    private var intro: IntroSkip? = null

    // ---------- Ver en compañía ----------

    private var sofa: SofaController? = null
    private var sofaApplying = false
    private var expectPwr: Boolean? = null
    private var expectSeek = false

    /** Órdenes al reproductor que no son tuyas (no se avisan a la otra tele). */
    private inline fun quiet(block: () -> Unit) {
        val was = sofaApplying
        sofaApplying = true
        try { block() } finally { sofaApplying = was }
    }

    private fun setupSofa() {
        if (!Sofa.active || live || sofa != null) return
        val c = SofaController(this, findViewById(android.R.id.content), object : SofaPlayer {
            override fun position() = player.currentPosition
            override fun isPlaying() = player.playWhenReady
            override fun isBuffering() = player.playbackState == Player.STATE_BUFFERING
            // Órdenes del modo sofá: se apunta lo que se espera para que el aviso de ExoPlayer
            // (que a veces llega más tarde) no se tome por una pulsación tuya
            override fun play() {
                if (player.playWhenReady) return
                expectPwr = true
                quiet { player.play() }
            }
            override fun pause() {
                if (!player.playWhenReady) return
                expectPwr = false
                quiet { player.pause() }
            }
            override fun seek(ms: Long) = quiet {
                if (player.isCurrentMediaItemSeekable) {
                    expectSeek = true
                    player.seekTo(ms.coerceAtLeast(0))
                }
            }
            override fun setRate(rate: Float) = player.setPlaybackSpeed(rate)
        })
        sofa = c
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (expectPwr == playWhenReady) {
                    expectPwr = null
                    return
                }
                if (sofaApplying || reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) return
                if (playWhenReady) c.userPlayRequested() else c.userPaused()
            }

            override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                if (reason != Player.DISCONTINUITY_REASON_SEEK) return
                if (expectSeek) {
                    expectSeek = false
                    return
                }
                if (!sofaApplying) c.userSeeked(new.positionMs)
            }
        })
    }

    private fun setupIntro() {
        val it = item ?: return
        val s = it.introStart ?: return
        val e = it.introEnd ?: return
        if (live || e <= s) return
        intro = IntroSkip(this, findViewById(android.R.id.content), s, e, { player.currentPosition }) { to ->
            if (!player.isCurrentMediaItemSeekable && switchToVlc(to)) return@IntroSkip
            player.seekTo(to)
        }
    }
    private var resumeChecked = false

    /** ExoPlayer no puede con este archivo: se abre el mismo archivo original en VLC, por donde iba. */
    private fun switchToVlc(at: Long? = null): Boolean {
        val it = item ?: return false
        if (live || switchedToVlc || isFinishing) return false
        switchedToVlc = true
        val pos = if (::player.isInitialized) player.currentPosition else 0L
        val start = at ?: if (pos > 5_000) pos else if (it.fromStart) 0L else savedPosition(it)
        Playback.item = it
        startActivity(Intent(this, VlcPlayerActivity::class.java).putExtra(VlcPlayerActivity.EXTRA_START, start))
        finish()
        return true
    }

    // ---------- Errores ----------

    private var retries = 0
    private var lastRetry = 0L

    private fun isNetworkError(e: PlaybackException) = e.errorCode in setOf(
        PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
        PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
        PlaybackException.ERROR_CODE_TIMEOUT,
    )

    /** Hasta 5 reintentos (cada vez esperando un poco más); si pasa mucho rato sin fallos, se reinicia la cuenta. */
    private fun retryVod(): Boolean {
        val it = item ?: return false
        val now = System.currentTimeMillis()
        if (now - lastRetry > 3 * 60_000L) retries = 0
        if (retries >= 5) return false
        retries++
        lastRetry = now
        val pos = player.currentPosition.takeIf { it > 0 } ?: savedPosition(it)
        showLabel("Se ha cortado la conexión con el servidor · reconectando ($retries/5)…", sticky = true)
        lifecycleScope.launch {
            delay(2_000L * retries)
            // Puede que el servidor haya cambiado de dirección: preguntarla de nuevo a Plex
            if (it.plexServer != null) withContext(Dispatchers.IO) { runCatching { Plex.reconnect() } }
            if (isFinishing) return@launch
            playVod(Plex.fixUrl(it.url) ?: it.url, startAt = pos)
            showLabel(it.title)
        }
        return true
    }

    /** Pasar la TV en directo al reproductor alternativo (VLC), en el mismo canal. */
    private var channelJob: Job? = null
    private var liveUrl: String? = null

    private fun liveInVlc(): Boolean {
        if (isFinishing || channels.isEmpty()) return false
        val ch = channels[index]
        Playback.item = PlayItem(ch.name, if (triedResolved) liveUrl ?: ch.url else ch.url)
        startActivity(
            Intent(this, VlcPlayerActivity::class.java)
                .putExtra(VlcPlayerActivity.EXTRA_LIVE_INDEX, index)
                .putExtra(VlcPlayerActivity.EXTRA_LIVE_RESOLVE, triedResolved),
        )
        finish()
        return true
    }

    private fun liveReason(error: PlaybackException): String {
        val http = (error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
        return if (http != null) "el proveedor ha rechazado el canal (error $http)" else error.errorCodeName
    }

    private fun handleError(error: PlaybackException) {
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
            player.seekToDefaultPosition()
            player.prepare()
            return
        }
        if (live) {
            val rejected = error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS
            val decoder = error.errorCode in setOf(
                PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FAILED,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
                PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED,
            )
            val cantConnect = error.errorCode in setOf(
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            )
            when {
                // Se estaba viendo y el proveedor corta (p. ej. 403 al renovar el enlace): reconectar con un enlace nuevo
                livePlayed && !decoder && (liveRetries < 5 || System.currentTimeMillis() - liveRetryAt > 120_000) -> {
                    // Varios minutos bien desde la última vez: no cuenta como fallo seguido
                    if (System.currentTimeMillis() - liveRetryAt > 120_000) liveRetries = 0
                    liveRetries++
                    liveRetryAt = System.currentTimeMillis()
                    showLabel("Reconectando ${channels[index].name}…")
                    label.postDelayed({
                        if (!isFinishing) playChannel(index, forceHls = triedHls, resolved = triedResolved, retry = true)
                    }, 1_500)
                }
                // La tele no consigue conectar: probar con la dirección final resuelta por la app (teles antiguas)
                cantConnect && !triedResolved -> playChannel(index, forceHls = triedHls, resolved = true)
                // Muchas URLs IPTV son HLS sin extensión .m3u8: reintentar como HLS
                !triedHls && !decoder && !rejected -> playChannel(index, forceHls = true, resolved = triedResolved)
                // Este aparato no puede con el formato de los canales: abrir el directo en VLC
                !rejected && liveInVlc() -> return
                else -> showLabel("No se puede reproducir · ${channels[index].name} · ${liveReason(error)}", sticky = true)
            }
            return
        }
        // Corte de conexión o rechazo puntual del servidor a mitad de capítulo:
        // reconectar y seguir en el mismo punto, sin que tengas que hacer nada
        if (isNetworkError(error) && retryVod()) return
        // Sin conversión: si ExoPlayer no puede, el mismo archivo original se abre en VLC
        if (error.errorCode != PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS &&
            error.errorCode != PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED &&
            error.errorCode != PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT &&
            switchToVlc()
        ) return
        val reason = when (error.errorCode) {
            PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
            PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FAILED,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES,
            PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
            PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ->
                "Este dispositivo no puede reproducir el formato original de este archivo"
            PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
                val http = (error.cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException)?.responseCode
                if (live && http != null && http in setOf(401, 403, 405, 406, 429, 456, 458, 509, 551, 884)) {
                    // Las listas IPTV suelen permitir 1 o 2 conexiones a la vez
                    "El proveedor ha rechazado el canal (error $http) · suele pasar cuando la lista ya se está usando en otra tele a la vez"
                } else {
                    "El servidor no responde bien (error ${http ?: "HTTP"}) · prueba de nuevo en un rato"
                }
            }
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ->
                "No se puede conectar con el servidor"
            else -> "No se puede reproducir (${error.errorCodeName})"
        }
        showLabel("$reason\n${techInfo()}", sticky = true)
    }

    // ---------- Avanzar / retroceder con el mando ----------

    private var seekDir = 0
    private var seekCount = 0
    private var seekOffset = 0L
    private val seekCommit = Runnable { commitSeek() }
    /** Barra de tiempo abajo mientras avanzas o retrocedes. */
    private val seekBar by lazy { SeekOverlay(this) }

    /** Cada pulsación suma; cuantas más seguidas, mayor el salto: 30 s, 1 min, 2 min, 5 min. */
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
        val target = seekTarget()
        val sign = if (seekOffset >= 0) "⏩  +" else "⏪  −"
        showLabel("$sign${clock(abs(seekOffset))}   →   ${clock(target)}")
        seekBar.show(player.currentPosition, seekTarget(), player.duration.takeIf { it != C.TIME_UNSET } ?: 0L)
        handler.removeCallbacks(seekCommit)
        handler.postDelayed(seekCommit, 700)
    }

    private fun seekTarget(): Long {
        val dur = player.duration
        var t = (player.currentPosition + seekOffset).coerceAtLeast(0L)
        if (dur != C.TIME_UNSET && dur > 0) t = t.coerceAtMost(dur - 1_000L)
        return t
    }

    private fun commitSeek() {
        handler.removeCallbacks(seekCommit)
        if (seekOffset != 0L) {
            val target = seekTarget()
            // Archivo sin índice para saltar (le pasa a algunos MKV): el reproductor normal
            // volvería al principio; VLC sí sabe ir a ese punto
            if (!player.isCurrentMediaItemSeekable && switchToVlc(target)) return
            player.seekTo(target)
            seekBar.show(target, target, player.duration.takeIf { it != C.TIME_UNSET } ?: 0L, keepMs = 2_000)
        }
        seekOffset = 0L
        seekCount = 0
        seekDir = 0
    }

    private fun clock(ms: Long): String {
        val total = ms / 1000
        val h = total / 3600
        val m = (total % 3600) / 60
        val sec = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    // ---------- Diagnóstico ----------

    private var videoDecoder: String? = null
    private var audioDecoder: String? = null
    private var techVisible = false

    /** Formato del vídeo y del audio, para saber por qué falla algo. */
    private fun techInfo(): String {
        val v = player.videoFormat
        val a = player.audioFormat
        val video = v?.let { listOfNotNull(it.sampleMimeType, it.codecs, if (it.width > 0) "${it.width}x${it.height}" else null).joinToString(" ") }
        val audio = a?.let { listOfNotNull(it.sampleMimeType, it.codecs, it.language).joinToString(" ") }
        return listOfNotNull(video?.let { "Vídeo: $it" }, audio?.let { "Audio: $it" }).joinToString(" · ")
            .ifEmpty { "Sin información del formato" }
    }

    /** Panel completo (↑): estado, formato, decodificadores y fotogramas. */
    private fun techPanel(): String {
        val state = when (player.playbackState) {
            Player.STATE_BUFFERING -> "cargando"
            Player.STATE_READY -> if (player.isPlaying) "reproduciendo" else "en pausa"
            Player.STATE_ENDED -> "terminado"
            else -> "parado"
        }
        val vc = player.videoDecoderCounters
        val frames = vc?.let { "Fotogramas: ${it.renderedOutputBufferCount} mostrados · ${it.droppedBufferCount} perdidos" }
        return listOfNotNull(
            "Estado: $state · ${clock(player.currentPosition)} / ${clock(player.duration.coerceAtLeast(0))}" +
                " · en memoria ${clock(player.bufferedPosition.coerceAtLeast(0))}",
            item?.techNote,
            techInfo(),
            "Decodificadores: vídeo ${videoDecoder ?: "—"} · audio ${audioDecoder ?: "— (va tal cual a la tele)"}",
            "Zap ${runCatching { Updater.versionName(this) }.getOrDefault("")} · sonido: ${AudioMode.label(this)}",
            frames,
            "(↑ para ocultar)",
        ).joinToString("\n")
    }

    private val techRefresher = object : Runnable {
        override fun run() {
            if (!techVisible) return
            showLabel(techPanel(), sticky = true)
            handler.postDelayed(this, 1_000)
        }
    }

    private fun toggleTechPanel() {
        techVisible = !techVisible
        handler.removeCallbacks(techRefresher)
        if (techVisible) techRefresher.run() else handler.post(hideLabel)
    }

    // Vigilante: detecta el vídeo atascado aunque el reproductor no dé error
    private var lastPos = -1L
    private var stuckChecks = 0
    private var bufferingChecks = 0
    private var stuckReported = false

    private val watchdog = object : Runnable {
        override fun run() {
            if (!live && player.playWhenReady && !stuckReported) {
                val pos = player.currentPosition
                when (player.playbackState) {
                    Player.STATE_READY -> {
                        bufferingChecks = 0
                        stuckChecks = if (pos == lastPos) stuckChecks + 1 else 0
                        val frames = player.videoDecoderCounters?.renderedOutputBufferCount ?: 0
                        if (stuckChecks >= 4) {
                            stuckReported = true
                            if (switchToVlc()) return
                            showLabel("El vídeo se ha atascado.\n${techPanel()}", sticky = true)
                        } else if (pos > 6_000 && frames <= 2 && player.videoFormat != null) {
                            stuckReported = true
                            if (switchToVlc()) return
                            showLabel("Se oye pero no llega imagen: formato de vídeo no compatible.\n${techPanel()}", sticky = true)
                        }
                    }
                    Player.STATE_BUFFERING -> {
                        bufferingChecks++
                        if (bufferingChecks >= 10) {
                            stuckReported = true
                            showLabel("Está tardando demasiado en cargar.\n${techPanel()}", sticky = true)
                        }
                    }
                }
                lastPos = pos
            }
            handler.postDelayed(this, 2_000)
        }
    }

    private fun showLabel(text: String, sticky: Boolean = false) {
        label.text = text
        label.animate().cancel()
        label.alpha = 1f
        handler.removeCallbacks(hideLabel)
        if (!sticky) handler.postDelayed(hideLabel, 2500)
    }

    // Mandos de TV / Android TV
    /** Teclas cuya pulsación ya gestionamos: su "soltar" no debe llegar al reproductor. */
    private val swallowed = HashSet<Int>()

    /**
     * Con los controles ocultos:
     *  - Pelis/series: ← → avanzan/retroceden, ↑ ↓ no hacen nada, OK pausa y muestra el menú.
     *  - Directo: ↑ ↓ (y CH+/CH−) cambian de canal.
     * Con el menú visible, las flechas se mueven por sus botones.
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::playerView.isInitialized) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        if (event.action == KeyEvent.ACTION_UP && swallowed.remove(code)) return true
        if (intro?.handleKey(event) == true) {
            swallowed += code
            return true
        }

        // Atrás con los controles visibles: solo ocultarlos
        if (code == KeyEvent.KEYCODE_BACK && playerView.isControllerFullyVisible) {
            if (event.action == KeyEvent.ACTION_UP) playerView.hideController()
            return true
        }
        if (event.action != KeyEvent.ACTION_DOWN || playerView.isControllerFullyVisible) {
            return super.dispatchKeyEvent(event)
        }
        // Ver en compañía, en pausa: ← → ajustan solo esta tele
        if (sofa?.handleKey(event) == true) {
            swallowed += code
            return true
        }

        val handled = if (!live) {
            when (code) {
                KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { seekStep(+1); true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> { seekStep(-1); true }
                KeyEvent.KEYCODE_DPAD_UP -> {
                    if (event.repeatCount == 0) toggleTechPanel()
                    true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> true
                KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                    if (event.repeatCount == 0) {
                        commitSeek()
                        player.pause()
                        playerView.showController()
                    }
                    true
                }
                else -> false
            }
        } else {
            when (code) {
                KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_UP -> { playChannel(index + 1); true }
                KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_DOWN -> { playChannel(index - 1); true }
                KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
                else -> false
            }
        }
        if (handled) {
            swallowed += code
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onStart() {
        super.onStart()
        if (::player.isInitialized) {
            quiet { player.play() }
            if (!live && item?.plexKey != null) {
                handler.removeCallbacks(plexReporter)
                handler.postDelayed(plexReporter, 10_000)
            }
            if (!live) {
                handler.removeCallbacks(watchdog)
                handler.postDelayed(watchdog, 4_000)
            }
        }
    }

    override fun onPause() {
        super.onPause()
        // Guardar ya aquí: la ficha de la serie se actualiza antes de que llegue onStop,
        // y si no, el ✓ del capítulo que acabas de terminar no saldría al volver
        if (::player.isInitialized && !live && !switchedToVlc) savePosition()
    }

    override fun onStop() {
        super.onStop()
        if (::player.isInitialized) {
            if (!live && !switchedToVlc) {
                savePosition()
                reportPlex(stopped = true)
            }
            quiet { player.pause() }
        }
        handler.removeCallbacks(plexReporter)
        handler.removeCallbacks(watchdog)
    }

    // ---------- Guardar el progreso en tu cuenta de Plex ----------

    private var scrobbled = false

    private val plexReporter = object : Runnable {
        override fun run() {
            reportPlex(stopped = false)
            handler.postDelayed(this, 15_000)
        }
    }

    private fun reportPlex(stopped: Boolean) {
        val it = item ?: return
        val server = it.plexServer ?: return
        val key = it.plexKey ?: return
        val dur = player.duration.takeIf { d -> d != C.TIME_UNSET && d > 0 } ?: return
        val pos = player.currentPosition
        val state = when {
            stopped -> "stopped"
            player.isPlaying -> "playing"
            else -> "paused"
        }
        // Al pasar del 90 %, se marca como visto en Plex
        val finished = !scrobbled && pos > dur * 0.9
        if (finished) scrobbled = true
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { Plex.timeline(server, key, state, pos, dur) }
            if (finished) runCatching { Plex.scrobble(server, key) }
        }
    }

    override fun onDestroy() {
        sofa?.release()
        intro?.release()
        handler.removeCallbacksAndMessages(null)
        if (::player.isInitialized) player.release()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_INDEX = "i"
        const val EXTRA_MODE = "mode"
        const val MODE_LIVE = "live"
        const val MODE_VOD = "vod"
    }
}
