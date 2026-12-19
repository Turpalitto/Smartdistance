package com.remotedroid.core

/** Receiver-side adaptation. A missing measurement is never evidence of spare bandwidth. */
class AutoQuality {
    private var bad = 0
    private var good = 0

    fun sample(profile: Profile, rttMs: Int, lossPct: Float, packets: Long): Profile {
        val congested = rttMs >= 220 || (packets >= 20 && lossPct >= 4f)
        val stable = rttMs in 1..90 && packets >= 20 && lossPct < 1f
        bad = if (congested) bad + 1 else 0
        good = if (stable) good + 1 else 0
        val next = when {
            bad >= 2 -> Profile.SAVER
            good >= 10 && profile == Profile.SAVER -> Profile.BALANCED
            good >= 10 && profile == Profile.BALANCED -> Profile.ULTRA
            else -> return profile
        }
        reset()
        return next
    }

    fun reset() { bad = 0; good = 0 }
}
