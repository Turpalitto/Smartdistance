package com.remotedroid.core

import android.net.Uri
import com.remotedroid.controller.Target
import java.net.NetworkInterface

fun localIpv4(): String? = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback }
        .flatMap { it.inetAddresses.toList() }
        .firstOrNull { !it.isLoopbackAddress && it.isSiteLocalAddress && it.address.size == 4 }
        ?.hostAddress
}.getOrNull()

/** Грубая проверка «в одной /24 подсети» — чтобы выбрать LAN вместо интернета. */
fun sameSubnet(a: String?, b: String?): Boolean =
    a != null && b != null && a.substringBeforeLast('.') == b.substringBeforeLast('.')

/** Содержимое QR / ссылки-приглашения. */
fun validLan(host: String, port: Int): Boolean {
    val parts = host.split('.')
    if (port !in 1..65535 || parts.size != 4 || parts.any {
        val n = it.toIntOrNull()
        n == null || n !in 0..255 || it != n.toString()
    }) return false
    return parts[0] == "10" || (parts[0] == "172" && parts[1].toInt() in 16..31) ||
        (parts[0] == "192" && parts[1] == "168")
}

object Invite {
    fun build(signaling: String, id: String?, pass: String, lan: String?): String =
        Uri.Builder().scheme("remotedroid").authority("c")
            .appendQueryParameter("s", signaling)
            .apply { if (id != null) appendQueryParameter("id", id) }
            .appendQueryParameter("p", pass)
            .apply { if (lan != null) appendQueryParameter("lan", lan) }
            .build().toString()

    /** Выбор маршрута: LAN, если Host в нашей подсети, иначе облако. */
    fun parse(uri: Uri): Target? {
        if (!uri.isHierarchical || uri.scheme != "remotedroid" || uri.host != "c") return null
        val pass = uri.getQueryParameter("p")?.takeIf { it.matches(Regex("[0-9]{6}")) } ?: return null
        val lan = uri.getQueryParameter("lan")
        val id = uri.getQueryParameter("id")?.takeIf { it.matches(Regex("[0-9]{9}")) }
        if (lan != null) {
            val host = lan.substringBefore(':')
            val port = lan.substringAfter(':', LanServer.DEFAULT_PORT.toString()).toIntOrNull() ?: LanServer.DEFAULT_PORT
            if (validLan(host, port) && (id == null || sameSubnet(host, localIpv4()))) return Target.Lan(host, port, pass)
        }
        return id?.let { Target.Cloud(it, pass) }
    }
}
