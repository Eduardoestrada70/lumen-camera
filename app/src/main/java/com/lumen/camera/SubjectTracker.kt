package com.lumen.camera

import androidx.camera.core.ImageProxy
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Small upright greyscale frame (already rotated, and mirrored for the front camera). */
class LumaFrame(val w: Int, val h: Int, val data: ByteArray) {
    fun at(x: Int, y: Int): Int = data[y * w + x].toInt() and 0xFF
}

/** Subject box in normalised viewfinder coordinates (0..1). */
data class Subject(val cx: Float, val cy: Float, val w: Float, val h: Float, val lost: Boolean)

/** Converts the Y plane of an analysis frame to a ~120px-wide upright luma frame. */
fun ImageProxy.toLuma(mirror: Boolean): LumaFrame {
    val plane = planes[0]
    val buf = plane.buffer
    val rowStride = plane.rowStride
    val pixStride = plane.pixelStride
    val rot = imageInfo.rotationDegrees
    val step = max(1, minOf(width, height) / 120)
    val sw = width / step
    val sh = height / step
    val sideways = rot == 90 || rot == 270
    val uw = if (sideways) sh else sw
    val uh = if (sideways) sw else sh
    val out = ByteArray(uw * uh)
    for (sy in 0 until sh) {
        val rowBase = sy * step * rowStride
        for (sx in 0 until sw) {
            val v = buf.get(rowBase + sx * step * pixStride)
            var u: Int
            val vv: Int
            when (rot) {
                90 -> { u = sh - 1 - sy; vv = sx }
                270 -> { u = sy; vv = sw - 1 - sx }
                180 -> { u = sw - 1 - sx; vv = sh - 1 - sy }
                else -> { u = sx; vv = sy }
            }
            if (mirror) u = uw - 1 - u
            out[vv * uw + u] = v
        }
    }
    return LumaFrame(uw, uh, out)
}

/**
 * Lightweight template tracker. Samples a grid of luma values inside the subject box and,
 * every frame, searches a small window for the best zero-mean SAD match. The sampling grid is
 * scaled by the camera zoom change, so the lock survives the auto-zoom.
 */
class SubjectTracker {
    private val grid = 20
    private var tpl = FloatArray(grid * grid)
    private var tplEnergy = 1f
    private var cx = 0f
    private var cy = 0f
    private var bw = 10f
    private var bh = 10f
    private var tplZoom = 1f
    private var lastZoom = 1f
    private var fw = 1
    private var fh = 1
    private var good = 0
    private var textured = true

    fun lock(frame: LumaFrame, l: Float, t: Float, r: Float, b: Float, zoom: Float): Subject {
        fw = frame.w
        fh = frame.h
        cx = (l + r) / 2f * fw
        cy = (t + b) / 2f * fh
        bw = max(6f, (r - l) * fw)
        bh = max(6f, (b - t) * fh)
        tplZoom = zoom
        lastZoom = zoom
        good = 0
        resample(frame, cx, cy, 1f)
        return Subject(cx / fw, cy / fh, bw / fw, bh / fh, false)
    }

    fun update(frame: LumaFrame, zoom: Float): Subject {
        // Zooming moves the subject away from / towards the centre; predict that first.
        val ratio = zoom / lastZoom
        lastZoom = zoom
        cx = fw / 2f + (cx - fw / 2f) * ratio
        cy = fh / 2f + (cy - fh / 2f) * ratio
        val scale = zoom / tplZoom

        var lost = false
        if (textured) {
            val radius = 12
            val cand = FloatArray(tpl.size)
            var best = Float.MAX_VALUE
            var bx = cx
            var by = cy
            for (dy in -radius..radius) {
                for (dx in -radius..radius) {
                    sample(frame, cx + dx, cy + dy, scale, cand)
                    var sad = 0f
                    for (k in tpl.indices) sad += abs(cand[k] - tpl[k])
                    if (sad < best) { best = sad; bx = cx + dx; by = cy + dy }
                }
            }
            lost = best / tplEnergy > 0.9f
            if (!lost) {
                cx = bx.coerceIn(0f, (fw - 1).toFloat())
                cy = by.coerceIn(0f, (fh - 1).toFloat())
            }
        }

        val subject = Subject(cx / fw, cy / fh, bw * scale / fw, bh * scale / fh, lost)

        if (!lost && textured) {
            good++
            if (good % 10 == 0) {
                // Refresh the template so slow appearance changes don't break the lock.
                bw *= scale
                bh *= scale
                tplZoom = zoom
                resample(frame, cx, cy, 1f)
            }
        }
        return subject
    }

    private fun resample(frame: LumaFrame, x: Float, y: Float, scale: Float) {
        sample(frame, x, y, scale, tpl)
        var e = 0f
        for (v in tpl) e += abs(v)
        tplEnergy = max(e, 1f)
        textured = e / tpl.size > 4f
    }

    private fun sample(f: LumaFrame, x: Float, y: Float, scale: Float, dst: FloatArray) {
        var sum = 0f
        var i = 0
        for (gy in 0 until grid) {
            val py = (y + ((gy + 0.5f) / grid - 0.5f) * bh * scale).roundToInt().coerceIn(0, f.h - 1)
            for (gx in 0 until grid) {
                val px = (x + ((gx + 0.5f) / grid - 0.5f) * bw * scale).roundToInt().coerceIn(0, f.w - 1)
                val v = f.at(px, py).toFloat()
                dst[i++] = v
                sum += v
            }
        }
        val mean = sum / dst.size
        for (k in dst.indices) dst[k] -= mean
    }
}

/** Shared between the UI thread and the analysis thread. */
class LockController {
    private val tracker = SubjectTracker()
    @Volatile var pendingRect: FloatArray? = null
    @Volatile var active = false
    @Volatile var mirror = false
    @Volatile var zoom = 1f
    @Volatile var onSubject: ((Subject) -> Unit)? = null

    fun process(frame: LumaFrame) {
        val p = pendingRect
        val result = if (p != null) {
            pendingRect = null
            tracker.lock(frame, p[0], p[1], p[2], p[3], zoom)
        } else {
            tracker.update(frame, zoom)
        }
        onSubject?.invoke(result)
    }
}
