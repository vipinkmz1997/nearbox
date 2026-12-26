package app.nearbox.core

import java.io.OutputStream
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Scan to PC: finding a document's corners in a photo and cleaning up the straightened page.
 * Works on ARGB pixel arrays so it runs (and is tested) without Android.
 */
object DocScan {
    enum class Mode { CLEAN, GRAY, COLOR }

    /** Corners TL, TR, BR, BL as x0,y0,x1,y1,... a little inside the image edges. */
    fun defaultQuad(w: Int, h: Int): FloatArray {
        val dx = w * 0.06f
        val dy = h * 0.06f
        return floatArrayOf(dx, dy, w - dx, dy, w - dx, h - dy, dx, h - dy)
    }

    fun luminance(argb: IntArray): IntArray = IntArray(argb.size) { i ->
        val c = argb[i]
        (((c shr 16) and 255) * 299 + ((c shr 8) and 255) * 587 + (c and 255) * 114) / 1000
    }

    private fun blur(g: IntArray, w: Int, h: Int): IntArray {
        val tmp = IntArray(g.size)
        val out = IntArray(g.size)
        for (y in 0 until h) for (x in 0 until w) {
            val a = g[y * w + max(0, x - 1)]; val b = g[y * w + x]; val c = g[y * w + min(w - 1, x + 1)]
            tmp[y * w + x] = (a + b + c) / 3
        }
        for (y in 0 until h) for (x in 0 until w) {
            val a = tmp[max(0, y - 1) * w + x]; val b = tmp[y * w + x]; val c = tmp[min(h - 1, y + 1) * w + x]
            out[y * w + x] = (a + b + c) / 3
        }
        return out
    }

    fun otsu(g: IntArray): Int {
        val hist = IntArray(256)
        g.forEach { hist[it.coerceIn(0, 255)]++ }
        val total = g.size.toDouble()
        var sum = 0.0
        for (i in 0..255) sum += i * hist[i].toDouble()
        var sumB = 0.0; var wB = 0.0; var best = 0.0; var t = 127
        for (i in 0..255) {
            wB += hist[i]
            if (wB == 0.0) continue
            val wF = total - wB
            if (wF == 0.0) break
            sumB += i * hist[i].toDouble()
            val mB = sumB / wB; val mF = (sum - sumB) / wF
            val between = wB * wF * (mB - mF) * (mB - mF)
            if (between > best) { best = between; t = i }
        }
        return t
    }

    private class Blob(val id: Int, var area: Int = 0, var borders: Int = 0)

    /** Connected regions of `mask` (4-neighbour): labels per pixel, and each region's size and edge contacts. */
    private fun blobs(mask: BooleanArray, w: Int, h: Int): Pair<IntArray, List<Blob>> {
        val label = IntArray(w * h)
        val out = ArrayList<Blob>()
        val stack = IntArray(w * h)
        for (start in 0 until w * h) {
            if (!mask[start] || label[start] != 0) continue
            val b = Blob(out.size + 1)
            var sp = 0
            stack[sp++] = start; label[start] = b.id
            var edges = 0
            while (sp > 0) {
                val p = stack[--sp]
                val x = p % w; val y = p / w
                b.area++
                if (x == 0) edges = edges or 1
                if (x == w - 1) edges = edges or 2
                if (y == 0) edges = edges or 4
                if (y == h - 1) edges = edges or 8
                if (x > 0 && mask[p - 1] && label[p - 1] == 0) { label[p - 1] = b.id; stack[sp++] = p - 1 }
                if (x < w - 1 && mask[p + 1] && label[p + 1] == 0) { label[p + 1] = b.id; stack[sp++] = p + 1 }
                if (y > 0 && mask[p - w] && label[p - w] == 0) { label[p - w] = b.id; stack[sp++] = p - w }
                if (y < h - 1 && mask[p + w] && label[p + w] == 0) { label[p + w] = b.id; stack[sp++] = p + w }
            }
            b.borders = Integer.bitCount(edges)
            out.add(b)
        }
        return label to out
    }

