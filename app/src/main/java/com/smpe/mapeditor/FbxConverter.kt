package com.smpe.mapeditor

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.zip.Inflater
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Konversi FBX biner (Kaydara, versi 7100-7499 dan 7500+) menjadi OBJ + MTL di memori.
 * Mengikuti logika fbx2obj.py yang sudah diuji: vertex dan face cocok dengan OBJ asli.
 * Transform: Lcl Rotation (XYZ, derajat) dan Lcl Scaling. Scaling 100 dibagi 100 (konvensi cm FBX).
 * Texture belum didukung (tidak ada node Video/Texture yang diambil).
 */
object FbxConverter {

    private class Node(val name: String, val props: List<Any>, val children: List<Node>)

    private class Reader(val d: ByteArray) {
        val bb: ByteBuffer = ByteBuffer.wrap(d).order(ByteOrder.LITTLE_ENDIAN)
        val ver: Int = bb.getInt(23)
        val ps: Int = if (ver >= 7500) 8 else 4
        val nullRec: Int = ps * 3 + 1

        fun readProp(p0: Int): Pair<Any, Int> {
            var p = p0
            val t = d[p].toInt().toChar()
            p += 1
            return when (t) {
                'Y' -> Pair(bb.getShort(p).toDouble(), p + 2)
                'C' -> Pair(d[p].toInt() != 0, p + 1)
                'I' -> Pair(bb.getInt(p).toDouble(), p + 4)
                'F' -> Pair(bb.getFloat(p).toDouble(), p + 4)
                'D' -> Pair(bb.getDouble(p), p + 8)
                'L' -> Pair(bb.getLong(p).toDouble(), p + 8)
                'f', 'd', 'l', 'i', 'b', 'c' -> {
                    val len = bb.getInt(p); val enc = bb.getInt(p + 4); val clen = bb.getInt(p + 8)
                    p += 12
                    var raw = d.copyOfRange(p, p + clen)
                    p += clen
                    if (enc == 1) raw = inflate(raw, len, t)
                    Pair(parseArray(raw, len, t), p)
                }
                'S' -> {
                    val len = bb.getInt(p); p += 4
                    Pair(String(d, p, len, Charsets.ISO_8859_1), p + len)
                }
                'R' -> {
                    val len = bb.getInt(p); p += 4
                    Pair(d.copyOfRange(p, p + len), p + len)
                }
                else -> error("tipe properti FBX '$t' tidak dikenal")
            }
        }

        private fun elemSize(t: Char): Int = when (t) { 'f', 'i' -> 4; 'd', 'l' -> 8; else -> 1 }

        private fun inflate(raw: ByteArray, len: Int, t: Char): ByteArray {
            val want = len * elemSize(t)
            val inf = Inflater()
            inf.setInput(raw)
            val out = ByteArray(want)
            var n = 0
            while (n < want && !inf.finished()) {
                val r = inf.inflate(out, n, want - n)
                if (r == 0 && (inf.needsInput() || inf.needsDictionary())) break
                n += r
            }
            inf.end()
            return out
        }

        private fun parseArray(raw: ByteArray, len: Int, t: Char): DoubleArray {
            val rb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            return DoubleArray(len) { i ->
                when (t) {
                    'f' -> rb.getFloat(i * 4).toDouble()
                    'd' -> rb.getDouble(i * 8)
                    'l' -> rb.getLong(i * 8).toDouble()
                    'i' -> rb.getInt(i * 4).toDouble()
                    else -> (raw[i].toInt() and 0xFF).toDouble()   // 'b' / 'c'
                }
            }
        }

