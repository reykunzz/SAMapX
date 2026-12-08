package com.smpe.mapeditor

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/*
 * Object Tools: OBJ + MTL + texture -> DFF, TXD, COL untuk GTA San Andreas.
 * Layout biner mengikuti parser yang sudah ada di Rw.kt (DFF/TXD) dan
 * gtaLib/col.py DragonFF (COL2). Setiap writer sudah diuji round-trip
 * dengan parser DragonFF.
 */

/** Nama texture yang aman untuk DFF/TXD: huruf kecil, angka, underscore, maks 31 karakter. */
fun texKey(s: String): String = s.lowercase().replace(Regex("[^a-z0-9_]"), "_").take(31)

/** Satu kelompok triangle per material dari OBJ. */
class ObjSub(val mat: String) {
    val pos = ArrayList<FloatArray>()
    val nrm = ArrayList<FloatArray>()
    val uv = ArrayList<FloatArray>()
    val tris = ArrayList<IntArray>()
    val vmap = HashMap<String, Int>()
    // Menandai sudut yang tidak memiliki vn di OBJ agar normal dapat dihitung dari face.
    val nrmMissing = ArrayList<Boolean>()
    /** Nama texture (basename lowercase tanpa ekstensi), null jika tidak ada. */
    var tex: String? = null
}

/** Texture siap tulis: BGRA 8-bit, lebar dan tinggi power of 2. */
class TexImg(val name: String, val w: Int, val h: Int, val bgra: ByteArray)

class BuildOpts(
    val name: String,
    val modelId: Int,
    val yUpToZUp: Boolean,
    val scale: Float,
    val makeTxd: Boolean,
    val makeCol: Boolean
)

class BuildResult(val dff: ByteArray, val txd: ByteArray?, val col: ByteArray?, val log: List<String>)

object ObjParser {

    /** MTL -> (nama material -> basename file map_Kd, atau null). */
    fun parseMtl(text: String): Map<String, String?> {
        val out = HashMap<String, String?>()
        var cur: String? = null
        for (raw in text.lineSequence()) {
            val p = raw.trim().split(Regex("\\s+"))
            if (p.isEmpty() || p[0].isEmpty() || p[0].startsWith("#")) continue
            when (p[0]) {
                "newmtl" -> { cur = p.getOrNull(1); if (cur != null) out[cur] = null }
                "map_Kd" -> if (cur != null) {
                    // Opsi MTL seperti -s/-o/-clamp dapat mendahului nama file; nama file adalah token terakhir.
                    out[cur] = p.last().trim('"', '\'').replace('\\', '/').substringAfterLast('/')
                }
            }
        }
        return out
    }

