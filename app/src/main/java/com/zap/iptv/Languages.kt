package com.zap.iptv

import android.content.Context
import androidx.media3.common.C
import androidx.media3.common.Format
import java.text.Normalizer
import java.util.Locale

/** Idiomas por defecto de audio y subtítulos (se aplican si el vídeo los tiene). */
object Languages {
    /** Código ISO → nombre. "" = según el dispositivo (audio) o desactivados (subtítulos). */
    val options = listOf(
        "es" to "Español", "en" to "Inglés", "ca" to "Catalán", "fr" to "Francés",
        "it" to "Italiano", "de" to "Alemán", "pt" to "Portugués", "ja" to "Japonés",
    )

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("zap", Context.MODE_PRIVATE)

    fun audio(ctx: Context): String = prefs(ctx).getString("audio_lang", "") ?: ""
    fun subs(ctx: Context): String = prefs(ctx).getString("sub_lang", "") ?: ""

    fun setAudio(ctx: Context, code: String) = prefs(ctx).edit().putString("audio_lang", code).apply()
    fun setSubs(ctx: Context, code: String) = prefs(ctx).edit().putString("sub_lang", code).apply()

    /** Idioma de audio a pedir al reproductor. */
    fun audioOrDevice(ctx: Context): String = audio(ctx).ifEmpty { Locale.getDefault().language }

    fun audioLabel(ctx: Context): String =
        options.firstOrNull { it.first == audio(ctx) }?.second ?: "El del dispositivo"

    fun subsLabel(ctx: Context): String =
        options.firstOrNull { it.first == subs(ctx) }?.second ?: "Desactivados"

    /** Formas en que puede venir escrito cada idioma en una pista ("Spanish", "Castellano", "spa"…). */
    private val ALIASES = mapOf(
        "es" to setOf("es", "spa", "esp", "spanish", "espanol", "castellano", "castilian"),
        "en" to setOf("en", "eng", "english", "ingles"),
        "ca" to setOf("ca", "cat", "catalan", "catala"),
        "fr" to setOf("fr", "fre", "fra", "french", "francais", "frances"),
        "it" to setOf("it", "ita", "italian", "italiano"),
        "de" to setOf("de", "ger", "deu", "german", "deutsch", "aleman"),
        "pt" to setOf("pt", "por", "portuguese", "portugues"),
        "ja" to setOf("ja", "jpn", "japanese", "japones"),
    )

    private val NON_LETTERS = Regex("[^a-z]+")

    private fun words(s: String?): List<String> {
        if (s.isNullOrBlank()) return emptyList()
        val plain = Normalizer.normalize(s, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase()
        return plain.split(NON_LETTERS).filter { it.isNotEmpty() }
    }

    /** ¿Esta pista está en el idioma [code]? Mira el código de idioma y también el nombre. */
    fun matches(f: Format, code: String): Boolean {
        val base = code.substringBefore('-')
        val aliases = ALIASES[base] ?: setOf(base)
        val lang = f.language?.lowercase()?.substringBefore('-')?.substringBefore('_')
        if (lang != null && lang in aliases) return true
        return words(f.label).any { it in aliases }
    }

    private val FORCED = setOf("forced", "forzado", "forzados", "forzada", "forzadas", "force", "forces", "forcat", "forcats")

    /** Código de idioma de una pista ("es", "en"…) o null si no se sabe. */
    fun codeOf(f: Format): String? {
        // Español: se distingue latino de castellano (para recordar cuál elegiste)
        options.firstOrNull { matches(f, it.first) }?.let { return if (it.first == "es" && isLatino(f)) "es-lat" else it.first }
        return f.language?.lowercase()?.substringBefore('-')?.takeIf { it.isNotBlank() && it != "und" }
    }

    fun isForced(f: Format): Boolean =
        f.selectionFlags and C.SELECTION_FLAG_FORCED != 0 || words(f.label).any { it in FORCED }

    private val LATINO = setOf("latino", "latin", "latam", "latinoamerica", "latinoamericano", "lat", "mexico", "mex", "hispanoamerica")
    private val CASTELLANO = setOf("castellano", "castilian", "espana", "spain", "iberico")

    fun isLatino(f: Format): Boolean {
        val w = words(f.label) + words(f.language)
        return w.any { it in LATINO } || "419" in (f.language ?: "") || "-mx" in (f.language ?: "").lowercase()
    }

    /**
     * Menor es mejor: castellano antes que latino (salvo que [code] pida latino, "es-lat"),
     * completos antes que forzados o para sordos.
     */
    fun penalty(f: Format, code: String = "", audio: Boolean = false): Int {
        val w = words(f.label) + words(f.language)
        var p = 0
        // "Forzado" solo tiene sentido en subtítulos; en audio es una etiqueta mal puesta y se ignora
        if (!audio && (f.selectionFlags and C.SELECTION_FLAG_FORCED != 0 || w.any { it in FORCED })) p += 4
        val latino = isLatino(f)
        if (code.endsWith("-lat")) {
            if (!latino) p += 3
        } else {
            if (latino) p += 3
            else if (w.none { it in CASTELLANO }) p += 1 // "Spanish" a secas: por detrás de "Castellano"/"España"
        }
        if ("sdh" in w || "cc" in w) p += 1
        return p
    }
}