        fun readNode(pos: Int): Pair<Node, Int> {
            val end: Int; val nprop: Int
            var p: Int
            if (ps == 4) {
                end = bb.getInt(pos); nprop = bb.getInt(pos + 4); p = pos + 12
            } else {
                end = bb.getLong(pos).toInt(); nprop = bb.getLong(pos + 8).toInt(); p = pos + 24
            }
            val nlen = d[p].toInt() and 0xFF
            p += 1
            val name = String(d, p, nlen, Charsets.ISO_8859_1)
            p += nlen
            val props = ArrayList<Any>()
            for (i in 0 until nprop) {
                val (v, np) = readProp(p)
                props.add(v); p = np
            }
            val children = ArrayList<Node>()
            while (p < end - nullRec) {
                val (ch, np) = readNode(p)
                children.add(ch); p = np
            }
            return Pair(Node(name, props, children), end)
        }

        fun top(): List<Node> {
            val out = ArrayList<Node>()
            var pos = 27
            while (pos < d.size - nullRec) {
                val (n, np) = readNode(pos)
                if (n.name.isEmpty()) break
                out.add(n)
                pos = np
            }
            return out
        }
    }

    private fun child(n: Node, name: String): List<Node> = n.children.filter { it.name == name }

    /** Properties70: nama -> nilai numerik (indeks 4 dan seterusnya). */
    private fun p70(n: Node): Map<String, List<Double>> {
        val out = HashMap<String, List<Double>>()
        for (c in child(n, "Properties70")) for (pr in c.children) {
            if (pr.name == "P" && pr.props.size >= 5) {
                val nums = pr.props.drop(4).filterIsInstance<Double>()
                out[pr.props[0] as String] = nums
            }
        }
        return out
    }

    private fun f(x: Double): String = String.format(Locale.US, "%.6f", x)

