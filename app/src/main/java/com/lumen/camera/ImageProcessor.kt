package com.lumen.camera

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RadialGradient
import android.graphics.Shader
import android.graphics.Typeface
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin

enum class Look(val label: String) {
    Original("Original"), Album("Album"), Amber("Amber"), Silver("Silver"), Relic("Relic"),
    Mono("Mono"), Cine("Cine"), Honey("Honey"), Sienna("Sienna"), Arc("Arc")
}

enum class FrameStyle(val label: String) {
    None("None"), Polaroid("Polaroid"), White("White"), Black("Black")
}

enum class Aspect(val label: String, val ratio: Float?) {
    Original("Original", null), Square("1:1", 1f), Portrait45("4:5", 0.8f),
    Portrait34("3:4", 0.75f), Story("9:16", 0.5625f), Wide("16:9", 1.7778f)
}

data class EditState(
    val look: Look = Look.Original,
    val lookStrength: Float = 1f, // 0..1
    val brightness: Float = 0f,   // -1..1
    val contrast: Float = 0f,     // -1..1
    val saturation: Float = 0f,   // -1..1
    val warmth: Float = 0f,       // -1..1
    val vignette: Float = 0f,     // 0..1
    val grain: Float = 0f,        // 0..1
    val sharpen: Float = 0f,      // 0..1
    val straighten: Float = 0f,   // degrees, clockwise
    val aspect: Aspect = Aspect.Original,
    val frame: FrameStyle = FrameStyle.None,
)

object ImageProcessor {

    // ---- Colour -----------------------------------------------------------------------------

    /** Build a matrix from per-channel gain, saturation and contrast. */
    private fun cm(
        r: Float = 1f, g: Float = 1f, b: Float = 1f,
        sat: Float = 1f, contrast: Float = 1f,
        lift: Float = 0f, tintR: Float = 0f, tintB: Float = 0f,
    ): ColorMatrix {
        val m = ColorMatrix()
        m.setSaturation(sat)
        m.postConcat(ColorMatrix(floatArrayOf(
            r, 0f, 0f, 0f, 0f,
            0f, g, 0f, 0f, 0f,
            0f, 0f, b, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )))
        m.postConcat(contrastMatrix(contrast))
        if (lift != 0f || tintR != 0f || tintB != 0f) {
            m.postConcat(ColorMatrix(floatArrayOf(
                1f, 0f, 0f, 0f, lift + tintR,
                0f, 1f, 0f, 0f, lift,
                0f, 0f, 1f, 0f, lift + tintB,
                0f, 0f, 0f, 1f, 0f,
            )))
        }
        return m
    }

    private fun contrastMatrix(c: Float): ColorMatrix {
        val t = 128f * (1f - c)
        return ColorMatrix(floatArrayOf(
            c, 0f, 0f, 0f, t,
            0f, c, 0f, 0f, t,
            0f, 0f, c, 0f, t,
            0f, 0f, 0f, 1f, 0f,
        ))
    }

    private fun lookMatrix(look: Look): ColorMatrix = when (look) {
        Look.Original -> ColorMatrix()
        Look.Album -> cm(r = 1.04f, g = 1.01f, b = 0.95f, sat = 1.05f, contrast = 1.05f)
        Look.Amber -> cm(r = 1.12f, g = 1.03f, b = 0.80f, sat = 1.15f, contrast = 1.08f, tintR = 6f, tintB = -4f)
        Look.Silver -> cm(r = 0.98f, g = 1.0f, b = 1.04f, sat = 0.35f, contrast = 1.15f)
        Look.Relic -> cm(r = 1.05f, g = 1.0f, b = 0.90f, sat = 0.75f, contrast = 0.90f, lift = 14f, tintR = 4f)
        Look.Mono -> cm(sat = 0f, contrast = 1.22f)
        Look.Cine -> cm(r = 0.95f, g = 1.0f, b = 1.07f, sat = 0.8f, contrast = 1.12f)
        Look.Honey -> cm(r = 1.08f, g = 1.02f, b = 0.86f, sat = 1.1f, contrast = 1.04f)
        Look.Sienna -> cm(r = 1.10f, g = 1.0f, b = 0.82f, sat = 0.6f, contrast = 1.06f)
        Look.Arc -> cm(r = 0.96f, g = 1.0f, b = 1.08f, sat = 1.18f, contrast = 1.2f)
    }

    /** Blends a look with identity: 0 = untouched, 1 = full look. */
    private fun lookBlend(look: Look, strength: Float): ColorMatrix {
        val full = lookMatrix(look).array
        val id = ColorMatrix().array
        val t = strength.coerceIn(0f, 1f)
        return ColorMatrix(FloatArray(20) { id[it] * (1f - t) + full[it] * t })
    }

