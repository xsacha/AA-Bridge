package dev.caraalink.video

import android.view.Surface

interface VideoEncoder {
    val width: Int
    val height: Int
    val inputSurface: Surface
    fun start()
    fun requestKeyFrame()
    fun release()
}
