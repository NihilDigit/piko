@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package dev.piko.ui.ios

import platform.UIKit.UIView

/** Swift owns the decoder and drawable. All calls are on the main thread. */
class IosVlcTrack(val id: Int, val title: String)

interface IosVlcEngine {
    val surface: UIView
    val state: String
    val positionMs: Long
    val durationMs: Long
    val aspect: Float
    val seekable: Boolean
    val audioTracks: List<IosVlcTrack>
    val subtitleTracks: List<IosVlcTrack>
    val selectedAudio: Int
    val selectedSubtitle: Int
    fun play()
    fun pause()
    fun seek(positionMs: Long): Boolean
    fun speed(value: Float)
    fun volume(value: Float)
    fun selectAudio(id: Int)
    fun selectSubtitle(id: Int)
    fun close()
}

interface IosVlcFactory {
    fun create(source: String, local: Boolean): IosVlcEngine?
}

object IosVlcBridge {
    private var factory: IosVlcFactory? = null
    fun registerFactory(factory: IosVlcFactory) { this.factory = factory }
    internal fun create(source: String, local: Boolean) = factory?.create(source, local)
}
