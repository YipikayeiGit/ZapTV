package com.zap.iptv

import android.util.JsonReader
import coil.request.ImageRequest
import android.util.JsonToken
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

class HttpException(val code: Int) : IOException("HTTP $code")

object Http {
    const val UA = "Mozilla/5.0 (Linux; Android) ZapIPTV/1.2"

    /**
     * Diagnóstico de un enlace de vídeo: intenta leer el principio y dice qué pasa,
     * en palabras normales (para enseñarlo cuando algo no se puede reproducir).
     */
    fun probe(url: String): String = try {
        val head = open("GET", url, mapOf("Range" to "bytes=0-4095"), 10_000) { inp ->
            val b = ByteArray(4096)
            var n = 0
            while (n < b.size) {
                val r = inp.read(b, n, b.size - n)
                if (r < 0) break
                n += r
            }
            b.copyOf(n)
        }
        val text = String(head, Charsets.ISO_8859_1)
        // TS aunque no empiece justo en un paquete (directo cogido a mitad): 0x47 cada 188 bytes
        val tsAt = (0 until minOf(188, head.size)).firstOrNull { i ->
            (0 until 3).all { k -> i + k * 188 < head.size && head[i + k * 188] == 0x47.toByte() }
        }
        val kind = when {
            head.isEmpty() -> "no envía nada"
            text.startsWith("#EXTM3U") -> "emisión HLS"
            tsAt != null -> "vídeo TS"
            text.startsWith("FLV") -> "vídeo FLV"
            text.length > 8 && text.substring(4, 8) == "ftyp" -> "vídeo MP4"
            text.trimStart().startsWith("<") -> "una página web en vez de vídeo"
            text.trimStart().startsWith("{") || text.trimStart().startsWith("[") -> "un mensaje de datos en vez de vídeo"
            else -> "algo que no es vídeo reconocible"
        }
        // Lo que manda el servidor, tal cual (texto legible y primeros bytes), para saber qué es
        val preview = text.take(90).map { c -> if (c.code in 32..126 || c in "áéíóúñÁÉÍÓÚÑ") c else '·' }.joinToString("")
        val hex = head.take(12).joinToString(" ") { "%02X".format(it) }
        "el servidor envía $kind · $hex · «$preview»"
    } catch (e: HttpException) {
        "el proveedor rechaza la conexión (HTTP ${e.code})"
    } catch (e: java.net.UnknownHostException) {
        "este aparato no encuentra el servidor (DNS): puede ser un bloqueo de la operadora"
    } catch (e: java.net.SocketTimeoutException) {
        "el servidor no contesta (tiempo agotado): puede ser un bloqueo de la operadora o de la red"
    } catch (e: java.net.ConnectException) {
        "no se puede conectar con el servidor: puede ser un bloqueo de la operadora o de la red"
    } catch (e: javax.net.ssl.SSLException) {
        "fallo de conexión segura (${e.message})"
    } catch (e: Exception) {
        "error de conexión (${e.message ?: e.javaClass.simpleName})"
    }

    fun get(url: String, headers: Map<String, String> = emptyMap(), timeout: Int = 20_000): String =
        open("GET", url, headers, timeout) { it.readBytes() }.toString(Charsets.UTF_8)

    fun post(url: String, headers: Map<String, String> = emptyMap(), timeout: Int = 20_000): String =
        open("POST", url, headers, timeout) { it.readBytes() }.toString(Charsets.UTF_8)

    /** Lee la respuesta sin cargarla entera en memoria. */
    fun <T> stream(url: String, headers: Map<String, String> = emptyMap(), timeout: Int = 60_000, body: (InputStream) -> T): T =
        open("GET", url, headers, timeout, body = body)

    fun put(url: String, headers: Map<String, String> = emptyMap(), timeout: Int = 20_000): String =
        open("PUT", url, headers, timeout) { it.readBytes() }.toString(Charsets.UTF_8)

    /** POST con un cuerpo JSON. */
    fun postJson(url: String, json: String, timeout: Int = 20_000): String =
        open("POST", url, mapOf("Content-Type" to "application/json"), timeout, json.toByteArray(Charsets.UTF_8)) { it.readBytes() }
            .toString(Charsets.UTF_8)

    fun download(url: String, file: File, headers: Map<String, String> = emptyMap(), timeout: Int = 90_000) {
        open("GET", url, headers, timeout) { input -> file.outputStream().use { input.copyTo(it) } }
    }

    private fun <T> open(
        method: String,
        url: String,
        headers: Map<String, String>,
        timeout: Int,
        payload: ByteArray? = null,
        body: (InputStream) -> T,
    ): T {
        var u = URL(url)
        repeat(6) {
            val c = u.openConnection() as HttpURLConnection
            c.requestMethod = method
            c.connectTimeout = timeout.coerceAtMost(15_000)
            c.readTimeout = timeout
            c.instanceFollowRedirects = false
            c.setRequestProperty("User-Agent", UA)
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (method == "POST" || method == "PUT") {
                c.doOutput = true
                val bytes = payload ?: ByteArray(0)
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            try {
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location") ?: throw IOException("Redirección sin destino")
                    u = plainIfFakeTls(u, URL(u, loc))
                    return@repeat
                }
                if (code !in 200..299) throw HttpException(code)
                return c.inputStream.use(body)
            } catch (e: javax.net.ssl.SSLException) {
                // Muchos servidores IPTV anuncian https en un puerto que solo habla http
                // ("Unable to parse TLS packet"): se reintenta lo mismo sin cifrar
                if (u.protocol != "https" || u.port == 443 || u.port == -1) throw e
                u = URL("http", u.host, u.port, u.file)
                return@repeat
            } finally {
                c.disconnect()
            }
        }
        throw IOException("Demasiadas redirecciones")
    }

