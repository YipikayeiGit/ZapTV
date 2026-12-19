package com.zap.iptv

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttClient
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Órdenes desde Trackly ("ver en la tele"). Mismo canal que "Ver en compañía": el tema sale de un
 * hash del vínculo con Trackly, así que solo quien tiene ese vínculo puede mandar órdenes a esta tele.
 * Solo funciona con Zap abierta (o en segundo plano) en la tele.
 */
object Remote {
    private const val BROKER = "ssl://broker.emqx.io:8883"
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var client: MqttClient? = null
    private var topic = ""
    private var lastNonce = ""
    private lateinit var app: Context

    fun init(ctx: Context) {
        app = ctx.applicationContext
        start(app)
    }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }

    fun start(ctx: Context) {
        if (!::app.isInitialized) app = ctx.applicationContext
        val link = Trackly.linkId(app) ?: return
        val t = "zaptv/remote/" + sha("zaptv-remote-v1:$link").take(32)
        if (t == topic && client?.isConnected == true) return
        stop()
        topic = t
        io.execute {
            try {
                val cl = MqttClient(BROKER, "zapr-" + UUID.randomUUID().toString().take(12), MemoryPersistence())
                cl.setCallback(object : MqttCallbackExtended {
                    override fun connectComplete(reconnect: Boolean, serverURI: String?) {
                        runCatching { cl.subscribe(t, 0) }
                    }
                    override fun connectionLost(cause: Throwable?) {}
                    override fun deliveryComplete(token: IMqttDeliveryToken?) {}
                    override fun messageArrived(topicName: String?, message: MqttMessage) {
                        if (topicName != t) return
                        val j = runCatching { JSONObject(String(message.payload)) }.getOrNull() ?: return
                        main.post { handle(cl, t, j) }
                    }
                })
                cl.connect(MqttConnectOptions().apply {
                    isCleanSession = true
                    isAutomaticReconnect = true
                    keepAliveInterval = 60
                    connectionTimeout = 10
                })
                client = cl
            } catch (_: Exception) {
                // Sin conexión: se reintenta al volver a la app
            }
        }
    }

    fun stop() {
        val cl = client ?: return
        client = null
        topic = ""
        io.execute { runCatching { cl.disconnect(1_000) }; runCatching { cl.close() } }
    }

    /** Al volver a la app, por si se perdió la conexión. */
    fun ensure(ctx: Context) {
        if (Trackly.linked(ctx) && client?.isConnected != true) start(ctx)
    }

    private fun ack(cl: MqttClient, t: String, nonce: String, ok: Boolean, msg: String, title: String = "") {
        val j = JSONObject().put("nonce", nonce).put("ok", ok).put("msg", msg).put("title", title)
        io.execute { runCatching { if (cl.isConnected) cl.publish("$t/ack", MqttMessage(j.toString().toByteArray()).apply { qos = 0 }) } }
    }

    private fun handle(cl: MqttClient, t: String, j: JSONObject) {
        if (j.optString("cmd") != "play") return
        val nonce = j.optString("nonce")
        if (nonce.isBlank() || nonce == lastNonce) return
        lastNonce = nonce
        val title = j.optString("title")
        val found = Trackly.find(j.optString("type"), j.optInt("tmdbId").takeIf { it > 0 }, title, j.optInt("year").takeIf { it > 0 })
        if (found == null) {
            ack(cl, t, nonce, false, "«$title» no está en las fuentes de esta tele.")
            return
        }
        ack(cl, t, nonce, true, "", found.title)
        Playback.selected = found
        app.startActivity(
            Intent(app, DetailActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(DetailActivity.EXTRA_REMOTE_PLAY, true),
        )
        Toast.makeText(app, "📱 Desde Trackly: ${found.title}", Toast.LENGTH_LONG).show()
    }
}