    private fun cross(o: FloatArray, a: FloatArray, b: FloatArray) = (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])

    private fun hull(pts: List<FloatArray>): List<FloatArray> {
        val p = pts.sortedWith(compareBy({ it[0] }, { it[1] }))
        if (p.size < 3) return p
        val lower = ArrayList<FloatArray>()
        for (q in p) { while (lower.size >= 2 && cross(lower[lower.size - 2], lower.last(), q) <= 0) lower.removeAt(lower.size - 1); lower.add(q) }
        val upper = ArrayList<FloatArray>()
        for (q in p.asReversed()) { while (upper.size >= 2 && cross(upper[upper.size - 2], upper.last(), q) <= 0) upper.removeAt(upper.size - 1); upper.add(q) }
        lower.removeAt(lower.size - 1); upper.removeAt(upper.size - 1)
        return lower + upper
    }

    fun quadArea(q: FloatArray): Float {
        var a = 0f
        for (i in 0 until 4) { val j = (i + 1) % 4; a += q[i * 2] * q[j * 2 + 1] - q[j * 2] * q[i * 2 + 1] }
        return abs(a) / 2
    }

    /** Puts four corners in the order TL, TR, BR, BL (clockwise on screen, starting top left). */
    fun order(q: FloatArray): FloatArray {
        val cx = (q[0] + q[2] + q[4] + q[6]) / 4; val cy = (q[1] + q[3] + q[5] + q[7]) / 4
        val idx = (0 until 4).sortedBy { atan2(q[it * 2 + 1] - cy, q[it * 2] - cx) } // -pi..pi: TL first-ish, clockwise in y-down
        val firstPos = idx.indices.minBy { q[idx[it] * 2] + q[idx[it] * 2 + 1] }
        return FloatArray(8).also { o -> for (k in 0 until 4) { val i = idx[(firstPos + k) % 4]; o[k * 2] = q[i * 2]; o[k * 2 + 1] = q[i * 2 + 1] } }
    }

    /**
     * Finds the page in a small photo (about 300 to 500 pixels across). Returns corners TL, TR, BR, BL
     * in that image's coordinates, or null when no clear page shape stands out (the screen then
     * starts from [defaultQuad] and the user drags the corners).
     */
    fun detect(argb: IntArray, w: Int, h: Int): FloatArray? {
        if (w < 16 || h < 16) return null
        val g = blur(blur(luminance(argb), w, h), w, h)
        val t = otsu(g)
        val total = w * h
        var best: Pair<FloatArray, Float>? = null
        for (bright in listOf(true, false)) {
            val mask = BooleanArray(total) { if (bright) g[it] > t else g[it] <= t }
            val (label, list) = blobs(mask, w, h)
            for (b in list) {
                if (b.area < total * 0.08 || b.borders >= 3) continue
                val pts = ArrayList<FloatArray>()
                for (y in 0 until h) {
                    var lo = -1; var hi = -1
                    for (x in 0 until w) if (label[y * w + x] == b.id) { if (lo < 0) lo = x; hi = x }
                    if (lo >= 0) { pts.add(floatArrayOf(lo.toFloat(), y.toFloat())); pts.add(floatArrayOf(hi + 1f, y.toFloat())) }
                }
                val hv = hull(pts)
                if (hv.size < 4) continue
                val q = bestQuad(hv)
                val area = quadArea(q)
                // The region should fill most of its quadrilateral (a page, not a blob).
                if (area < total * 0.1 || b.area < area * 0.7) continue
                val score = area * (if (bright) 1f else 0.8f)
                if (best == null || score > best.second) best = q to score
            }
        }
        return best?.first?.let { order(it) }
    }

    /** Largest quadrilateral with corners on the hull: diagonal extremes, then improved corner by corner. */
    private fun bestQuad(hv: List<FloatArray>): FloatArray {
        val pick = intArrayOf(
            hv.indices.minBy { hv[it][0] + hv[it][1] }, hv.indices.maxBy { hv[it][0] - hv[it][1] },
            hv.indices.maxBy { hv[it][0] + hv[it][1] }, hv.indices.minBy { hv[it][0] - hv[it][1] },
        )
        fun quad() = FloatArray(8).also { for (k in 0 until 4) { it[k * 2] = hv[pick[k]][0]; it[k * 2 + 1] = hv[pick[k]][1] } }
        repeat(3) {
            for (k in 0 until 4) {
                var bestI = pick[k]; var bestA = quadArea(quad())
                for (i in hv.indices) {
                    pick[k] = i
                    val a = quadArea(order(quad()))
                    if (a > bestA) { bestA = a; bestI = i }
                }
                pick[k] = bestI
            }
        }
        return quad()
    }

    /** Output size for a page with these corners: the longer of each pair of opposite edges. */
    fun pageSize(q: FloatArray, maxSide: Int = 2400): Pair<Int, Int> {
        fun d(a: Int, b: Int) = hypot(q[a * 2] - q[b * 2], q[a * 2 + 1] - q[b * 2 + 1])
        var w = max(d(0, 1), d(3, 2)); var h = max(d(0, 3), d(1, 2))
        val s = min(1f, maxSide / max(w, h))
        w *= s; h *= s
        return max(1, w.roundToInt()) to max(1, h.roundToInt())
    }

    /**
     * Cleans a straightened page in place. CLEAN evens out shadows and makes the paper white while
     * keeping colour; GRAY does the same in black and white; COLOR leaves the photo as it is.
     */
    fun enhance(argb: IntArray, w: Int, h: Int, mode: Mode) {
        if (mode == Mode.COLOR || w < 2 || h < 2) return
        val lum = luminance(argb)
        // Paper brightness per block: the brightest small cell in each block, then smoothed.
        val block = max(8, max(w, h) / 24)
        val gw = (w + block - 1) / block; val gh = (h + block - 1) / block
        val cell = max(2, block / 4)
        var bg = FloatArray(gw * gh)
        for (by in 0 until gh) for (bx in 0 until gw) {
            var best = 0f
            var cy = by * block
            while (cy < min(h, (by + 1) * block)) {
                var cx = bx * block
                while (cx < min(w, (bx + 1) * block)) {
                    var s = 0; var n = 0
                    for (y in cy until min(h, cy + cell)) for (x in cx until min(w, cx + cell)) { s += lum[y * w + x]; n++ }
                    if (n > 0) best = max(best, s.toFloat() / n)
                    cx += cell
                }
                cy += cell
            }
            bg[by * gw + bx] = best
        }
        repeat(2) {
            val o = FloatArray(bg.size)
            for (y in 0 until gh) for (x in 0 until gw) {
                var s = 0f; var n = 0
                for (yy in max(0, y - 1)..min(gh - 1, y + 1)) for (xx in max(0, x - 1)..min(gw - 1, x + 1)) { s += bg[yy * gw + xx]; n++ }
                o[y * gw + x] = s / n
            }
            bg = o
        }
        val black = 45f; val white = 230f
        for (y in 0 until h) {
            val fy = ((y + 0.5f) / block - 0.5f).coerceIn(0f, (gh - 1).toFloat())
            val y0 = fy.toInt(); val y1 = min(gh - 1, y0 + 1); val ty = fy - y0
            for (x in 0 until w) {
                val fx = ((x + 0.5f) / block - 0.5f).coerceIn(0f, (gw - 1).toFloat())
                val x0 = fx.toInt(); val x1 = min(gw - 1, x0 + 1); val tx = fx - x0
                val b = (bg[y0 * gw + x0] * (1 - tx) + bg[y0 * gw + x1] * tx) * (1 - ty) + (bg[y1 * gw + x0] * (1 - tx) + bg[y1 * gw + x1] * tx) * ty
                val k = 255f / max(b, 40f)
                fun level(v: Float) = ((v * k - black) * 255f / (white - black)).coerceIn(0f, 255f).roundToInt()
                val c = argb[y * w + x]
                argb[y * w + x] = if (mode == Mode.GRAY) {
                    val v = level(lum[y * w + x].toFloat())
                    (0xff shl 24) or (v shl 16) or (v shl 8) or v
                } else {
                    (0xff shl 24) or (level(((c shr 16) and 255).toFloat()) shl 16) or (level(((c shr 8) and 255).toFloat()) shl 8) or level((c and 255).toFloat())
                }
            }
        }
    }
}

