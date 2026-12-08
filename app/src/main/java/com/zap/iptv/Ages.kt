package com.zap.iptv

import android.graphics.Color
import android.graphics.drawable.GradientDrawable

/**
 * Edad recomendada: convierte la calificación que trae Plex (española, de EE. UU., Reino Unido…)
 * a la escala española (TP, 7, 12, 16, 18) y le da su color, como en las carátulas de cine y TV.
 */
object Ages {
    /** "es/12", "PG-13", "TV-MA", "R", "16"… → "TP", "7", "12", "16", "18" (null si no se sabe). */
    fun normalize(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val v = raw.substringAfterLast('/').trim().uppercase()
        when (v) {
            "TP", "G", "U", "TV-Y", "TV-G", "A", "APTA", "ALL", "0", "L", "ATP" -> return "TP"
            "TV-Y7", "TV-Y7-FV", "PG", "TV-PG", "7", "6" -> return "7"
            "PG-13", "12A", "TV-14", "12" -> return "12"
            "R", "TV-MA", "15", "16", "MA15+", "M" -> return "16"
            "NC-17", "X", "18", "R18", "R18+", "XXX" -> return "18"
            "NR", "UNRATED", "NOT RATED", "APPROVED" -> return null
        }
        // Cualquier número (p. ej. "13+", "Ab 12", "+16"): al tramo español correspondiente
        val n = Regex("\\d{1,2}").find(v)?.value?.toIntOrNull() ?: return null
        return when {
            n <= 5 -> "TP"
            n <= 9 -> "7"
            n <= 14 -> "12"
            n <= 17 -> "16"
            else -> "18"
        }
    }

    fun color(age: String): Int = when (age) {
        "TP" -> Color.parseColor("#2E9E44") // verde
        "7" -> Color.parseColor("#7CB342")  // verde claro
        "12" -> Color.parseColor("#E0A800") // amarillo
        "16" -> Color.parseColor("#EF6C00") // naranja
        else -> Color.parseColor("#D32F2F") // rojo (18)
    }

    fun badge(age: String, density: Float) = GradientDrawable().apply {
        setColor(color(age))
        cornerRadius = 4 * density
    }
}
