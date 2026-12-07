package com.smpe.mapeditor

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Konversi GLB (glTF 2.0 biner) menjadi teks OBJ + MTL di memori, supaya pipeline Object Tools
 * yang sudah ada (ObjParser, ObjBuilder, preview) bisa dipakai ulang tanpa diubah.
 * Hanya primitive TRIANGLES. Texture tertanam (bufferView / data URI) diambil sebagai byte gambar.
 */
object GlbConverter {

    class Result(val objText: String, val mtlText: String, val images: Map<String, ByteArray>, val log: List<String>)

    private class Acc(val data: FloatArray, val comps: Int, val count: Int)

    fun convert(bytes: ByteArray): Result {
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(bytes.size >= 12 && bb.getInt(0) == 0x46546C67) { "Bukan file GLB (header glTF tidak ada)" }
        val version = bb.getInt(4)
        require(version == 2) { "GLB versi $version belum didukung (hanya versi 2)" }
        var off = 12
        var json: JSONObject? = null
        var bin: ByteArray = ByteArray(0)
        while (off + 8 <= bytes.size) {
            val len = bb.getInt(off)
            val type = bb.getInt(off + 4)
            val start = off + 8
            when (type) {
                0x4E4F534A -> json = JSONObject(String(bytes, start, len, Charsets.UTF_8))
                0x004E4942 -> bin = bytes.copyOfRange(start, start + len)
            }
            off = start + len
        }
        val j = json ?: error("GLB tidak punya chunk JSON")
        return Builder(j, bin).build()
    }

    private fun f(x: Double): String = String.format(Locale.US, "%.6f", x)

    private class Builder(val j: JSONObject, val bin: ByteArray) {
        val log = ArrayList<String>()
        val images = LinkedHashMap<String, ByteArray>()
        val vLines = ArrayList<String>()
        val vtLines = ArrayList<String>()
        val vnLines = ArrayList<String>()
        val faceBlocks = ArrayList<Pair<String, List<String>>>()
        val usedMats = LinkedHashSet<Int>()

        fun build(): Result {
            val scenes = j.optJSONArray("scenes")
            val nodes = j.optJSONArray("nodes")
            if (scenes != null && scenes.length() > 0 && nodes != null) {
                val sc = scenes.getJSONObject(j.optInt("scene", 0))
                val roots = sc.optJSONArray("nodes")
                if (roots != null) for (i in 0 until roots.length()) visit(roots.getInt(i), ident())
            } else {
                val meshes = j.optJSONArray("meshes")
                if (meshes != null) for (i in 0 until meshes.length()) emitMesh(i, ident())
            }

            val obj = StringBuilder()
            obj.append("mtllib glb.mtl\n")
            vLines.forEach { obj.append(it).append('\n') }
            vtLines.forEach { obj.append(it).append('\n') }
            vnLines.forEach { obj.append(it).append('\n') }
            for ((mat, faces) in faceBlocks) {
                obj.append("usemtl ").append(mat).append('\n')
                faces.forEach { obj.append(it).append('\n') }
            }

            val mtl = StringBuilder()
            for (mi in usedMats) {
                val mat = j.optJSONArray("materials")?.optJSONObject(mi)
                val pbr = mat?.optJSONObject("pbrMetallicRoughness")
                val fac = pbr?.optJSONArray("baseColorFactor")
                val r = fac?.optDouble(0, 1.0) ?: 1.0
                val g = fac?.optDouble(1, 1.0) ?: 1.0
                val b = fac?.optDouble(2, 1.0) ?: 1.0
                mtl.append("newmtl mat").append(mi).append('\n')
                mtl.append("Kd ").append(f(r)).append(' ').append(f(g)).append(' ').append(f(b)).append('\n')
                val key = matTexture(mi)
                if (key != null) mtl.append("map_Kd ").append(key).append(".png\n")
                mtl.append('\n')
            }
            if (usedMats.isEmpty() || faceBlocks.any { it.first == "mat_default" }) {
                mtl.append("newmtl mat_default\nKd 1.000000 1.000000 1.000000\n")
            }
            return Result(obj.toString(), mtl.toString(), images, log)
        }

