package com.pixelpro.camera

import android.content.Context
import android.graphics.Matrix
import android.media.MediaMetadataRetriever
import androidx.annotation.OptIn
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.MatrixTransformation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File
import kotlin.math.abs

/**
 * Horizon lock vidéo : pendant l'enregistrement on journalise l'inclinaison du téléphone ;
 * ensuite chaque image est redressée (rotation + zoom de recadrage) avec Media3 Transformer.
 */
@OptIn(UnstableApi::class)
object HorizonVideoProcessor {

    /** Décalage de synchro capteur/vidéo en millisecondes (réglable si l'horizon "traîne"). */
    var syncOffsetMs: Long = 0L

    private class RollTransformation(
        private val samples: List<HorizonSensor.Sample>,
        private val t0Ns: Long,
        private val width: Int,
        private val height: Int
    ) : MatrixTransformation {

        private var lastRoll = 0f

        override fun getMatrix(presentationTimeUs: Long): Matrix {
            val tNs = t0Ns + presentationTimeUs * 1000L + syncOffsetMs * 1_000_000L
            val roll = rollAt(tNs)
            val scale = ImageProcessor.inscribedScale(width, height, roll)

            val m = Matrix()
            // NDC (-1..1, y vers le haut) -> pixels, rotation anti-horaire de +roll, retour NDC, puis zoom.
            m.postScale(width / 2f, height / 2f)
            m.postRotate(roll)
            m.postScale(2f / width, 2f / height)
            m.postScale(1f / scale, 1f / scale)
            return m
        }

        private fun rollAt(tNs: Long): Float {
            if (samples.isEmpty()) return lastRoll
            var lo = 0
            var hi = samples.size - 1
            if (tNs <= samples[0].timestampNs) { lastRoll = samples[0].rollDeg; return lastRoll }
            if (tNs >= samples[hi].timestampNs) { lastRoll = samples[hi].rollDeg; return lastRoll }
            while (hi - lo > 1) {
                val mid = (lo + hi) ushr 1
                if (samples[mid].timestampNs <= tNs) lo = mid else hi = mid
            }
            val a = samples[lo]
            val b = samples[hi]
            val span = (b.timestampNs - a.timestampNs).toFloat()
            val f = if (span > 0) (tNs - a.timestampNs) / span else 0f
            var d = b.rollDeg - a.rollDeg
            // Les valeurs sont dans -45..45 ; un saut > 45° = passage d'un quadrant à l'autre.
            if (abs(d) > 45f) d = 0f
            lastRoll = a.rollDeg + d * f
            return lastRoll
        }
    }

    fun export(
        context: Context,
        input: File,
        output: File,
        samples: List<HorizonSensor.Sample>,
        t0Ns: Long,
        onDone: (Boolean, String?) -> Unit
    ) {
        val r = MediaMetadataRetriever()
        var w: Int
        var h: Int
        var bitrate: Int
        try {
            r.setDataSource(input.absolutePath)
            w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toInt() ?: 1920
            h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toInt() ?: 1080
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toInt() ?: 0
            if (rot == 90 || rot == 270) { val t = w; w = h; h = t }
            bitrate = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toInt() ?: 30_000_000
        } finally {
            r.release()
        }
        bitrate = bitrate.coerceIn(20_000_000, 80_000_000)

        val videoEffects: List<Effect> = listOf(RollTransformation(samples, t0Ns, w, h))
        val edited = EditedMediaItem.Builder(MediaItem.fromUri(android.net.Uri.fromFile(input)))
            .setEffects(Effects(emptyList<AudioProcessor>(), videoEffects))
            .build()

        val encoderFactory = DefaultEncoderFactory.Builder(context)
            .setRequestedVideoEncoderSettings(
                VideoEncoderSettings.Builder().setBitrate(bitrate).build()
            )
            .build()

        val transformer = Transformer.Builder(context)
            .setVideoMimeType(MimeTypes.VIDEO_H265)
            .setEncoderFactory(encoderFactory)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    onDone(true, null)
                }

                override fun onError(
                    composition: Composition,
                    exportResult: ExportResult,
                    exportException: ExportException
                ) {
                    onDone(false, exportException.message)
                }
            })
            .build()

        transformer.start(edited, output.absolutePath)
    }
}
