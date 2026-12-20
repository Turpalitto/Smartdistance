package com.remotedroid.core

import com.remotedroid.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.webrtc.PeerConnection
import java.net.URI
import java.util.concurrent.TimeUnit

/** Only the configured WSS origin can issue credentials. Keep them in memory. */
object RelayAccess {
    private val http by lazy {
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(10, TimeUnit.SECONDS).build()
    }
    private class Grant(val until: Long, val username: String, val password: String)
    @Volatile private var grant: Grant? = null
    val expiry get() = grant?.until ?: 0L

    suspend fun exchange(ticket: String) = withContext(Dispatchers.IO) {
        val uri = URI(BuildConfig.SIGNALING_URL)
        require(uri.scheme == "wss" && !uri.host.isNullOrBlank())
        require(ticket.matches(Regex("[A-Za-z0-9_-]{32}")))
        val request = Request.Builder().url("https://${uri.authority}/api/ice")
            .post(ByteArray(0).toRequestBody()).header("Authorization", "Bearer $ticket").build()
        http.newCall(request).execute().use { response ->
            require(response.isSuccessful)
            val json = Json.parseToJsonElement(response.peekBody(8192L).string()).jsonObject
            val until = json.getValue("expiresAt").jsonPrimitive.long
            val now = System.currentTimeMillis() / 1000
            require(until in now + 30..now + 7200)
            val turn = json.getValue("iceServers").jsonArray.first().jsonObject
            val user = turn.getValue("username").jsonPrimitive.content
            val password = turn.getValue("credential").jsonPrimitive.content
            require(user.startsWith("$until:") && password.isNotBlank())
            grant = Grant(until, user, password)
        }
    }

    fun servers(): List<PeerConnection.IceServer> {
        val domain = URI(BuildConfig.SIGNALING_URL).host ?: return emptyList()
        return buildList {
            add(PeerConnection.IceServer.builder("stun:$domain:3478").createIceServer())
            grant?.takeIf { it.until > System.currentTimeMillis() / 1000 }?.let { token ->
                for (transport in listOf("udp", "tcp")) {
                    add(PeerConnection.IceServer.builder("turn:$domain:3478?transport=$transport")
                        .setUsername(token.username).setPassword(token.password).createIceServer())
                }
            }
        }
    }
}