        fun ident() = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0, 0.0, 1.0)

        fun mul(a: DoubleArray, b: DoubleArray): DoubleArray {
            val r = DoubleArray(16)
            for (c in 0..3) for (row in 0..3) {
                var s = 0.0
                for (k in 0..3) s += a[k * 4 + row] * b[c * 4 + k]
                r[c * 4 + row] = s
            }
            return r
        }

        fun nodeMatrix(n: JSONObject): DoubleArray {
            n.optJSONArray("matrix")?.let { arr -> return DoubleArray(16) { arr.getDouble(it) } }
            val t = n.optJSONArray("translation")?.let { a -> DoubleArray(3) { a.getDouble(it) } } ?: doubleArrayOf(0.0, 0.0, 0.0)
            val q = n.optJSONArray("rotation")?.let { a -> DoubleArray(4) { a.getDouble(it) } } ?: doubleArrayOf(0.0, 0.0, 0.0, 1.0)
            val s = n.optJSONArray("scale")?.let { a -> DoubleArray(3) { a.getDouble(it) } } ?: doubleArrayOf(1.0, 1.0, 1.0)
            val x = q[0]; val y = q[1]; val z = q[2]; val w = q[3]
            val rot = doubleArrayOf(
                1 - 2 * (y * y + z * z), 2 * (x * y + z * w), 2 * (x * z - y * w), 0.0,
                2 * (x * y - z * w), 1 - 2 * (x * x + z * z), 2 * (y * z + x * w), 0.0,
                2 * (x * z + y * w), 2 * (y * z - x * w), 1 - 2 * (x * x + y * y), 0.0,
                0.0, 0.0, 0.0, 1.0
            )
            for (c in 0..2) for (row in 0..2) rot[c * 4 + row] *= s[c]
            rot[12] = t[0]; rot[13] = t[1]; rot[14] = t[2]
            return rot
        }

        fun visit(idx: Int, parent: DoubleArray) {
            val node = j.getJSONArray("nodes").getJSONObject(idx)
            val world = mul(parent, nodeMatrix(node))
            if (node.has("mesh")) emitMesh(node.getInt("mesh"), world)
            node.optJSONArray("children")?.let { ch -> for (i in 0 until ch.length()) visit(ch.getInt(i), world) }
        }

        /** Matriks normal = inverse-transpose dari 3x3 atas. Null jika singular. */
        fun normalMatrix(m: DoubleArray): Array<DoubleArray>? {
            val a = Array(3) { r -> DoubleArray(3) { c -> m[c * 4 + r] } }
            val det = a[0][0] * (a[1][1] * a[2][2] - a[1][2] * a[2][1]) -
                a[0][1] * (a[1][0] * a[2][2] - a[1][2] * a[2][0]) +
                a[0][2] * (a[1][0] * a[2][1] - a[1][1] * a[2][0])
            if (abs(det) < 1e-12) return null
            val inv = Array(3) { DoubleArray(3) }
            inv[0][0] = (a[1][1] * a[2][2] - a[1][2] * a[2][1]) / det
            inv[0][1] = (a[0][2] * a[2][1] - a[0][1] * a[2][2]) / det
            inv[0][2] = (a[0][1] * a[1][2] - a[0][2] * a[1][1]) / det
            inv[1][0] = (a[1][2] * a[2][0] - a[1][0] * a[2][2]) / det
            inv[1][1] = (a[0][0] * a[2][2] - a[0][2] * a[2][0]) / det
            inv[1][2] = (a[0][2] * a[1][0] - a[0][0] * a[1][2]) / det
            inv[2][0] = (a[1][0] * a[2][1] - a[1][1] * a[2][0]) / det
            inv[2][1] = (a[0][1] * a[2][0] - a[0][0] * a[2][1]) / det
            inv[2][2] = (a[0][0] * a[1][1] - a[0][1] * a[1][0]) / det
            return Array(3) { r -> DoubleArray(3) { c -> inv[c][r] } }
        }