    private fun matrixFor(s: EditState): ColorMatrix {
        val m = ColorMatrix(lookBlend(s.look, s.lookStrength))
        m.postConcat(ColorMatrix().apply { setSaturation(1f + s.saturation) })
        m.postConcat(contrastMatrix(1f + s.contrast * 0.6f))
        val w = s.warmth * 0.15f
        m.postConcat(ColorMatrix(floatArrayOf(
            1f + w, 0f, 0f, 0f, 0f,
            0f, 1f, 0f, 0f, 0f,
            0f, 0f, 1f - w, 0f, 0f,
            0f, 0f, 0f, 1f, 0f,
        )))
        val t = s.brightness * 80f
        m.postConcat(ColorMatrix(floatArrayOf(
            1f, 0f, 0f, 0f, t,
            0f, 1f, 0f, 0f, t,
            0f, 0f, 1f, 0f, t,
            0f, 0f, 0f, 1f, 0f,
        )))
        return m
    }

    // ---- Rendering --------------------------------------------------------------------------

    /** Renders [src] with [s] applied. [caption] is used by the Polaroid frame. */
    fun render(src: Bitmap, s: EditState, caption: List<String>): Bitmap {
        val geo = geometry(src, s)
        val w = geo.width
        val h = geo.height
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)

        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        paint.colorFilter = ColorMatrixColorFilter(matrixFor(s))
        c.drawBitmap(geo, 0f, 0f, paint)
        if (geo !== src) geo.recycle()

        if (s.sharpen > 0f) sharpen(out, s.sharpen)

        if (s.vignette > 0f) {
            val radius = hypot(w.toFloat(), h.toFloat()) / 2f
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val edge = Color.argb((s.vignette * 200).toInt(), 0, 0, 0)
            p.shader = RadialGradient(
                w / 2f, h / 2f, radius,
                intArrayOf(Color.TRANSPARENT, Color.TRANSPARENT, edge),
                floatArrayOf(0f, 0.45f, 1f),
                Shader.TileMode.CLAMP,
            )
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        }