    private fun rotXYZ(deg: List<Double>): Array<DoubleArray> {
        val x = Math.toRadians(deg[0]); val y = Math.toRadians(deg[1]); val z = Math.toRadians(deg[2])
        val cx = cos(x); val sx = sin(x); val cy = cos(y); val sy = sin(y); val cz = cos(z); val sz = sin(z)
        val rx = arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, cx, -sx), doubleArrayOf(0.0, sx, cx))
        val ry = arrayOf(doubleArrayOf(cy, 0.0, sy), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(-sy, 0.0, cy))
        val rz = arrayOf(doubleArrayOf(cz, -sz, 0.0), doubleArrayOf(sz, cz, 0.0), doubleArrayOf(0.0, 0.0, 1.0))
        return mm(rz, mm(ry, rx))   // urutan XYZ: X dulu, lalu Y, lalu Z
    }

    private fun mm(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> =
        Array(3) { i -> DoubleArray(3) { j -> (0 until 3).sumOf { k -> a[i][k] * b[k][j] } } }

    fun convert(bytes: ByteArray): GlbConverter.Result {
        require(bytes.size > 27 && String(bytes, 0, 18, Charsets.ISO_8859_1) == "Kaydara FBX Binary") {
            "Bukan file FBX biner (header Kaydara tidak ada)"
        }
        val rd = Reader(bytes)
        val top = rd.top().associateBy { it.name }
        val objs = top["Objects"] ?: error("FBX tidak punya node Objects")
        val conns = top["Connections"]?.let { child(it, "C") } ?: emptyList()

        // hubungan child -> parent (OO)
        val parentOf = HashMap<Double, Double>()
        for (c in conns) {
            if (c.props.size >= 3 && c.props[0] == "OO") {
                parentOf.putIfAbsent(c.props[1] as Double, c.props[2] as Double)
            }
        }
        val models = HashMap<Double, Node>()
        for (m in child(objs, "Model")) models[m.props[0] as Double] = m

        val mats = HashMap<Double, Pair<String, List<Double>>>()
        for (m in child(objs, "Material")) {
            val name = (m.props[1] as String).substringBefore('\u0000')
            val dc = p70(m)["DiffuseColor"] ?: listOf(0.8, 0.8, 0.8)
            mats[m.props[0] as Double] = Pair(name, dc)
        }

        val log = ArrayList<String>()
        val vLines = ArrayList<String>()
        val vtLines = ArrayList<String>()
        val vnLines = ArrayList<String>()
        val faceGroups = LinkedHashMap<String, MutableList<String>>()
        // Deduplikasi nilai UV dan normal: tanpa ini tiap sudut polygon jadi vertex unik (~60k),
        // sehingga geometry mendekati batas 65535 dan game bisa crash. Setelah dedup ~33k, mirip OBJ asli.
        val vtIndex = HashMap<String, Int>()
        val vnIndex = HashMap<String, Int>()

        for (g in child(objs, "Geometry")) {
            val gid = g.props[0] as Double
            val V = child(g, "Vertices").firstOrNull()?.props?.get(0) as? DoubleArray ?: continue
            val PVI = (child(g, "PolygonVertexIndex").firstOrNull()?.props?.get(0) as? DoubleArray)
                ?.map { it.toInt() }?.toIntArray() ?: continue

            // transform dari Model induk
            val mid = parentOf[gid]
            var M = arrayOf(doubleArrayOf(1.0, 0.0, 0.0), doubleArrayOf(0.0, 1.0, 0.0), doubleArrayOf(0.0, 0.0, 1.0))
            var S = listOf(1.0, 1.0, 1.0)
            var T = listOf(0.0, 0.0, 0.0)
            val model = if (mid != null) models[mid] else null
            if (model != null) {
                val pp = p70(model)
                pp["Lcl Rotation"]?.takeIf { it.size >= 3 }?.let { M = rotXYZ(it) }
                pp["Lcl Scaling"]?.takeIf { it.size >= 3 }?.let { S = it }
                pp["Lcl Translation"]?.takeIf { it.size >= 3 }?.let { T = it }
            }
            // Skala 100 (satuan cm FBX) berarti vertex sudah dalam unit yang benar: dianggap 1.0, sama dengan
            // hasil yang sudah diverifikasi di fbx2obj.py. Nilai lain dipakai apa adanya.
            val sc = S.map { if (kotlin.math.abs(it - 100.0) < 1e-6) { log.add("Skala FBX 100 dianggap satuan cm (vertex tidak diubah)"); 1.0 } else it }

            // polygon: indeks terakhir dalam polygon ditandai negatif (~idx)
            val polys = ArrayList<IntArray>()
            var cur = ArrayList<Int>()
            for (raw in PVI) {
                if (raw < 0) { cur.add(raw.inv()); polys.add(cur.toIntArray()); cur = ArrayList() }
                else cur.add(raw)
            }

            // material: indeks ke daftar material yang terhubung ke Model induk
            val geoMats = conns.filter { it.props.size >= 3 && it.props[0] == "OO" && it.props[2] == mid && mats.containsKey(it.props[1] as Double) }
                .map { it.props[1] as Double }
            val matIdx = IntArray(polys.size)
            child(g, "LayerElementMaterial").firstOrNull()?.let { ml ->
                val mi = child(ml, "Materials").firstOrNull()?.props?.get(0) as? DoubleArray
                val mapping = child(ml, "MappingInformationType").firstOrNull()?.props?.get(0) as? String
                if (mi != null) {
                    if (mapping == "AllSame") { val v = mi[0].toInt(); matIdx.fill(v) }
                    else for (i in polys.indices) if (i < mi.size) matIdx[i] = mi[i].toInt()
                }
            }

            // normal dan UV: nilai per polygon-vertex (direct) atau melalui index
            val ln = child(g, "LayerElementNormal").firstOrNull()
            val nrm = ln?.let { child(it, "Normals").firstOrNull()?.props?.get(0) as? DoubleArray }
            val nIdx = ln?.let { child(it, "NormalsIndex").firstOrNull()?.props?.get(0) as? DoubleArray }
            val ul = child(g, "LayerElementUV").firstOrNull()
            val uv = ul?.let { child(it, "UV").firstOrNull()?.props?.get(0) as? DoubleArray }
            val uIdx = ul?.let { child(it, "UVIndex").firstOrNull()?.props?.get(0) as? DoubleArray }

            // vertex posisi (sudah ditransform, skala FBX dibagi 100 bila perlu)
            val vBase = vLines.size
            for (i in 0 until V.size / 3) {
                val x = V[3 * i] * sc[0]; val y = V[3 * i + 1] * sc[1]; val z = V[3 * i + 2] * sc[2]
                val wx = M[0][0] * x + M[0][1] * y + M[0][2] * z + T[0]
                val wy = M[1][0] * x + M[1][1] * y + M[1][2] * z + T[1]
                val wz = M[2][0] * x + M[2][1] * y + M[2][2] * z + T[2]
                vLines.add("v ${f(wx)} ${f(wy)} ${f(wz)}")
            }

            var k = 0
            for ((pi, poly) in polys.withIndex()) {
                val mi = matIdx[pi]
                val key = if (mi in geoMats.indices) mats[geoMats[mi]]?.first ?: "mat_default" else "mat_default"
                val group = faceGroups.getOrPut(key) { ArrayList() }
                val toks = ArrayList<String>()
                for (vi in poly) {
                    val v = vBase + vi + 1
                    var tok = "$v"
                    if (uv != null) {
                        val ui = if (uIdx != null) uIdx[k].toInt() else k
                        val vtLine = "vt ${f(uv[2 * ui])} ${f(uv[2 * ui + 1])}"   // UV FBX sama dengan konvensi OBJ (tanpa flip)
                        val vtIdx = vtIndex.getOrPut(vtLine) { vtLines.add(vtLine); vtLines.size }
                        tok += "/$vtIdx"
                    }
                    if (nrm != null) {
                        val ni = if (nIdx != null) nIdx[k].toInt() else k
                        var nx = nrm[3 * ni]; var ny = nrm[3 * ni + 1]; var nz = nrm[3 * ni + 2]
                        val tx = M[0][0] * nx + M[0][1] * ny + M[0][2] * nz
                        val ty = M[1][0] * nx + M[1][1] * ny + M[1][2] * nz
                        val tz = M[2][0] * nx + M[2][1] * ny + M[2][2] * nz
                        nx = tx; ny = ty; nz = tz
                        val len = sqrt(nx * nx + ny * ny + nz * nz).takeIf { it > 1e-12 } ?: 1.0
                        val vnLine = "vn ${f(nx / len)} ${f(ny / len)} ${f(nz / len)}"
                        val vnIdx = vnIndex.getOrPut(vnLine) { vnLines.add(vnLine); vnLines.size }
                        tok += (if (uv != null) "/" else "//") + vnIdx
                    }
                    toks.add(tok)
                    k++
                }
                group.add("f " + toks.joinToString(" "))
            }
        }

        val obj = StringBuilder()
        obj.append("mtllib fbx.mtl\n")
        vLines.forEach { obj.append(it).append('\n') }
        vtLines.forEach { obj.append(it).append('\n') }
        vnLines.forEach { obj.append(it).append('\n') }
        for ((key, faces) in faceGroups) {
            obj.append("usemtl ").append(key).append('\n')
            faces.forEach { obj.append(it).append('\n') }
        }

        val mtl = StringBuilder()
        val written = HashSet<String>()
        for ((key, _) in faceGroups) {
            if (!written.add(key)) continue
            val dc = mats.values.firstOrNull { it.first == key }?.second ?: listOf(0.8, 0.8, 0.8)
            mtl.append("newmtl ").append(key).append('\n')
            mtl.append("Kd ").append(f(dc[0])).append(' ').append(f(dc[1])).append(' ').append(f(dc[2])).append("\n\n")
        }
        if (faceGroups.isEmpty()) error("FBX tidak berisi geometry")
        return GlbConverter.Result(obj.toString(), mtl.toString(), emptyMap(), log.distinct())
    }
}