    /** OBJ -> daftar submesh (satu per usemtl). Face dipecah menjadi triangle (fan). */
    fun parse(text: String): List<ObjSub> {
        val v = ArrayList<FloatArray>()
        val vt = ArrayList<FloatArray>()
        val vn = ArrayList<FloatArray>()
        val subs = LinkedHashMap<String, ObjSub>()
        var cur = subs.getOrPut("default") { ObjSub("default") }

        for (raw in text.lineSequence()) {
            val p = raw.trim().split(Regex("\\s+"))
            if (p.isEmpty() || p[0].isEmpty() || p[0].startsWith("#")) continue
            when (p[0]) {
                "v" -> v.add(floatArrayOf(p[1].toFloat(), p[2].toFloat(), p[3].toFloat()))
                "vt" -> vt.add(floatArrayOf(p[1].toFloat(), p.getOrNull(2)?.toFloat() ?: 0f))
                "vn" -> vn.add(floatArrayOf(p[1].toFloat(), p[2].toFloat(), p[3].toFloat()))
                "usemtl" -> {
                    val n = p.getOrNull(1) ?: "default"
                    cur = subs.getOrPut(n) { ObjSub(n) }
                }
                "f" -> {
                    val refs = ArrayList<IntArray>()
                    for (tok in p.drop(1)) {
                        val parts = tok.split("/")
                        refs.add(
                            intArrayOf(
                                resolve(parts[0], v.size),
                                if (parts.size > 1 && parts[1].isNotEmpty()) resolve(parts[1], vt.size) else -1,
                                if (parts.size > 2 && parts[2].isNotEmpty()) resolve(parts[2], vn.size) else -1
                            )
                        )
                    }
                    // Ear clipping bisa gagal. Jangan buang face: pakai fan sebagai cadangan.
                    val triList = triangulate(refs, v).ifEmpty {
                        (1 until refs.size - 1).map { intArrayOf(0, it, it + 1) }
                    }
                    for (cornerIndices in triList) {
                        val tri = IntArray(3)
                        for (k in 0..2) {
                            val r = refs[cornerIndices[k]]
                            val key = "${r[0]}/${r[1]}/${r[2]}"
                            val existing = cur.vmap[key]
                            tri[k] = if (existing != null) existing else {
                                val idx = cur.pos.size
                                cur.vmap[key] = idx
                                cur.pos.add(v[r[0]])
                                cur.uv.add(if (r[1] >= 0) vt[r[1]] else floatArrayOf(0f, 0f))
                                cur.nrm.add(if (r[2] >= 0) vn[r[2]] else floatArrayOf(0f, 0f, 0f))
                                cur.nrmMissing.add(r[2] < 0)
                                idx
                            }
                        }
                        cur.tris.add(tri)
                    }
                }
            }
        }
        return subs.values.filter { it.tris.isNotEmpty() }
    }

    /** Triangulasi polygon OBJ menggunakan Ear Clipping. */
    private fun triangulate(
        refs: List<IntArray>,
        vertices: List<FloatArray>
    ): List<IntArray> {
        if (refs.size < 3) return emptyList()
        if (refs.size == 3) return listOf(intArrayOf(0, 1, 2))

        // Newell normal untuk menentukan sumbu proyeksi polygon.
        var nx = 0.0
        var ny = 0.0
        var nz = 0.0

        for (i in refs.indices) {
            val a = vertices[refs[i][0]]
            val b = vertices[refs[(i + 1) % refs.size][0]]
            nx += (a[1] - b[1]) * (a[2] + b[2])
            ny += (a[2] - b[2]) * (a[0] + b[0])
            nz += (a[0] - b[0]) * (a[1] + b[1])
        }

        val ax = abs(nx)
        val ay = abs(ny)
        val az = abs(nz)
        if (max(ax, max(ay, az)) < 1e-12) return emptyList()

        val points = refs.map { ref ->
            val p = vertices[ref[0]]
            when {
                ax >= ay && ax >= az -> doubleArrayOf(p[1].toDouble(), p[2].toDouble())
                ay >= az -> doubleArrayOf(p[0].toDouble(), p[2].toDouble())
                else -> doubleArrayOf(p[0].toDouble(), p[1].toDouble())
            }
        }

        fun cross(a: DoubleArray, b: DoubleArray, c: DoubleArray): Double {
            return (b[0] - a[0]) * (c[1] - a[1]) -
                   (b[1] - a[1]) * (c[0] - a[0])
        }

        var area = 0.0
        for (i in points.indices) {
            val a = points[i]
            val b = points[(i + 1) % points.size]
            area += a[0] * b[1] - b[0] * a[1]
        }

        if (abs(area) < 1e-12) return emptyList()
        val orientation = if (area > 0.0) 1.0 else -1.0
        val remaining = points.indices.toMutableList()
        val result = ArrayList<IntArray>()
        val eps = 1e-10

        fun inside(p: DoubleArray, a: DoubleArray, b: DoubleArray, c: DoubleArray): Boolean {
            return cross(a, b, p) * orientation >= -eps &&
                   cross(b, c, p) * orientation >= -eps &&
                   cross(c, a, p) * orientation >= -eps
        }

        var attempts = 0
        while (remaining.size > 3 && attempts < points.size * points.size) {
            var clipped = false

            for (i in remaining.indices) {
                val prev = remaining[(i - 1 + remaining.size) % remaining.size]
                val curr = remaining[i]
                val next = remaining[(i + 1) % remaining.size]

                val a = points[prev]
                val b = points[curr]
                val c = points[next]

                if (cross(a, b, c) * orientation <= eps) continue

                var containsPoint = false
                for (other in remaining) {
                    if (other == prev || other == curr || other == next) continue
                    if (inside(points[other], a, b, c)) {
                        containsPoint = true
                        break
                    }
                }

                if (!containsPoint) {
                    result.add(intArrayOf(prev, curr, next))
                    remaining.removeAt(i)
                    clipped = true
                    break
                }
            }

            if (!clipped) return emptyList()
            attempts++
        }

        if (remaining.size == 3) {
            result.add(intArrayOf(remaining[0], remaining[1], remaining[2]))
        }

        return result
    }

