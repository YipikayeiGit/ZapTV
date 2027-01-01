package com.zap.iptv

import android.content.Context

/**
 * Cómo sale el sonido de las pelis y series.
 * AUTO (por defecto): todo se manda a la tele tal cual, como siempre, salvo el AC3, que se convierte
 * aquí (mandarlo tal cual descuadraba audio e imagen en algunos Fire TV y convertirlo no cuesta nada).
 * ALL: convertirlo todo (E-AC3, DTS…). Pesa más: en 4K puede dar tirones.
 * NONE: no convertir nada (como antes de la 7.7).
 */
object AudioMode {
    const val AUTO = 0
    const val ALL = 1
    const val NONE = 2

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)

    fun mode(ctx: Context) = prefs(ctx).getInt("audioMode", AUTO)

    fun set(ctx: Context, m: Int) = prefs(ctx).edit().putInt("audioMode", m).apply()

    fun label(ctx: Context) = when (mode(ctx)) {
        ALL -> "Convertirlo todo en Zap"
        NONE -> "Sin convertir nada (a la tele o barra de sonido tal cual)"
        else -> "Automático (recomendado)"
    }

    val options = arrayOf(
        "Automático (recomendado)\nTodo va tal cual a la tele, salvo el AC3, que se convierte para que no se descuadre",
        "Convertirlo todo en Zap\nSolo si notas desfases con otros formatos; en 4K puede dar tirones",
        "Sin convertir nada\nComo antes: todo el audio va tal cual a la tele o a la barra de sonido",
    )
}
