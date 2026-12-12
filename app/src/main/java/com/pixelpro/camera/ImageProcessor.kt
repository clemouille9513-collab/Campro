package com.pixelpro.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin

/** Réglages de rendu. */
data class Style(
    val name: String,
    val localContrast: Float,   // détail local (0 = aucun)
    val shadowLift: Float,      // ouverture des ombres
    val highlightRecover: Float,// récupération des hautes lumières
    val vibrance: Float,        // saturation intelligente
    val sharpen: Float,         // netteté fine
    val sCurve: Float           // contraste global
) {
    companion object {
        val NATUREL = Style("Naturel", 0.25f, 0.12f, 0.10f, 0.12f, 0.45f, 0.10f)
        val ECLATANT = Style("Éclatant", 0.45f, 0.22f, 0.18f, 0.30f, 0.70f, 0.18f)
        val DETAIL_MAX = Style("Détail max", 0.80f, 0.30f, 0.25f, 0.25f, 1.10f, 0.15f)
        val ALL = listOf(ECLATANT, NATUREL, DETAIL_MAX)
    }
}

object ImageProcessor {

    private val pool = Executors.newFixedThreadPool(Runtime.getRuntime().availableProcessors().coerceIn(2, 8))

    /**
     * Charge le JPEG, applique l'orientation EXIF, le redressement d'horizon éventuel (rotation + recadrage
     * maximal au même ratio), puis le traitement couleur/détails. Retourne le bitmap final.
     */
    fun process(file: File, style: Style?, horizonDeg: Float?): Bitmap {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val src = BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: throw IllegalStateException("Décodage impossible")
        val exif = ExifInterface(file.absolutePath)
        val orientation = exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)

