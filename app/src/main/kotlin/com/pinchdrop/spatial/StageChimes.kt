package com.pinchdrop.spatial

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import java.io.Closeable

/** Short, nonverbal feedback while the wearer is looking at the phone or their palm. */
internal class StageChimes(context: Context) : Closeable {
    private val pool = SoundPool.Builder()
        .setMaxStreams(2)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
        ).build()
    private val corner = pool.load(context, R.raw.pd_corner, 1)
    private val aligned = pool.load(context, R.raw.pd_aligned, 1)
    private val gathered = pool.load(context, R.raw.pd_gathered, 1)
    private val reveal = pool.load(context, R.raw.pd_reveal, 1)

    fun corner() = play(corner)
    fun aligned() = play(aligned)
    fun gathered() = play(gathered)
    fun reveal() = play(reveal)

    private fun play(cue: Int) {
        pool.play(cue, .55f, .55f, 1, 0, 1f)
    }

    override fun close() = pool.release()
}