        if (s.grain > 0f) {
            val p = Paint()
            val shader = BitmapShader(noiseTile, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT)
            val scale = max(w, h) / 1400f
            shader.setLocalMatrix(Matrix().apply { setScale(scale, scale) })
            p.shader = shader
            p.alpha = (s.grain * 255).toInt()
            p.xfermode = PorterDuffXfermode(PorterDuff.Mode.OVERLAY)
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)
        }

        return applyFrame(out, s.frame, caption)
    }

    /** Straighten (rotate) and crop to the chosen aspect, zooming just enough to avoid empty corners. */
    private fun geometry(src: Bitmap, s: EditState): Bitmap {
        if (s.straighten == 0f && s.aspect == Aspect.Original) return src
        val sw = src.width.toFloat()
        val sh = src.height.toFloat()
        val a = s.aspect.ratio ?: (sw / sh)
        val ow: Float
        val oh: Float
        if (a > sw / sh) { ow = sw; oh = sw / a } else { oh = sh; ow = sh * a }
        val th = Math.toRadians(abs(s.straighten).toDouble())
        val cs = cos(th).toFloat()
        val sn = sin(th).toFloat()
        val z = max(1f, max((ow * cs + oh * sn) / sw, (ow * sn + oh * cs) / sh))
        val outW = max(1, (ow / z).roundToInt())
        val outH = max(1, (oh / z).roundToInt())
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val m = Matrix()
        m.postTranslate(-sw / 2f, -sh / 2f)
        m.postRotate(s.straighten)
        m.postTranslate(outW / 2f, outH / 2f)
        Canvas(out).drawBitmap(src, m, Paint(Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** 3x3 Laplacian sharpen, in place. [bmp] must be mutable. */
    private fun sharpen(bmp: Bitmap, amount: Float) {
        val w = bmp.width
        val h = bmp.height
        if (w < 3 || h < 3) return
        val src = IntArray(w * h)
        bmp.getPixels(src, 0, w, 0, 0, w, h)
        val dst = src.copyOf()
        val a = amount * 1.1f
        val k = 1f + 4f * a
        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val i = row + x
                val c = src[i]
                val n = src[i - w]
                val so = src[i + w]
                val e = src[i + 1]
                val we = src[i - 1]
                val r = (((c shr 16) and 0xFF) * k - a * (((n shr 16) and 0xFF) + ((so shr 16) and 0xFF) + ((e shr 16) and 0xFF) + ((we shr 16) and 0xFF))).toInt().coerceIn(0, 255)
                val g = (((c shr 8) and 0xFF) * k - a * (((n shr 8) and 0xFF) + ((so shr 8) and 0xFF) + ((e shr 8) and 0xFF) + ((we shr 8) and 0xFF))).toInt().coerceIn(0, 255)
                val b = ((c and 0xFF) * k - a * ((n and 0xFF) + (so and 0xFF) + (e and 0xFF) + (we and 0xFF))).toInt().coerceIn(0, 255)
                dst[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bmp.setPixels(dst, 0, w, 0, 0, w, h)
    }

    /** Stretches levels from the 1st to the 99th luma percentile and adds a little saturation. */
    fun autoEnhance(src: Bitmap, base: EditState): EditState {
        val small = downscale(src, 256)
        val px = IntArray(small.width * small.height)
        small.getPixels(px, 0, small.width, 0, 0, small.width, small.height)
        val hist = IntArray(256)
        for (p in px) {
            val l = (0.299f * ((p shr 16) and 0xFF) + 0.587f * ((p shr 8) and 0xFF) + 0.114f * (p and 0xFF)).toInt().coerceIn(0, 255)
            hist[l]++
        }
        val cut = px.size / 100
        var acc = 0
        var lo = 0
        while (lo < 254 && acc + hist[lo] < cut) { acc += hist[lo]; lo++ }
        acc = 0
        var hi = 255
        while (hi > lo + 1 && acc + hist[hi] < cut) { acc += hist[hi]; hi-- }
        val gain = (255f / max(hi - lo, 40)).coerceIn(1f, 1.6f)
        val contrast = ((gain - 1f) / 0.6f).coerceIn(0f, 1f)
        val g = 1f + contrast * 0.6f
        val t = -g * lo - 128f * (1f - g)
        val brightness = (t / 80f).coerceIn(-0.6f, 0.6f)
        return base.copy(brightness = brightness, contrast = contrast, saturation = max(base.saturation, 0.12f))
    }

    private val noiseTile: Bitmap by lazy {
        val size = 256
        val rnd = Random(42)
        val px = IntArray(size * size) {
            val v = 90 + rnd.nextInt(76) // mid-grey noise so OVERLAY leaves the mean unchanged
            Color.rgb(v, v, v)
        }
        Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }

    private fun applyFrame(img: Bitmap, style: FrameStyle, caption: List<String>): Bitmap {
        if (style == FrameStyle.None) return img
        val w = img.width
        val h = img.height
        val side = (w * if (style == FrameStyle.Polaroid) 0.05f else 0.04f).toInt()
        val top = side
        val bottom = if (style == FrameStyle.Polaroid) (w * 0.20f).toInt() else side
        val bg = when (style) {
            FrameStyle.Black -> Color.BLACK
            FrameStyle.Polaroid -> Color.rgb(250, 248, 243)
            else -> Color.WHITE
        }
        val out = Bitmap.createBitmap(w + 2 * side, h + top + bottom, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(bg)
        c.drawBitmap(img, side.toFloat(), top.toFloat(), null)

        if (style == FrameStyle.Polaroid && caption.isNotEmpty()) {
            val cx = out.width / 2f
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            p.textAlign = Paint.Align.CENTER
            p.color = Color.rgb(70, 70, 70)
            p.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            p.textSize = w * 0.030f
            var y = h + top + bottom * 0.42f
            c.drawText(caption[0], cx, y, p)
            if (caption.size > 1) {
                p.color = Color.rgb(150, 150, 150)
                p.typeface = Typeface.SANS_SERIF
                p.textSize = w * 0.024f
                y += w * 0.045f
                c.drawText(caption[1], cx, y, p)
            }
        }
        return out
    }

    // ---- Helpers ----------------------------------------------------------------------------

    fun downscale(src: Bitmap, maxSide: Int): Bitmap {
        val longest = max(src.width, src.height)
        if (longest <= maxSide) return src
        val f = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(src, (src.width * f).toInt(), (src.height * f).toInt(), true)
    }

    fun loadBitmap(context: Context, uri: Uri, maxSide: Int = 4096): Bitmap? = try {
        val source = ImageDecoder.createSource(context.contentResolver, uri)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = max(info.size.width, info.size.height)
            if (longest > maxSide) {
                val f = maxSide.toFloat() / longest
                decoder.setTargetSize((info.size.width * f).toInt(), (info.size.height * f).toInt())
            }
        }
    } catch (e: Exception) {
        null
    }

    /** Saves to Pictures/Lumen. Returns the new URI or null on failure. */
    fun saveToGallery(context: Context, bmp: Bitmap): Uri? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "LUMEN_$stamp.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/Lumen")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
        return try {
            resolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            null
        }
    }
}