        var exifRot = 0f
        var flipH = false
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> exifRot = 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> exifRot = 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> exifRot = 270f
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> flipH = true
        }

        val swap = exifRot == 90f || exifRot == 270f
        val ow = if (swap) src.height else src.width
        val oh = if (swap) src.width else src.height
        val angle = horizonDeg ?: 0f

        val needsTransform = exifRot != 0f || flipH || abs(angle) > 0.05f
        var bmp = src
        if (needsTransform) {
            val s = if (abs(angle) > 0.05f) inscribedScale(ow, oh, angle) else 1f
            val outW = max(1, (ow * s).toInt())
            val outH = max(1, (oh * s).toInt())
            val m = Matrix()
            m.postTranslate(-src.width / 2f, -src.height / 2f)
            if (flipH) m.postScale(-1f, 1f)
            m.postRotate(exifRot)
            // Redressement : l'image paraît tournée de +angle, on la tourne de -angle.
            m.postRotate(-angle)
            m.postTranslate(outW / 2f, outH / 2f)
            val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
            Canvas(out).drawBitmap(src, m, paint)
            src.recycle()
            bmp = out
        }

        if (style == null) return bmp
        val result = enhance(bmp, style)
        bmp.recycle()
        return result
    }

    /** Facteur de recadrage maximal pour que le rectangle tourné reste plein, ratio conservé. */
    fun inscribedScale(w: Int, h: Int, angleDeg: Float): Float {
        val a = Math.toRadians(abs(angleDeg).toDouble())
        val c = cos(a)
        val s = sin(a)
        val s1 = w / (w * c + h * s)
        val s2 = h / (w * s + h * c)
        return min(1.0, min(s1, s2)).toFloat()
    }

    // ---------------------------------------------------------------------------------------------
    // Traitement : tone mapping local (base/détail) + vibrance + courbe en S + netteté fine
    // ---------------------------------------------------------------------------------------------

    private fun enhance(bmp: Bitmap, st: Style): Bitmap {
        val w = bmp.width
        val h = bmp.height
        val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)

        // 1) Carte basse fréquence de luminance (≈ 1/16), floutée, pour la séparation base/détail.
        val lw = max(8, w / 16)
        val lh = max(8, h / 16)
        val small = Bitmap.createScaledBitmap(bmp, lw, lh, true)
        val sp = IntArray(lw * lh)
        small.getPixels(sp, 0, lw, 0, 0, lw, lh)
        small.recycle()
        var lum = FloatArray(lw * lh) { i ->
            val p = sp[i]
            lumOf((p shr 16 and 255) / 255f, (p shr 8 and 255) / 255f, (p and 255) / 255f)
        }
        repeat(2) { lum = boxBlur(lum, lw, lh) }

        // 2) Traitement par bandes, multi-thread, avec marge de 1 ligne pour la netteté.
        val band = 128
        val tasks = ArrayList<Future<*>>()
        var y0 = 0
        while (y0 < h) {
            val ys = y0
            val ye = min(h, y0 + band)
            tasks.add(pool.submit { processBand(bmp, dst, st, lum, lw, lh, ys, ye) })
            y0 = ye
        }
        tasks.forEach { it.get() }
        return dst
    }

    private fun boxBlur(src: FloatArray, w: Int, h: Int): FloatArray {
        val tmp = FloatArray(src.size)
        val out = FloatArray(src.size)
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (dx in -1..1) s += src[y * w + (x + dx).coerceIn(0, w - 1)]
            tmp[y * w + x] = s / 3f
        }
        for (y in 0 until h) for (x in 0 until w) {
            var s = 0f
            for (dy in -1..1) s += tmp[(y + dy).coerceIn(0, h - 1) * w + x]
            out[y * w + x] = s / 3f
        }
        return out
    }

    private fun lumOf(r: Float, g: Float, b: Float) = 0.2126f * r + 0.7152f * g + 0.0722f * b

    private fun sampleBase(lum: FloatArray, lw: Int, lh: Int, x: Int, y: Int, w: Int, h: Int): Float {
        val fx = (x + 0.5f) * lw / w - 0.5f
        val fy = (y + 0.5f) * lh / h - 0.5f
        val x0 = fx.toInt().coerceIn(0, lw - 1)
        val y0 = fy.toInt().coerceIn(0, lh - 1)
        val x1 = min(lw - 1, x0 + 1)
        val y1 = min(lh - 1, y0 + 1)
        val tx = (fx - x0).coerceIn(0f, 1f)
        val ty = (fy - y0).coerceIn(0f, 1f)
        val a = lum[y0 * lw + x0] * (1 - tx) + lum[y0 * lw + x1] * tx
        val b = lum[y1 * lw + x0] * (1 - tx) + lum[y1 * lw + x1] * tx
        return a * (1 - ty) + b * ty
    }

    private fun processBand(bmp: Bitmap, dst: Bitmap, st: Style, lum: FloatArray, lw: Int, lh: Int, ys: Int, ye: Int) {
        val w = bmp.width
        val h = bmp.height
        val top = max(0, ys - 1)
        val bot = min(h, ye + 1)
        val rows = bot - top
        val px = IntArray(w * rows)
        bmp.getPixels(px, 0, w, 0, top, w, rows)

        // Luminance de la bande (pour la netteté 3x3)
        val l = FloatArray(w * rows)
        for (i in px.indices) {
            val p = px[i]
            l[i] = lumOf((p shr 16 and 255) / 255f, (p shr 8 and 255) / 255f, (p and 255) / 255f)
        }

        val outRows = ye - ys
        val out = IntArray(w * outRows)

        for (y in ys until ye) {
            val ry = y - top
            for (x in 0 until w) {
                val p = px[ry * w + x]
                var r = (p shr 16 and 255) / 255f
                var g = (p shr 8 and 255) / 255f
                var b = (p and 255) / 255f
                val a = p ushr 24
                val lc = l[ry * w + x]

                // Netteté fine (masque flou 3x3 sur la luminance)
                var blur = lc
                if (x > 0 && x < w - 1 && y > 0 && y < h - 1) {
                    blur = (l[ry * w + x - 1] + l[ry * w + x + 1] + l[(ry - 1) * w + x] + l[(ry + 1) * w + x] + 4f * lc) / 8f
                }
                val fine = lc - blur

                // Base / détail local
                val base = sampleBase(lum, lw, lh, x, y, w, h)
                val detail = lc - base
                var baseT = base
                // Ombres ouvertes, hautes lumières récupérées (sur la base seulement)
                baseT += st.shadowLift * (1f - baseT).pow(2f) * 0.5f
                baseT -= st.highlightRecover * baseT.pow(3f) * 0.35f
                var target = baseT + detail * (1f + st.localContrast) + fine * st.sharpen
                // Courbe en S (autour de 0.5)
                target = sCurve(target, st.sCurve)
                target = target.coerceIn(0f, 1f)

                val gain = if (lc > 0.003f) target / lc else 1f
                val gClamped = gain.coerceIn(0.2f, 5f)
                r *= gClamped; g *= gClamped; b *= gClamped

                // Vibrance : plus d'effet sur les couleurs peu saturées
                val mx = max(r, max(g, b))
                val mn = min(r, min(g, b))
                val sat = if (mx > 0.001f) (mx - mn) / mx else 0f
                val boost = 1f + st.vibrance * (1f - sat)
                val lu = lumOf(r, g, b)
                r = lu + (r - lu) * boost
                g = lu + (g - lu) * boost
                b = lu + (b - lu) * boost

                val ri = (r.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val gi = (g.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                val bi = (b.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                out[(y - ys) * w + x] = (a shl 24) or (ri shl 16) or (gi shl 8) or bi
            }
        }
        synchronized(dst) {
            dst.setPixels(out, 0, w, 0, ys, w, outRows)
        }
    }

    private fun sCurve(v: Float, amount: Float): Float {
        val x = v.coerceIn(0f, 1f)
        val s = x * x * (3f - 2f * x) // smoothstep
        return x + (s - x) * amount
    }
}