    /** Indeks OBJ 1-based (atau negatif relatif) -> 0-based. */
    private fun resolve(s: String, count: Int): Int {
        val i = s.toInt()
        return if (i > 0) i - 1 else count + i
    }
}

/** Helper biner RenderWare, little endian. */
internal object Bin {
    const val LIB = 0x1803FFFF

    fun buf(n: Int): ByteBuffer = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    fun chunk(type: Int, data: ByteArray): ByteArray {
        val b = buf(12 + data.size)
        b.putInt(type).putInt(data.size).putInt(LIB).put(data)
        return b.array()
    }

    fun ext(): ByteArray = chunk(0x03, ByteArray(0))

    /** String null-terminated, dipad ke kelipatan 4. */
    fun nullPadded(s: String): ByteArray {
        val raw = s.toByteArray(Charsets.US_ASCII)
        val padded = (raw.size + 1 + 3) / 4 * 4
        val b = ByteArray(padded)
        System.arraycopy(raw, 0, b, 0, raw.size)
        return b
    }

    fun strChunk(s: String): ByteArray = chunk(0x02, nullPadded(s))

    /** Field tetap N byte (dipotong / diisi nol). */
    fun fixed(s: String, n: Int): ByteArray {
        val raw = s.toByteArray(Charsets.US_ASCII)
        val b = ByteArray(n)
        System.arraycopy(raw, 0, b, 0, min(raw.size, n - 1))
        return b
    }

    fun cat(parts: List<ByteArray>): ByteArray {
        val o = ByteArrayOutputStream()
        for (p in parts) o.write(p)
        return o.toByteArray()
    }

    fun cat(vararg parts: ByteArray): ByteArray = cat(parts.toList())
}

object DffWriter {

    /** Satu Clump: satu frame (identitas), satu Geometry + Atomic per submesh. */
    fun build(subs: List<ObjSub>, name: String): ByteArray {
        require(subs.isNotEmpty()) { "DFF tidak memiliki geometry" }
        subs.forEachIndexed { index, sub ->
            require(sub.pos.size in 1..65535) { "Geometry $index memiliki ${sub.pos.size} vertex; batas DFF 65535" }
            require(sub.uv.size == sub.pos.size && sub.nrm.size == sub.pos.size) {
                "Geometry $index: jumlah UV/normal tidak sama dengan vertex"
            }
            sub.tris.forEachIndexed { triIndex, tri ->
                require(tri.size == 3 && tri.all { it in sub.pos.indices }) {
                    "Geometry $index triangle $triIndex memiliki indeks vertex tidak valid"
                }
            }
        }
        val fb = Bin.buf(4 + 56)
        fb.putInt(1)
        for (f in floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)) fb.putFloat(f)
        fb.putFloat(0f).putFloat(0f).putFloat(0f)
        fb.putInt(-1).putInt(0)
        val frameName = Bin.chunk(0x253F2FE, Bin.nullPadded(name))
        val frameList = Bin.chunk(
            0x0E,
            Bin.cat(Bin.chunk(0x01, fb.array()), Bin.chunk(0x03, frameName))
        )

