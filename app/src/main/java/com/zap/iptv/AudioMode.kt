package com.zap.iptv

import android.content.Context

/** Cómo sale el sonido de las pelis y series. */
object AudioMode {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)

    /** true: mandar el audio sin convertir (para barra de sonido o amplificador con Dolby/DTS). */
    fun passthrough(ctx: Context) = prefs(ctx).getBoolean("passthrough", false)

    fun set(ctx: Context, on: Boolean) = prefs(ctx).edit().putBoolean("passthrough", on).apply()

    fun label(ctx: Context) =
        if (passthrough(ctx)) "Sin convertir (Dolby/DTS a la barra de sonido o amplificador)"
        else "Convertido en Zap (recomendado: sin desfases con la imagen)"
}
