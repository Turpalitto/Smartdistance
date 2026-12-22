package com.remotedroid.core

/** Local limits always take precedence over a remote quality request. */
internal class DeviceQuality {
    private var level = 0
    private var cooldown = 0

    /** Android thermal status (0..6), or null when unavailable. */
    fun sample(thermal: Int?, batterySaver: Boolean): Boolean {
        val wanted = when {
            thermal != null && thermal >= 4 -> 3
            thermal != null && thermal >= 3 -> 2
            batterySaver || (thermal != null && thermal >= 2) -> 1
            else -> 0
        }
        val old = level
        if (wanted > level) {
            level = wanted
            cooldown = 0
        } else if (wanted < level && thermal != null) {
            // Require sustained relief before increasing encoder workload again.
            if (++cooldown >= 20) {
                level--
                cooldown = 0
            }
        } else if (wanted < level && level == 1) {
            // Older Android devices can still leave battery saver.
            if (++cooldown >= 20) { level = 0; cooldown = 0 }
        } else cooldown = 0
        return old != level
    }

    val description: String? get() = when (level) {
        1 -> "Экономия энергии · ограничена нагрузка видео"
        2 -> "Нагрев · видео до 30 FPS"
        3 -> "Высокий нагрев · видео до 15 FPS"
        else -> null
    }

    fun limit(q: Quality): Quality = when (level) {
        1 -> q.copy(kbps = minOf(q.kbps, 6000), scale = maxOf(q.scale, 1.3333334f))
        2 -> q.copy(kbps = minOf(q.kbps, 2000), fps = minOf(q.fps, 30), scale = maxOf(q.scale, 1.5f))
        3 -> q.copy(kbps = minOf(q.kbps, 800), fps = minOf(q.fps, 15), scale = maxOf(q.scale, 2f))
        else -> q
    }
}