        val geos = subs.map { Bin.chunk(0x0F, geometryBody(it)) }
        val geoList = Bin.chunk(
            0x1A,
            Bin.cat(Bin.chunk(0x01, Bin.buf(4).putInt(geos.size).array()), Bin.cat(geos))
        )

        val atomics = subs.indices.map { i ->
            val s = Bin.buf(16).putInt(0).putInt(i).putInt(5).putInt(0).array()
            Bin.chunk(0x14, Bin.cat(Bin.chunk(0x01, s), Bin.ext()))
        }

        val clumpStruct = Bin.buf(12).putInt(subs.size).putInt(0).putInt(0).array()
        val parts = ArrayList<ByteArray>()
        parts.add(Bin.chunk(0x01, clumpStruct))
        parts.add(frameList)
        parts.add(geoList)
        parts.addAll(atomics)
        parts.add(Bin.ext())
        return Bin.chunk(0x10, Bin.cat(parts))
    }

    private fun geometryBody(s: ObjSub): ByteArray {
        val nv = s.pos.size
        val nt = s.tris.size
        // positions | textured | normals | LIGHT (0x20, geometry ikut pencahayaan seperti DFF stok) | 1 set UV
        // positions | textured | normals | LIGHT (0x20) | MODULATE_MATERIAL_COLOR (0x40) | 1 set UV
        // + PRELIT (0x08): vertex color putih opaque, seperti DFF stok
        val flags = 0x02 or 0x04 or 0x08 or 0x10 or 0x20 or 0x40 or (1 shl 16)
        val size = 16 + nv * 4 + nv * 8 + nt * 8 + 16 + 8 + nv * 12 + nv * 12
        val b = Bin.buf(size)
        b.putInt(flags).putInt(nt).putInt(nv).putInt(1)

        // UV: V dibalik (OBJ atas-bawah, RenderWare bawah-atas)
        for (i in 0 until nv) { val w = (-1).toByte(); b.put(w).put(w).put(w).put(w) }   // prelit RGBA putih (255)
        for (i in 0 until nv) {
            b.putFloat(s.uv[i][0])
            b.putFloat(1f - s.uv[i][1])
        }
        // Triangle: {v2, v1, material, v3}
        for (t in s.tris) {
            b.putShort(t[1].toShort())
            b.putShort(t[0].toShort())
            b.putShort(0)
            b.putShort(t[2].toShort())
        }
        // Bounding sphere
        val mn = FloatArray(3) { Float.MAX_VALUE }
        val mx = FloatArray(3) { -Float.MAX_VALUE }
        for (p in s.pos) for (k in 0..2) {
            mn[k] = min(mn[k], p[k])
            mx[k] = max(mx[k], p[k])
        }
        val c = FloatArray(3) { (mn[it] + mx[it]) / 2f }
        var r = 0f
        for (p in s.pos) r = max(r, dist(p, c))
        b.putFloat(c[0]).putFloat(c[1]).putFloat(c[2]).putFloat(r)
        // hasVertices, hasNormals
        b.putInt(1).putInt(1)
        for (p in s.pos) b.putFloat(p[0]).putFloat(p[1]).putFloat(p[2])
        for (n in s.nrm) b.putFloat(n[0]).putFloat(n[1]).putFloat(n[2])

        // Material list (satu material per geometry)
        val tex = s.tex
        val matStruct = Bin.buf(28)
            .putInt(0)
            .put(255.toByte()).put(255.toByte()).put(255.toByte()).put(255.toByte())
            .putInt(1)
            .putInt(if (tex != null) 1 else 0)
            .putFloat(1f).putFloat(0f).putFloat(1f)
            .array()
        val matParts = ArrayList<ByteArray>()
        matParts.add(Bin.chunk(0x01, matStruct))
        if (tex != null) {
            val texStruct = Bin.chunk(0x01, byteArrayOf(2, 1, 0, 0))
            matParts.add(Bin.chunk(0x06, Bin.cat(texStruct, Bin.strChunk(tex), Bin.strChunk(""), Bin.ext())))
        }
        matParts.add(Bin.ext())
        val matListStruct = Bin.chunk(0x01, Bin.buf(8).putInt(1).putInt(-1).array())
        val matList = Bin.chunk(0x08, Bin.cat(matListStruct, Bin.chunk(0x07, Bin.cat(matParts))))

        // Extension: Bin Mesh PLG (0x50E), seperti DFF stok. Layout sama dengan DragonFF write_bin_split:
        // header (isTriStrip, jumlah mesh, total index), lalu per mesh (jumlah index, material), lalu index.
        val nIdx = nt * 3
        val bm = Bin.buf(12 + 8 + nIdx * 4)
        bm.putInt(0).putInt(1).putInt(nIdx)
        bm.putInt(nIdx).putInt(0)
        for (t in s.tris) { bm.putInt(t[0]); bm.putInt(t[1]); bm.putInt(t[2]) }
        val binMesh = Bin.chunk(0x50E, bm.array())
        return Bin.cat(Bin.chunk(0x01, b.array()), matList, Bin.chunk(0x03, binMesh))
    }

    private fun dist(p: FloatArray, c: FloatArray): Float {
        val dx = p[0] - c[0]; val dy = p[1] - c[1]; val dz = p[2] - c[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}

object TxdWriter {

    /** Dictionary TXD D3D9, format A8R8G8B8 tanpa mipmap. */
    fun build(textures: List<TexImg>): ByteArray {
        val natives = textures.map { t ->
            val st = Bin.buf(88 + 4 + t.bgra.size)
            st.putInt(9)                 // platform D3D9
            st.putInt(0x1102)            // filter / addressing
            st.put(Bin.fixed(t.name, 32))
            st.put(ByteArray(32))        // mask
            st.putInt(0x0500)            // raster format: 8888
            st.putInt(21)                // D3DFMT_A8R8G8B8
            st.putShort(t.w.toShort())
            st.putShort(t.h.toShort())
            st.put(32.toByte())          // depth
            st.put(1.toByte())           // jumlah level mipmap
            st.put(4.toByte())           // raster type
            st.put(0.toByte())           // flags
            st.putInt(t.bgra.size)       // ukuran level 0
            st.put(t.bgra)
            Bin.chunk(0x15, Bin.cat(Bin.chunk(0x01, st.array()), Bin.ext()))
        }
        val header = Bin.chunk(0x01, Bin.buf(4).putShort(textures.size.toShort()).putShort(0).array())
        return Bin.chunk(0x16, Bin.cat(listOf(header) + natives + listOf(Bin.ext())))
    }
}

object ColWriter {
    private const val HEADER_END = 108   // 32 (header model) + 40 (bounds) + 36 (header COL2)

    /**
     * COL2 untuk satu model: bounds, satu box pembungkus (opsional), dan mesh face.
     * Setiap block diawali uint32 jumlah item; offset header menunjuk ke jumlah itu.
     */
    fun build(name: String, id: Int, pos: List<FloatArray>, tris: List<IntArray>, withBox: Boolean): ByteArray {
        val mn = FloatArray(3) { Float.MAX_VALUE }
        val mx = FloatArray(3) { -Float.MAX_VALUE }
        for (p in pos) for (k in 0..2) {
            mn[k] = min(mn[k], p[k])
            mx[k] = max(mx[k], p[k])
        }
        val c = FloatArray(3) { (mn[it] + mx[it]) / 2f }
        var r = 0f
        for (p in pos) r = max(r, distance(p, c))

        val body = ByteArrayOutputStream()
        val offs = IntArray(4) // spheres, boxes, verts, faces
        fun block(idx: Int, count: Int, items: ByteArray) {
            offs[idx] = HEADER_END + body.size()
            body.write(Bin.buf(4).putInt(count).array())
            body.write(items)
        }

        // Spheres: tidak dipakai
        block(0, 0, ByteArray(0))

        // Boxes: satu box yang membungkus seluruh mesh
        val boxCount = if (withBox) 1 else 0
        val boxBuf = Bin.buf(28 * boxCount)
        if (withBox) {
            for (k in 0..2) boxBuf.putFloat(mn[k])
            for (k in 0..2) boxBuf.putFloat(mx[k])
            boxBuf.putInt(0) // surface
        }
        block(1, boxCount, boxBuf.array())

        // Vertex (terkompresi: float * 128 sebagai short)
        val vertsOut = if (tris.isEmpty()) emptyList() else pos
        val vb = Bin.buf(vertsOut.size * 6)
        for (p in vertsOut) for (k in 0..2) vb.putShort(quantize(p[k]))
        block(2, vertsOut.size, vb.array())

        // Face
        val fb = Bin.buf(tris.size * 8)
        for (t in tris) {
            fb.putShort(t[0].toShort()).putShort(t[1].toShort()).putShort(t[2].toShort())
            fb.put(0.toByte()).put(0.toByte())
        }
        block(3, tris.size, fb.array())

        val flags = if (withBox || tris.isNotEmpty()) 2 else 0
        val header = Bin.buf(36)
            .putShort(0)
            .putShort(boxCount.toShort())
            .putShort(tris.size.toShort())
            .put(0.toByte())
            .put(0.toByte())          // padding
            .putInt(flags)
            .putInt(offs[0])          // spheres
            .putInt(offs[1])          // boxes
            .putInt(0)                // cones / lines
            .putInt(offs[2])          // vertices
            .putInt(offs[3])          // faces
            .putInt(0)                // triangle planes
        val bounds = Bin.buf(40)
        for (k in 0..2) bounds.putFloat(mn[k])
        for (k in 0..2) bounds.putFloat(mx[k])
        for (k in 0..2) bounds.putFloat(c[k])
        bounds.putFloat(r)

        val payload = Bin.cat(bounds.array(), header.array(), body.toByteArray())
        val head = Bin.buf(32)
            .put("COL2".toByteArray(Charsets.US_ASCII))
            .putInt(payload.size + 24)            // ukuran file - 8
            .put(Bin.fixed(name.lowercase(), 22))
            .putShort(id.toShort())
        return Bin.cat(head.array(), payload)
    }

    private fun quantize(v: Float): Short = Math.round(v * 128f).coerceIn(-32768, 32767).toShort()

    private fun distance(p: FloatArray, c: FloatArray): Float {
        val dx = p[0] - c[0]; val dy = p[1] - c[1]; val dz = p[2] - c[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}

/** Batas vertex per geometry. Di bawah ~21k sudah terbukti aman di game (geometry OBJ yang berjalan). */
const val MAX_VERTS_PER_GEO = 20000

/** Bagi submesh menjadi beberapa bagian bila vertex unik melebihi MAX_VERTS_PER_GEO. */
fun splitSub(s: ObjSub): List<ObjSub> {
    if (s.pos.size <= MAX_VERTS_PER_GEO) return listOf(s)
    val out = ArrayList<ObjSub>()
    var cur = ObjSub(s.mat)
    cur.tex = s.tex
    var map = HashMap<Int, Int>()
    fun flush() {
        if (cur.tris.isNotEmpty()) out.add(cur)
        cur = ObjSub(s.mat)
        cur.tex = s.tex
        map = HashMap()
    }
    for (t in s.tris) {
        val need = t.distinct().count { !map.containsKey(it) }
        if (cur.pos.size + need > MAX_VERTS_PER_GEO) flush()
        val remapped = IntArray(3)
        for (k in 0..2) {
            val old = t[k]
            val idx = map[old] ?: run {
                val n = cur.pos.size
                map[old] = n
                cur.pos.add(s.pos[old])
                cur.nrm.add(s.nrm[old])
                cur.uv.add(s.uv[old])
                cur.nrmMissing.add(s.nrmMissing.getOrElse(old) { false })
                n
            }
            remapped[k] = idx
        }
        cur.tris.add(remapped)
    }
    flush()
    return out
}

/** Normalisasi nama material/tekstur untuk pencocokan otomatis yang konservatif. */
private fun materialStem(value: String): String {
    var s = value.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
        .lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
    s = s.replace(Regex("(^|_)(t|tex|texture)(_|$)"), "_")
        .replace(Regex("(_(bc|basecolor|albedo|diffuse|color|col|d|diff))+$"), "")
        .replace(Regex("_+"), "_").trim('_')
    return s
}

private fun matchTexture(material: String, textureKeys: Set<String>): String? {
    if (textureKeys.isEmpty()) return null
    val m = materialStem(material)
    if (m.isEmpty()) return if (textureKeys.size == 1) textureKeys.first() else null
    val scored = textureKeys.map { key ->
        val k = materialStem(key)
        val score = when {
            k == m -> 1000
            k.endsWith("_$m") || k.startsWith("${m}_") -> 100
            k.contains("_${m}_") -> 90
            else -> {
                val mt = m.split('_').filter { it.length > 2 }.toSet()
                val kt = k.split('_').filter { it.length > 2 }.toSet()
                if (mt.isEmpty()) 0 else (mt intersect kt).size * 10
            }
        }
        key to score
    }.filter { it.second > 0 }.sortedByDescending { it.second }
    if (scored.isEmpty()) return if (textureKeys.size == 1) textureKeys.first() else null
    if (scored.size > 1 && scored[0].second == scored[1].second) return null
    return scored.first().first
}

/** Hitung normal face untuk vertex yang tidak mempunyai vn pada file OBJ. */
private fun recalculateMissingNormals(s: ObjSub) {
    if (s.nrmMissing.none { it }) return
    val sums = Array(s.pos.size) { FloatArray(3) }
    for (tri in s.tris) {
        val a = s.pos[tri[0]]; val b = s.pos[tri[1]]; val c = s.pos[tri[2]]
        val ux = b[0] - a[0]; val uy = b[1] - a[1]; val uz = b[2] - a[2]
        val vx = c[0] - a[0]; val vy = c[1] - a[1]; val vz = c[2] - a[2]
        val nx = uy * vz - uz * vy
        val ny = uz * vx - ux * vz
        val nz = ux * vy - uy * vx
        for (idx in tri) if (s.nrmMissing.getOrElse(idx) { false }) {
            sums[idx][0] += nx; sums[idx][1] += ny; sums[idx][2] += nz
        }
    }
    for (i in s.nrm.indices) if (s.nrmMissing.getOrElse(i) { false }) {
        val n = sums[i]
        val len = sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2])
        s.nrm[i] = if (len > 1e-8f) floatArrayOf(n[0] / len, n[1] / len, n[2] / len)
        else floatArrayOf(0f, 0f, 1f)
    }
}

object ObjBuilder {

    /** Mengubah OBJ (+ MTL dan texture) menjadi DFF, TXD (opsional), dan COL (opsional). */
    fun build(objText: String, mtlText: String?, tex: Map<String, TexImg>, o: BuildOpts, colText: String? = null): BuildResult {
        val log = ArrayList<String>()
        val parsed = ObjParser.parse(objText)
        if (parsed.isEmpty()) throw IllegalArgumentException("OBJ tidak berisi face")
        val subs = parsed.flatMap { splitSub(it) }
        if (subs.size != parsed.size) log.add("Mesh besar dibagi menjadi ${subs.size} bagian (maks $MAX_VERTS_PER_GEO vertex per bagian)")

        val mtl: Map<String, String?> = if (mtlText != null) ObjParser.parseMtl(mtlText) else emptyMap()
        for (s in subs) {
            val declared = mtl[s.mat]?.substringBeforeLast('.')?.let { texKey(it) }
            // Banyak OBJ hasil Blender tidak menulis map_Kd. Coba cocokkan nama material
            // dengan nama file tekstur yang dipilih (contoh redwood.002 -> T_tiled_redwood_bc).
            s.tex = declared?.takeIf { tex.containsKey(it) } ?: matchTexture(s.mat, tex.keys)
            val t = s.tex
            if (t == null) log.add("Material '${s.mat}': tekstur tidak dapat dipetakan; pilih nama file yang sesuai")
            else if (!tex.containsKey(t)) log.add("Material '${s.mat}': texture '$t' belum dipilih, TXD tidak memuatnya")
            else log.add("Material '${s.mat}' -> texture '$t'")
        }

        for (s in subs) {
            recalculateMissingNormals(s)
            for (i in s.pos.indices) s.pos[i] = transform(s.pos[i], o)
            for (i in s.nrm.indices) s.nrm[i] = if (o.yUpToZUp) floatArrayOf(s.nrm[i][0], -s.nrm[i][2], s.nrm[i][1]) else s.nrm[i]
        }

        val dff = DffWriter.build(subs, o.name)

        val used = subs.mapNotNull { it.tex }.distinct().mapNotNull { tex[it] }
        val txd = if (o.makeTxd && used.isNotEmpty()) TxdWriter.build(used) else null
        if (o.makeTxd && used.isEmpty()) log.add("TXD tidak dibuat: tidak ada texture yang dipakai")

        var col: ByteArray? = null
        if (o.makeCol && colText != null) {
            // COL dari file collision terpisah: mesh saja, tanpa kubus pembungkus
            val csubs = ObjParser.parse(colText)
            if (csubs.isEmpty()) throw IllegalArgumentException("File collision tidak berisi face")
            val cpos = ArrayList<FloatArray>()
            val ctris = ArrayList<IntArray>()
            for (s in csubs) {
                val base = cpos.size
                for (p in s.pos) cpos.add(transform(p, o))
                for (t in s.tris) ctris.add(intArrayOf(t[0] + base, t[1] + base, t[2] + base))
            }
            if (cpos.size > 65535) throw IllegalArgumentException("Collision terlalu besar (${cpos.size} vertex, maks 65535). Sederhanakan model collision.")
            if (cpos.any { abs(it[0]) > 255f || abs(it[1]) > 255f || abs(it[2]) > 255f })
                log.add("COL: ada koordinat collision di atas 255 unit, akan dipotong. Kecilkan skala.")
            col = ColWriter.build(o.name, o.modelId, cpos, ctris, withBox = false)
        } else if (o.makeCol) {
            val pos = ArrayList<FloatArray>()
            val tris = ArrayList<IntArray>()
            for (s in subs) {
                val base = pos.size
                pos.addAll(s.pos)
                for (t in s.tris) tris.add(intArrayOf(t[0] + base, t[1] + base, t[2] + base))
            }
            val meshOk = pos.size <= 65535
            if (!meshOk) log.add("COL: mesh terlalu besar (${pos.size} vertex), hanya box collision yang dibuat")
            if (pos.any { abs(it[0]) > 255f || abs(it[1]) > 255f || abs(it[2]) > 255f })
                log.add("COL: ada koordinat di atas 255 unit, akan dipotong. Kecilkan skala.")
            col = ColWriter.build(o.name, o.modelId, pos, if (meshOk) tris else emptyList(), withBox = true)
        }
        return BuildResult(dff, txd, col, log.distinct())
    }

    private fun transform(p: FloatArray, o: BuildOpts): FloatArray {
        val x = p[0] * o.scale
        val y = p[1] * o.scale
        val z = p[2] * o.scale
        return if (o.yUpToZUp) floatArrayOf(x, -z, y) else floatArrayOf(x, y, z)
    }
}
