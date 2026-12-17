package dev.streamshelf.app

import android.graphics.Matrix
import android.os.Build
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MatrixTransformation
import androidx.media3.effect.Presentation
import androidx.media3.common.Effect
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.EncoderSelector
import com.google.common.collect.ImmutableList
import java.util.Locale

/** Force AVC re-encoding even when the source is already AVC. */
@androidx.annotation.OptIn(UnstableApi::class)
internal object FastCompression {
    const val MIME = "video/avc"
    fun bitrate(source: Long?, height: Int): Int {
        val assumed = when { height >= 1080 -> 8_000_000L; height >= 720 -> 4_000_000L; else -> 2_000_000L }
        return ((source?.takeIf { it > 0 } ?: assumed) * 0.85).toLong().coerceIn(500_000, 14_000_000).toInt()
    }
    fun hardware(info: android.media.MediaCodecInfo): Boolean {
        if (Build.VERSION.SDK_INT >= 29) return info.isHardwareAccelerated && !info.isSoftwareOnly
        val name = info.name.lowercase(Locale.ROOT)
        return !name.startsWith("omx.google.") && !name.startsWith("c2.android.") && !name.startsWith("omx.ffmpeg.")
    }
    fun configure(builder: DefaultEncoderFactory.Builder): DefaultEncoderFactory.Builder =
        builder.setVideoEncoderSelector(EncoderSelector { mime ->
            ImmutableList.copyOf(EncoderSelector.DEFAULT.selectEncoderInfos(mime).filter(::hardware))
        })
    fun configureEffects(builder: EditedMediaItem.Builder, fast: Boolean, outputHeight: Int) {
        val effects = mutableListOf<Effect>()
        if (fast) effects.add(object : MatrixTransformation {
            override fun getMatrix(presentationTimeUs: Long): Matrix = Matrix()
            override fun isNoOp(inputWidth: Int, inputHeight: Int): Boolean = false
        })
        if (outputHeight > 0) effects.add(Presentation.createForShortSide(outputHeight))
        if (effects.isNotEmpty()) builder.setEffects(Effects(emptyList(), effects))
    }
    fun forceEncode(builder: EditedMediaItem.Builder) = configureEffects(builder, true, 0)
}