    /**
     * Dirección final de un vídeo IPTV, siguiendo las redirecciones como lo hace la app
     * (y no como los reproductores): si el servidor manda a un https que este aparato no sabe
     * abrir (certificados o TLS que una tele antigua no entiende, o "https" falso en un puerto
     * http), se queda con la versión http, que es la que sí funciona. Si algo falla, la original.
     */
    fun resolve(url: String): String {
        if (!url.startsWith("http")) return url
        var u = URL(url)
        repeat(6) {
            val c = (u.openConnection() as HttpURLConnection)
            try {
                c.instanceFollowRedirects = false
                c.connectTimeout = 8_000
                c.readTimeout = 8_000
                c.setRequestProperty("User-Agent", UA)
                c.setRequestProperty("Range", "bytes=0-0")
                val code = c.responseCode
                if (code in 300..399) {
                    val loc = c.getHeaderField("Location") ?: return u.toString()
                    u = plainIfFakeTls(u, URL(u, loc))
                    return@repeat
                }
                return u.toString()
            } catch (e: javax.net.ssl.SSLException) {
                if (u.protocol != "https") return url
                // El https no se puede abrir aquí: probar lo mismo sin cifrar
                val plain = URL("http", u.host, if (u.port == 443) -1 else u.port, u.file)
                return runCatching {
                    val p = plain.openConnection() as HttpURLConnection
                    p.connectTimeout = 8_000
                    p.readTimeout = 8_000
                    p.setRequestProperty("User-Agent", UA)
                    p.setRequestProperty("Range", "bytes=0-0")
                    val ok = p.responseCode in 200..399
                    p.disconnect()
                    if (ok) plain.toString() else url
                }.getOrDefault(url)
            } catch (e: Exception) {
                return url
            } finally {
                c.disconnect()
            }
        }
        return u.toString()
    }

    /** Redirección de http a https en un puerto que no es el de https (8080, 25461…): se queda en http. */
    private fun plainIfFakeTls(from: URL, to: URL): URL =
        if (from.protocol == "http" && to.protocol == "https" && to.port != -1 && to.port != 443) URL("http", to.host, to.port, to.file)
        else to
}

/** Valor de texto o null (también cuando el JSON trae null o ""). */
fun JSONObject.str(name: String): String? =
    if (isNull(name)) null else optString(name).takeIf { it.isNotEmpty() }

/**
 * Recorre un array JSON enorme de objetos sin cargarlo en memoria, entregando
 * solo los campos indicados (como texto). El mapa se reutiliza: no guardarlo.
 */
fun forEachFlatObject(file: File, fields: Set<String>, onItem: (Map<String, String>) -> Unit) {
    if (!file.exists()) return
    try {
        JsonReader(InputStreamReader(BufferedInputStream(FileInputStream(file), 64 * 1024), Charsets.UTF_8)).use { r ->
            r.isLenient = true
            if (r.peek() != JsonToken.BEGIN_ARRAY) return
            r.beginArray()
            val m = HashMap<String, String>(16)
            while (r.hasNext()) {
                if (r.peek() != JsonToken.BEGIN_OBJECT) {
                    r.skipValue()
                    continue
                }
                m.clear()
                r.beginObject()
                while (r.hasNext()) {
                    val name = r.nextName()
                    if (name in fields) {
                        when (r.peek()) {
                            JsonToken.STRING, JsonToken.NUMBER -> m[name] = r.nextString()
                            JsonToken.BOOLEAN -> m[name] = r.nextBoolean().toString()
                            // Listas de valores simples (p. ej. category_ids: [12, 45]) → "12,45"
                            JsonToken.BEGIN_ARRAY -> {
                                val parts = ArrayList<String>(4)
                                r.beginArray()
                                while (r.hasNext()) {
                                    when (r.peek()) {
                                        JsonToken.STRING, JsonToken.NUMBER -> parts += r.nextString()
                                        else -> r.skipValue()
                                    }
                                }
                                r.endArray()
                                m[name] = parts.joinToString(",")
                            }
                            else -> r.skipValue()
                        }
                    } else {
                        r.skipValue()
                    }
                }
                r.endObject()
                onItem(m)
            }
            r.endArray()
        }
    } catch (e: Exception) {
        // JSON roto o cortado: nos quedamos con lo leído hasta ahí
    }
}

private val HOST = Regex("^https?://[^/]+")
private val TOKEN = Regex("[&?]X-Plex-Token=[^&]*")

/**
 * Clave estable para la caché de imágenes: en Plex la dirección del servidor y el token
 * pueden cambiar, pero la imagen es la misma. Así no se vuelve a descargar.
 */
fun imageKey(url: String): String =
    if ("X-Plex-Token" in url) url.replace(HOST, "plex").replace(TOKEN, "") else url

fun ImageRequest.Builder.stableCache(url: String?) {
    if (url == null) return
    val k = imageKey(url)
    memoryCacheKey(k)
    diskCacheKey(k)
}
