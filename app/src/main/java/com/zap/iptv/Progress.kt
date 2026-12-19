package com.zap.iptv

import android.content.Context

/** Por dónde vas en cada película o capítulo ("Seguir viendo", barra de progreso y ✓ de visto). */
object Progress {
    private fun resume(ctx: Context) = ctx.getSharedPreferences("resume", Context.MODE_PRIVATE)
    private fun times(ctx: Context) = ctx.getSharedPreferences("resume_t", Context.MODE_PRIVATE)
    private fun durations(ctx: Context) = ctx.getSharedPreferences("resume_d", Context.MODE_PRIVATE)

    /**
     * Guardar al salir o cada poco mientras se ve.
     * - Llegaste a los créditos (marca de Plex o, si no la hay, al 93 %): visto, y sale de "Seguir viendo".
     * - Más de 30 s: se guarda por dónde vas.
     * - Lo abriste solo unos segundos: se conserva lo que había, pero pasa a ser lo último que has visto.
     */
    fun save(ctx: Context, key: String, pos: Long, dur: Long, creditsAt: Long? = null) {
        if (dur <= 0) return
        val r = resume(ctx)
        val end = creditsAt?.takeIf { it > dur / 2 && it < dur } ?: (dur * 0.93).toLong()
        val now = System.currentTimeMillis()
        when {
            pos >= end -> {
                r.edit().remove(key).apply()
                durations(ctx).edit().remove(key).apply()
                markWatched(ctx, key)
                times(ctx).edit().putLong(key, now).apply()
                // Con Trackly conectado, llega a su bandeja "Visto en Zap TV" (allí se decide si es tuyo)
                runCatching { Trackly.onWatched(ctx.applicationContext, key) }
            }
            pos > 30_000 -> {
                r.edit().putLong(key, pos).apply()
                durations(ctx).edit().putLong(key, dur).apply()
                times(ctx).edit().putLong(key, now).apply()
            }
            r.contains(key) -> {
                durations(ctx).edit().putLong(key, dur).apply()
                times(ctx).edit().putLong(key, now).apply()
            }
        }
    }

    private fun markWatched(ctx: Context, key: String) {
        val w = ctx.getSharedPreferences("watched", Context.MODE_PRIVATE)
        val keys = HashSet(w.getStringSet("keys", emptySet()).orEmpty())
        if (keys.add(key)) w.edit().putStringSet("keys", keys).apply()
    }

    /** Fracción vista (0..1) de un título a medias, o null. En series, el capítulo por el que vas. */
    fun of(ctx: Context, item: CatalogItem): Float? {
        val r = resume(ctx)
        val key = when (item) {
            is Movie -> "movie:${item.key}"
            is Show -> {
                val prefix = "ep:${item.key}:"
                val t = times(ctx)
                r.all.keys.filter { it.startsWith(prefix) }.maxByOrNull { t.getLong(it, 0L) } ?: return null
            }
            else -> return null
        }
        val pos = r.getLong(key, 0L)
        val dur = durations(ctx).getLong(key, 0L)
        if (pos <= 0 || dur <= 0) return null
        return (pos.toFloat() / dur).coerceIn(0.02f, 1f)
    }

    fun setDuration(ctx: Context, key: String, dur: Long) {
        if (dur > 0) durations(ctx).edit().putLong(key, dur).apply()
    }
}