/** A minimal PDF writer: one JPEG picture per page, each page sized to its picture (long side A4). */
object Pdf {
    class Page(val jpeg: ByteArray, val width: Int, val height: Int)

    fun write(pages: List<Page>, out: OutputStream) {
        require(pages.isNotEmpty())
        val o = CountingStream(out)
        val offsets = ArrayList<Long>()
        fun obj(n: Int, body: () -> Unit) {
            while (offsets.size < n) offsets.add(0)
            offsets[n - 1] = o.count
            o.text("$n 0 obj\n"); body(); o.text("\nendobj\n")
        }
        o.text("%PDF-1.4\n%\u00e2\u00e3\u00cf\u00d3\n")
        // 1 catalog, 2 page tree, then per page: page, image, content.
        val kids = pages.indices.joinToString(" ") { "${3 + it * 3} 0 R" }
        obj(1) { o.text("<< /Type /Catalog /Pages 2 0 R >>") }
        obj(2) { o.text("<< /Type /Pages /Kids [$kids] /Count ${pages.size} >>") }
        pages.forEachIndexed { i, p ->
            val n = 3 + i * 3
            val scale = 842.0 / max(p.width, p.height)
            val pw = (p.width * scale).roundToInt(); val ph = (p.height * scale).roundToInt()
            obj(n) { o.text("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $pw $ph] /Resources << /XObject << /Im0 ${n + 1} 0 R >> >> /Contents ${n + 2} 0 R >>") }
            obj(n + 1) {
                o.text("<< /Type /XObject /Subtype /Image /Width ${p.width} /Height ${p.height} /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /DCTDecode /Length ${p.jpeg.size} >>\nstream\n")
                o.write(p.jpeg); o.text("\nendstream")
            }
            val content = "q $pw 0 0 $ph 0 0 cm /Im0 Do Q"
            obj(n + 2) { o.text("<< /Length ${content.length} >>\nstream\n$content\nendstream") }
        }
        val xref = o.count
        o.text("xref\n0 ${offsets.size + 1}\n0000000000 65535 f \n")
        offsets.forEach { o.text(String.format("%010d 00000 n \n", it)) }
        o.text("trailer\n<< /Size ${offsets.size + 1} /Root 1 0 R >>\nstartxref\n$xref\n%%EOF\n")
        o.flush()
    }

    private class CountingStream(val out: OutputStream) {
        var count = 0L
        fun write(b: ByteArray) { out.write(b); count += b.size }
        fun text(s: String) = write(s.toByteArray(Charsets.ISO_8859_1))
        fun flush() = out.flush()
    }
}
