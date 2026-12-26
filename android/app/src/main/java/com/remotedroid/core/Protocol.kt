package com.remotedroid.core

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * Протокол управления поверх WebRTC DataChannel.
 *
 *  - канал "input"   (ordered, reliable)         : всё, кроме MOVE
 *  - канал "pointer" (unordered, maxRetransmits=0): Touch(MOVE) — потеря кадра не страшна, важна свежесть
 *
 * Координаты нормализованы в 0..1 относительно экрана Host, поэтому
 * Controller не зависит от разрешения/ориентации/масштаба потока.
 */
val ProtocolJson = Json {
    classDiscriminator = "t"
    ignoreUnknownKeys = true
    encodeDefaults = false
}

@Serializable
sealed interface Msg

/** Host → Controller сразу после открытия канала. */
@Serializable @SerialName("hello")
data class Hello(val device: String, val sdk: Int, val w: Int, val h: Int, val rotation: Int, val caps: List<String>) : Msg

/** Host → Controller при смене размера/ориентации экрана. */
@Serializable @SerialName("display")
data class DisplayInfo(val w: Int, val h: Int, val rotation: Int) : Msg

object TouchAction { const val DOWN = 0; const val MOVE = 1; const val UP = 2; const val CANCEL = 3 }

@Serializable @SerialName("touch")
data class Touch(val a: Int, val x: Float, val y: Float, val grant: String = "", val sequence: Long = 0) : Msg

/** Щипок/разведение: центр, начальное и конечное расстояние между пальцами (в долях экрана). */
@Serializable @SerialName("pinch")
data class Pinch(val cx: Float, val cy: Float, val from: Float, val to: Float, val ms: Long = 250, val grant: String = "") : Msg

/** Прокрутка колесом/трекпадом: dx, dy в долях экрана. */
@Serializable @SerialName("scroll")
data class Scroll(val x: Float, val y: Float, val dx: Float, val dy: Float, val grant: String = "") : Msg

enum class GlobalAction { BACK, HOME, RECENTS, NOTIFICATIONS, QUICK_SETTINGS, LOCK, SCREENSHOT, POWER_DIALOG }

@Serializable @SerialName("global")
data class Global(val action: GlobalAction, val grant: String = "") : Msg

/** Ввод текста в сфокусированное поле. del = количество символов для удаления перед вставкой. */
@Serializable @SerialName("text")
data class TextInput(val value: String, val del: Int = 0) : Msg

/** Двусторонняя синхронизация буфера обмена. */
@Serializable @SerialName("clip")
data class Clip(val text: String, val seq: Long) : Msg

/** Запрос Controller → Host: прислать текущий буфер обмена. */
@Serializable @SerialName("clip_pull")
data object ClipPull : Msg

/** Controller → Host: профиль качества. Host применяет к RtpSender. */
@Serializable @SerialName("quality")
data class Quality(val kbps: Int, val fps: Int, val scale: Float = 1f) : Msg

/** Controller → Host: гасить физический экран (приватность/экономия), поток при этом идёт. */
@Serializable @SerialName("blackout")
data class Blackout(val on: Boolean) : Msg

@Serializable @SerialName("error")
data class ErrorMsg(val code: String, val text: String) : Msg

@Serializable @SerialName("ping")
data class Ping(val ts: Long) : Msg

@Serializable @SerialName("pong")
data class Pong(val ts: Long) : Msg

fun Msg.encode(): String = ProtocolJson.encodeToString(Msg.serializer(), this)
fun decodeMsg(s: String): Msg? = runCatching { ProtocolJson.decodeFromString(Msg.serializer(), s) }.getOrNull()

// Timing only. No display contents, identifiers or transport addresses.
@Serializable @SerialName("encoder")
data class EncoderTiming(val encodeMs: Int, val queueMs: Int? = null) : Msg

/** Профили качества. */
enum class Profile(val kbps: Int, val fps: Int, val scale: Float) {
    ULTRA(12_000, 60, 1f),
    BALANCED(6_000, 60, 1.3333334f),
    COMPACT(3_500, 60, 1.7777778f),
    SAVER(2_000, 30, 1.5f),
    TEXT(6_000, 30, 1f);

    // Text is a manual preference outside the automatic quality ladder.
    fun automaticStart() = if (this == TEXT) BALANCED else this
}

/** Informational only. Only the host can grant or revoke access. */
@Serializable @SerialName("access")
data class Access(val seconds: Int = 0, val remaining: Int = 0, val grant: String = "") : Msg {
    val label: String get() = if (seconds == 0) "Только просмотр"
        else if (remaining > 0) "Управление · $seconds с · осталось действий $remaining"
        else "Управление · осталось $seconds с"
}