        fun readAcc(idx: Int): Acc {
            val a = j.getJSONArray("accessors").getJSONObject(idx)
            val count = a.getInt("count")
            val comps = when (a.getString("type")) {
                "SCALAR" -> 1; "VEC2" -> 2; "VEC3" -> 3; "VEC4" -> 4
                else -> error("tipe accessor ${a.getString("type")} tidak didukung")
            }
            val out = FloatArray(count * comps)
            val bvIdx = a.optInt("bufferView", -1)
            if (bvIdx < 0) return Acc(out, comps, count)
            val bv = j.getJSONArray("bufferViews").getJSONObject(bvIdx)
            val ctype = a.getInt("componentType")
            val normalized = a.optBoolean("normalized", false)
            val compSize = when (ctype) { 5120, 5121 -> 1; 5122, 5123 -> 2; else -> 4 }
            val base = bv.optInt("byteOffset", 0) + a.optInt("byteOffset", 0)
            val stride = bv.optInt("byteStride", compSize * comps)
            val bb = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) for (c in 0 until comps) {
                val p = base + i * stride + c * compSize
                out[i * comps + c] = when (ctype) {
                    5126 -> bb.getFloat(p)
                    5121 -> (bin[p].toInt() and 0xFF).let { if (normalized) it / 255f else it.toFloat() }
                    5120 -> bin[p].toInt().let { if (normalized) maxOf(it / 127f, -1f) else it.toFloat() }
                    5123 -> (bb.getShort(p).toInt() and 0xFFFF).let { if (normalized) it / 65535f else it.toFloat() }
                    5122 -> bb.getShort(p).toInt().let { if (normalized) maxOf(it / 32767f, -1f) else it.toFloat() }
                    else -> 0f
                }
            }
            return Acc(out, comps, count)
        }

        fun readIndices(idx: Int): IntArray {
            val a = j.getJSONArray("accessors").getJSONObject(idx)
            val count = a.getInt("count")
            val bv = j.getJSONArray("bufferViews").getJSONObject(a.getInt("bufferView"))
            val ctype = a.getInt("componentType")
            val compSize = when (ctype) { 5121 -> 1; 5123 -> 2; 5125 -> 4; else -> error("tipe index $ctype tidak didukung") }
            val base = bv.optInt("byteOffset", 0) + a.optInt("byteOffset", 0)
            val bb = ByteBuffer.wrap(bin).order(ByteOrder.LITTLE_ENDIAN)
            return IntArray(count) { i ->
                val p = base + i * compSize
                when (ctype) {
                    5121 -> bin[p].toInt() and 0xFF
                    5123 -> bb.getShort(p).toInt() and 0xFFFF
                    else -> bb.getInt(p)
                }
            }
        }

        fun viewBytes(bvIdx: Int): ByteArray {
            val bv = j.getJSONArray("bufferViews").getJSONObject(bvIdx)
            val off = bv.optInt("byteOffset", 0)
            val len = bv.getInt("byteLength")
            return bin.copyOfRange(off, off + len)
        }

        fun imageKey(src: Int): String? {
            val img = j.optJSONArray("images")?.optJSONObject(src) ?: return null
            val bytes: ByteArray = when {
                img.has("bufferView") -> viewBytes(img.getInt("bufferView"))
                img.has("uri") -> {
                    val uri = img.getString("uri")
                    if (uri.startsWith("data:")) Base64.decode(uri.substringAfter(','), Base64.DEFAULT)
                    else { log.add("Gambar $src memakai file eksternal (${uri}), tidak didukung. Pilih texture manual."); return null }
                }
                else -> return null
            }
            val key = "glbtex$src"
            images[key] = bytes
            return key
        }

        fun matTexture(mi: Int): String? {
            if (mi < 0) return null
            val tex = j.optJSONArray("materials")?.optJSONObject(mi)
                ?.optJSONObject("pbrMetallicRoughness")?.optJSONObject("baseColorTexture") ?: return null
            val ti = tex.optInt("index", -1)
            if (ti < 0) return null
            val src = j.optJSONArray("textures")?.optJSONObject(ti)?.optInt("source", -1) ?: -1
            if (src < 0) return null
            return imageKey(src)
        }

        fun emitMesh(meshIdx: Int, m: DoubleArray) {
            val mesh = j.getJSONArray("meshes").getJSONObject(meshIdx)
            val prims = mesh.getJSONArray("primitives")
            val nm = normalMatrix(m)
            for (pi in 0 until prims.length()) {
                val prim = prims.getJSONObject(pi)
                val mode = prim.optInt("mode", 4)
                if (mode != 4) { log.add("Mesh $meshIdx primitive $pi: mode $mode dilewati (hanya triangle)"); continue }
                val attrs = prim.getJSONObject("attributes")
                if (!attrs.has("POSITION")) { log.add("Mesh $meshIdx primitive $pi tanpa POSITION, dilewati"); continue }

                val pos = readAcc(attrs.getInt("POSITION"))
                val hasN = attrs.has("NORMAL")
                val nrm = if (hasN) readAcc(attrs.getInt("NORMAL")) else null
                val hasUV = attrs.has("TEXCOORD_0")
                val uv = if (hasUV) readAcc(attrs.getInt("TEXCOORD_0")) else null

                val vBase = vLines.size
                val vtBase = vtLines.size
                val vnBase = vnLines.size
                for (i in 0 until pos.count) {
                    val x = pos.data[i * 3].toDouble(); val y = pos.data[i * 3 + 1].toDouble(); val z = pos.data[i * 3 + 2].toDouble()
                    val wx = m[0] * x + m[4] * y + m[8] * z + m[12]
                    val wy = m[1] * x + m[5] * y + m[9] * z + m[13]
                    val wz = m[2] * x + m[6] * y + m[10] * z + m[14]
                    vLines.add("v ${f(wx)} ${f(wy)} ${f(wz)}")
                }
                if (uv != null) for (i in 0 until uv.count) {
                    // glTF UV berawal kiri-atas; OBJ (konvensi Blender) memakai 1 - v
                    vtLines.add("vt ${f(uv.data[i * 2].toDouble())} ${f(1.0 - uv.data[i * 2 + 1].toDouble())}")
                }
                if (nrm != null) for (i in 0 until nrm.count) {
                    var nx = nrm.data[i * 3].toDouble(); var ny = nrm.data[i * 3 + 1].toDouble(); var nz = nrm.data[i * 3 + 2].toDouble()
                    if (nm != null) {
                        val tx = nm[0][0] * nx + nm[0][1] * ny + nm[0][2] * nz
                        val ty = nm[1][0] * nx + nm[1][1] * ny + nm[1][2] * nz
                        val tz = nm[2][0] * nx + nm[2][1] * ny + nm[2][2] * nz
                        nx = tx; ny = ty; nz = tz
                    }
                    val len = sqrt(nx * nx + ny * ny + nz * nz)
                    if (len > 1e-9) { nx /= len; ny /= len; nz /= len }
                    vnLines.add("vn ${f(nx)} ${f(ny)} ${f(nz)}")
                }

                val indices = if (prim.has("indices")) readIndices(prim.getInt("indices")) else IntArray(pos.count) { it }
                val mi = prim.optInt("material", -1)
                if (mi >= 0) usedMats.add(mi)
                val matName = if (mi >= 0) "mat$mi" else "mat_default"

                val faces = ArrayList<String>()
                var t = 0
                while (t + 2 < indices.size) {
                    val corners = intArrayOf(indices[t], indices[t + 1], indices[t + 2])
                    val toks = corners.map { c ->
                        val v = vBase + c + 1
                        val vt = vtBase + c + 1
                        val vn = vnBase + c + 1
                        when {
                            hasUV && nrm != null -> "$v/$vt/$vn"
                            hasUV -> "$v/$vt"
                            nrm != null -> "$v//$vn"
                            else -> "$v"
                        }
                    }
                    faces.add("f " + toks.joinToString(" "))
                    t += 3
                }
                faceBlocks.add(Pair(matName, faces))
            }
        }
    }
}
