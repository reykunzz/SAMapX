package com.smpe.mapeditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.viewinterop.AndroidView
import android.opengl.GLSurfaceView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Layar Object Tools: OBJ + MTL + texture menjadi DFF, TXD, dan COL, dengan pratinjau. */
@Composable
fun ObjToolsScreen(game: GameData?, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme

    var objName by remember { mutableStateOf("") }
    var objText by remember { mutableStateOf<String?>(null) }
    var mtlName by remember { mutableStateOf("") }
    var mtlText by remember { mutableStateOf<String?>(null) }
    var embedTex by remember { mutableStateOf<Map<String, ByteArray>>(emptyMap()) }
    var glbLoaded by remember { mutableStateOf(false) }
    var texUris by remember { mutableStateOf<List<Pair<String, Uri>>>(emptyList()) }
    var modelName by remember { mutableStateOf("") }
    var idText by remember { mutableStateOf("") }
    var scaleText by remember { mutableStateOf("1") }
    var yUp by remember { mutableStateOf(true) }
    var makeTxd by remember { mutableStateOf(true) }
    var makeCol by remember { mutableStateOf(true) }
    var colFromFile by remember { mutableStateOf(false) }
    var colObjText by remember { mutableStateOf<String?>(null) }
    var colObjName by remember { mutableStateOf("") }
    var whiteAlpha by remember { mutableStateOf(false) }
    var whiteThr by remember { mutableStateOf("245") }
    val whiteKey: Int? = if (whiteAlpha) (whiteThr.toIntOrNull() ?: 245).coerceIn(1, 255) else null
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var gl3d by remember { mutableStateOf<GlScene?>(null) }

    // Pratinjau 3D harus dibangun ulang jika file atau pengaturan berubah.
    LaunchedEffect(objText, yUp, scaleText, texUris) { gl3d = null }

    /** Bangun DFF+TXD di memori, daftarkan ke game (tanpa menulis file), lalu tampilkan di viewer GL dengan gizmo. */
    fun launchPreview3d() {
        val text = objText
        val g = game
        if (text == null || g == null) return
        scope.launch {
            busy = true
            status = I18n.t("Membangun pratinjau 3D...")
            val opts = BuildOpts("objtoolprev", 0, yUp, scaleText.toFloatOrNull() ?: 1f, makeTxd, false)
            val textures = texUris
            val embedded = embedTex
            val mtl = mtlText
            val res = withContext(Dispatchers.IO) {
                runCatching {
                    val map = (textures.mapNotNull { (k, u) -> decodeTex(ctx, u, k, whiteKey) } +
                        embedded.mapNotNull { (k, b) -> decodeTexBytes(k, b, whiteKey) }).associateBy { it.name }
                    val r = ObjBuilder.build(text, mtl, map, opts)
                    check(g.importModel("objtoolprev", r.dff, r.txd)) { I18n.t("DFF tidak terbaca oleh parser") }
                    g.loadModel("objtoolprev") ?: error(I18n.t("Model tidak termuat"))
                }
            }
            res.fold(
                onSuccess = { md ->
                    val scene = GlScene(g)
                    scene.scene = listOf(SceneObj(0, Obj(0, "objtoolprev", 0, 0f, 0f, 0f, 0f, 0f, 0f, 1f, null)))
                    scene.sel = 0
                    scene.editShow = true
                    scene.gridOn = true
                    scene.tx = (md.min[0] + md.max[0]) / 2f
                    scene.ty = (md.min[1] + md.max[1]) / 2f
                    scene.tz = (md.min[2] + md.max[2]) / 2f
                    val dx = md.max[0] - md.min[0]
                    val dy = md.max[1] - md.min[1]
                    val dz = md.max[2] - md.min[2]
                    val radius = sqrt(dx * dx + dy * dy + dz * dz) / 2f
                    scene.dist = max(radius * 2.6f, 2f)
                    gl3d = scene
                    status = I18n.t("Pratinjau 3D siap. Geser untuk memutar, cubit untuk zoom.")
                },
                onFailure = { e -> status = I18n.t("Gagal pratinjau 3D") + ": " + (e.message ?: e.javaClass.simpleName) }
            )
            busy = false
        }
    }

    val preview by produceState<PreviewMesh?>(null, objText, yUp, scaleText) {
        val text = objText
        value = if (text == null) null
        else withContext(Dispatchers.Default) { buildPreview(text, yUp, scaleText.toFloatOrNull() ?: 1f) }
    }

    val pickObj = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u: Uri? ->
        if (u != null) scope.launch {
            val name = nameOf(ctx, u)
            if (name.lowercase().endsWith(".glb") || name.lowercase().endsWith(".fbx")) {
                val res = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = ctx.contentResolver.openInputStream(u)?.use { it.readBytes() } ?: error("file tidak bisa dibuka")
                        convertModel(name, bytes)
                    }
                }
                res.fold(
                    onSuccess = { r ->
                        objText = r.objText
                        mtlText = r.mtlText
                        mtlName = I18n.t("dari GLB")
                        embedTex = r.images
                        glbLoaded = true
                        objName = name
                        if (modelName.isBlank()) modelName = cleanName(name.substringBeforeLast('.'))
                        status = (listOf(I18n.t("GLB dibaca") + ": " + name) + r.log).joinToString("\n")
                    },
                    onFailure = { e -> status = I18n.t("Gagal membaca file GLB") + ": " + (e.message ?: e.javaClass.simpleName) }
                )
            } else {
                val text = withContext(Dispatchers.IO) {
                    runCatching { ctx.contentResolver.openInputStream(u)?.bufferedReader()?.use { it.readText() } }.getOrNull()
                }
                if (text == null) status = I18n.t("Gagal membaca file OBJ.")
                else {
                    objText = text
                    if (glbLoaded) { mtlText = null; mtlName = ""; glbLoaded = false }
                    embedTex = emptyMap()
                    objName = name
                    if (modelName.isBlank()) modelName = cleanName(objName.substringBeforeLast('.'))
                    status = I18n.t("OBJ dibaca") + ": " + objName
                }
            }
        }
    }

    val pickMtl = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u: Uri? ->
        if (u != null) scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(u)?.bufferedReader()?.use { it.readText() } }.getOrNull()
            }
            if (text == null) status = I18n.t("Gagal membaca file MTL.")
            else {
                mtlText = text
                mtlName = nameOf(ctx, u)
                status = I18n.t("MTL dibaca") + ": " + mtlName
            }
        }
    }

    val pickTex = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { list: List<Uri> ->
        if (list.isNotEmpty()) {
            texUris = list.map { texKey(nameOf(ctx, it).substringBeforeLast('.')) to it }
            status = I18n.t("Texture dipilih") + ": " + texUris.size
        }
    }

    val pickColObj = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u: Uri? ->
        if (u != null) scope.launch {
            val name = nameOf(ctx, u)
            val text: String? = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = ctx.contentResolver.openInputStream(u)?.use { it.readBytes() } ?: error("file tidak bisa dibuka")
                    if (name.lowercase().endsWith(".glb") || name.lowercase().endsWith(".fbx")) convertModel(name, bytes).objText
                    else String(bytes, Charsets.UTF_8)
                }.getOrNull()
            }
            if (text == null) status = I18n.t("Gagal membaca file collision.")
            else {
                colObjText = text
                colObjName = name
                status = I18n.t("Collision dibaca") + ": " + name
            }
        }
    }

    val pickOut = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree: Uri? ->
        val text = objText
        if (tree != null && text != null) scope.launch {
            busy = true
            status = I18n.t("Membangun file...")
            val name = cleanName(modelName)
            val id = idText.toIntOrNull() ?: 0
            val scale = scaleText.toFloatOrNull() ?: 1f
            val opts = BuildOpts(name, id, yUp, scale, makeTxd, makeCol)
            val colSrc = if (colFromFile) colObjText else null
            val textures = texUris
            val embedded = embedTex
            val mtl = mtlText
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val map = (textures.mapNotNull { (k, u) -> decodeTex(ctx, u, k, whiteKey) } +
                        embedded.mapNotNull { (k, b) -> decodeTexBytes(k, b, whiteKey) }).associateBy { it.name }
                    val r = ObjBuilder.build(text, mtl, map, opts, colSrc)
                    val written = writeOut(ctx, tree, name, r)
                    Pair(r, written)
                }
            }
            result.fold(
                onSuccess = { (r, written) ->
                    val lines = ArrayList<String>()
                    lines.add(I18n.t("Berhasil. File tersimpan") + ": " + written.joinToString(", "))
                    lines.addAll(r.log)
                    status = lines.joinToString("\n")
                },
                onFailure = { e -> status = I18n.t("Gagal") + ": " + (e.message ?: e.javaClass.simpleName) }
            )
            busy = false
        }
    }

    val idValue = idText.toIntOrNull()
    val idOk = idValue != null && idValue in 1..19999
    val nameClean = cleanName(modelName)
    val nameOk = nameClean.isNotEmpty()
    val idTakenNow = idValue != null && game?.idTaken(idValue) == true
    val nameTakenNow = nameOk && game?.nameTaken(nameClean) == true
    val canBuild = objText != null && nameOk && idOk && !idTakenNow && !busy && (!colFromFile || colObjText != null)

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(listOf(cs.primary.copy(alpha = 0.30f), Color(0xE6071327), cs.primary.copy(alpha = 0.26f)))
            )
        ) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        I18n.t("Object Tools"), Modifier.weight(1f),
                        style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold
                    )
                    TextButton(onClick = onClose) { Text(I18n.t("Tutup")) }
                }
                Text(
                    I18n.t("Ubah model OBJ + texture menjadi DFF, TXD, dan COL. Pakai ID di bawah 20000."),
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                )

                Card(Modifier.fillMaxWidth().border(1.dp, cs.outline.copy(alpha = 0.72f), RoundedCornerShape(20.dp)), shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = cs.surfaceVariant)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(I18n.t("Pratinjau model"), fontWeight = FontWeight.SemiBold)
                        Box(
                            Modifier.fillMaxWidth().height(300.dp).background(Color(0xFF141A22), RoundedCornerShape(12.dp))
                        ) {
                            val g3 = gl3d
                            if (g3 != null) Preview3D(g3) else PreviewBox(preview)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Button(
                                onClick = { launchPreview3d() },
                                enabled = objText != null && game != null && !busy,
                                shape = RoundedCornerShape(14.dp)
                            ) { Text(I18n.t("Pratinjau 3D + gizmo")) }
                            if (gl3d != null) TextButton(onClick = { gl3d = null }) { Text(I18n.t("Wireframe")) }
                        }
                        if (game == null) Text(
                            I18n.t("Buka folder GTA SA dulu untuk pratinjau 3D."),
                            style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant
                        )
                        preview?.let {
                            Text(
                                I18n.t("Geser untuk memutar. Segitiga") + ": " + it.total +
                                    if (it.shown < it.total) " (" + I18n.t("ditampilkan") + " " + it.shown + ")" else "",
                                style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant
                            )
                        }
                    }
                }

                Card(Modifier.fillMaxWidth().border(1.dp, cs.outline.copy(alpha = 0.72f), RoundedCornerShape(20.dp)), shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = cs.surfaceVariant)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(I18n.t("1. Model OBJ, GLB, atau FBX (wajib)"), fontWeight = FontWeight.SemiBold)
                        OutlinedButton(onClick = { pickObj.launch(arrayOf("*/*")) }, shape = RoundedCornerShape(14.dp)) {
                            Text(if (objName.isEmpty()) I18n.t("Pilih file .obj / .glb / .fbx") else objName)
                        }
                        Text(I18n.t("2. MTL file (opsional)"), fontWeight = FontWeight.SemiBold)
                        OutlinedButton(onClick = { pickMtl.launch(arrayOf("*/*")) }, shape = RoundedCornerShape(14.dp)) {
                            Text(if (mtlName.isEmpty()) I18n.t("Pilih file .mtl") else mtlName)
                        }
                        Text(I18n.t("3. Texture PNG/JPG (opsional)"), fontWeight = FontWeight.SemiBold)
                        OutlinedButton(onClick = { pickTex.launch(arrayOf("image/*")) }, shape = RoundedCornerShape(14.dp)) {
                            Text(if (texUris.isEmpty()) I18n.t("Pilih gambar texture") else texUris.size.toString() + " " + I18n.t("texture dipilih"))
                        }
                        if (texUris.isNotEmpty()) Text(
                            texUris.joinToString(", ") { it.first + ".png" },
                            style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                        )
                    }
                }

                Card(Modifier.fillMaxWidth().border(1.dp, cs.outline.copy(alpha = 0.72f), RoundedCornerShape(20.dp)), shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = cs.surfaceVariant)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(I18n.t("4. Pengaturan model"), fontWeight = FontWeight.SemiBold)
                        OutlinedTextField(
                            value = modelName, onValueChange = { modelName = it },
                            label = { Text(I18n.t("Nama model (huruf kecil, tanpa spasi)")) },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = idText, onValueChange = { idText = it.filter { c -> c.isDigit() } },
                            label = { Text(I18n.t("ID model (1 sampai 19999)")) },
                            singleLine = true, isError = idText.isNotEmpty() && (!idOk || idTakenNow),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = scaleText, onValueChange = { scaleText = it },
                            label = { Text(I18n.t("Skala")) },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                        OptionRow(yUp, { yUp = it }, I18n.t("OBJ dari Blender (Y-up) → GTA (Z-up)"))
                        OptionRow(makeTxd, { makeTxd = it }, I18n.t("Buat file TXD"))
                        OptionRow(makeCol, { makeCol = it }, I18n.t("Buat file COL (collision)"))
                        OptionRow(colFromFile, { colFromFile = it; if (it) makeCol = true }, I18n.t("COL dari file collision terpisah (tanpa kubus)"))
                        if (colFromFile) {
                            OutlinedButton(onClick = { pickColObj.launch(arrayOf("*/*")) }, shape = RoundedCornerShape(14.dp)) {
                                Text(if (colObjName.isEmpty()) I18n.t("Pilih file collision (.obj / .glb / .fbx)") else colObjName)
                            }
                            if (colObjText == null) Text(
                                I18n.t("Pilih file collision dulu."),
                                style = MaterialTheme.typography.bodySmall, color = cs.error
                            )
                        }
                        OptionRow(whiteAlpha, { whiteAlpha = it }, I18n.t("Putih jadi transparan (untuk lubang dan celah)"))
                        if (whiteAlpha) OutlinedTextField(
                            value = whiteThr, onValueChange = { whiteThr = it.filter { c -> c.isDigit() }.take(3) },
                            label = { Text(I18n.t("Ambang putih (0-255, default 245)")) },
                            singleLine = true, modifier = Modifier.fillMaxWidth()
                        )
                    }
                }

                if (game == null) Text(
                    I18n.t("Buka folder GTA SA dulu untuk mengecek ID dan nama yang sudah dipakai."),
                    style = MaterialTheme.typography.bodySmall, color = cs.onSurfaceVariant
                )
                if (idTakenNow) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(I18n.t("ID ini sudah dipakai model lain."), Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, color = cs.error)
                    TextButton(onClick = { idText = game?.nextFreeId()?.toString() ?: idText }) {
                        Text(I18n.t("Pakai ID kosong berikutnya"))
                    }
                }
                if (nameTakenNow) Text(
                    I18n.t("Nama ini sudah dipakai model lain di game. Sebaiknya ganti nama."),
                    style = MaterialTheme.typography.bodySmall, color = cs.error
                )
                if (objText != null && !busy && !nameOk) Text(
                    I18n.t("Isi nama model dulu."), style = MaterialTheme.typography.bodySmall, color = cs.error
                )
                if (objText != null && !busy && nameOk && !idOk) Text(
                    I18n.t("ID harus antara 1 sampai 19999."), style = MaterialTheme.typography.bodySmall, color = cs.error
                )

                Button(
                    onClick = { pickOut.launch(null) },
                    enabled = canBuild,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) { Text(if (busy) I18n.t("Membangun...") else I18n.t("Pilih folder & buat file")) }

                if (status.isNotEmpty()) Card(Modifier.fillMaxWidth().border(1.dp, cs.outline.copy(alpha = 0.72f), RoundedCornerShape(20.dp)), shape = RoundedCornerShape(20.dp), colors = CardDefaults.cardColors(containerColor = cs.surfaceVariant)) {
                    Text(status, Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall)
                }

                Text(
                    I18n.t("Catatan: file ini belum masuk ke gta3.img. Gunakan Simpan IDE atau mod loader agar muncul di game."),
                    style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}

/** Mesh pratinjau: segitiga dalam koordinat GTA (sudah diskalakan dan dikonversi). */
private class PreviewMesh(
    val tri: FloatArray,
    val cx: Float, val cy: Float, val cz: Float,
    val radius: Float,
    val total: Int,
    val shown: Int
)

/** Parse OBJ untuk pratinjau. Maksimal 20000 segitiga ditampilkan agar tetap ringan. */
private fun buildPreview(text: String, yUp: Boolean, scale: Float): PreviewMesh? {
    val subs = ObjParser.parse(text)
    var total = 0
    for (s in subs) total += s.tris.size
    if (total == 0) return null
    val maxTris = 20000
    val stride = max(1, (total + maxTris - 1) / maxTris)
    val cnt = (total + stride - 1) / stride
    val arr = FloatArray(cnt * 9)
    val mn = FloatArray(3) { Float.MAX_VALUE }
    val mx = FloatArray(3) { -Float.MAX_VALUE }
    var k = 0
    var idx = 0
    for (s in subs) for (t in s.tris) {
        val take = idx % stride == 0
        idx++
        if (!take) continue
        if (k + 9 > arr.size) break
        for (c in 0..2) {
            val p = s.pos[t[c]]
            val x = p[0] * scale
            val y = p[1] * scale
            val z = p[2] * scale
            val qx = x
            val qy = if (yUp) -z else y
            val qz = if (yUp) y else z
            arr[k++] = qx; arr[k++] = qy; arr[k++] = qz
            mn[0] = min(mn[0], qx); mn[1] = min(mn[1], qy); mn[2] = min(mn[2], qz)
            mx[0] = max(mx[0], qx); mx[1] = max(mx[1], qy); mx[2] = max(mx[2], qz)
        }
    }
    val cx = (mn[0] + mx[0]) / 2f
    val cy = (mn[1] + mx[1]) / 2f
    val cz = (mn[2] + mx[2]) / 2f
    val dx = mx[0] - mn[0]; val dy = mx[1] - mn[1]; val dz = mx[2] - mn[2]
    val radius = sqrt(dx * dx + dy * dy + dz * dz) / 2f
    return PreviewMesh(arr.copyOf(k), cx, cy, cz, radius, total, k / 9)
}

/** Gambar wireframe yang bisa diputar dengan geser jari. */
@Composable
private fun PreviewBox(mesh: PreviewMesh?) {
    var yaw by remember { mutableStateOf(0.6f) }
    var pitch by remember { mutableStateOf(-0.35f) }
    Canvas(
        Modifier.fillMaxSize().pointerInput(Unit) {
            detectDragGestures { _, drag ->
                yaw += drag.x * 0.01f
                pitch = (pitch + drag.y * 0.01f).coerceIn(-1.5f, 1.5f)
            }
        }
    ) {
        val m = mesh ?: return@Canvas
        val sy = sin(yaw); val cyw = cos(yaw)
        val sp = sin(pitch); val cp = cos(pitch)
        val scr = min(size.width, size.height) * 0.45f / max(m.radius, 1e-6f)
        val path = Path()
        val a = m.tri
        var i = 0
        while (i + 8 < a.size) {
            for (c in 0..2) {
                val b = i + c * 3
                val px = a[b] - m.cx
                val py = a[b + 1] - m.cy
                val pz = a[b + 2] - m.cz
                // putar terhadap sumbu vertikal (Z) lalu terhadap sumbu X
                val x1 = px * cyw - py * sy
                val y1 = px * sy + py * cyw
                val z2 = y1 * sp + pz * cp
                val sx = size.width / 2f + x1 * scr
                val syScreen = size.height / 2f - z2 * scr
                if (c == 0) path.moveTo(sx, syScreen) else path.lineTo(sx, syScreen)
                if (c == 2) path.close()
            }
            i += 9
        }
        drawPath(path, color = Color(0xFFA9BFD6), style = Stroke(width = 1f))
    }
}

/** Viewer GL yang sama dengan editor 3D: model dan gizmo sumbu. Geser untuk memutar, cubit untuk zoom. */
@Composable
private fun Preview3D(gl: GlScene) {
    AndroidView(
        factory = { c ->
            GLSurfaceView(c).apply {
                setEGLContextClientVersion(2)
                setEGLConfigChooser(8, 8, 8, 8, 16, 0)
                setRenderer(gl)
                renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY
                gl.view = this
            }
        },
        update = { v -> gl.view = v; v.requestRender() },
        modifier = Modifier.fillMaxSize().pointerInput(gl) {
            detectTransformGestures { _, pan, zoom, _ ->
                gl.yaw -= pan.x * 0.004f
                gl.pitch = (gl.pitch + pan.y * 0.004f).coerceIn(0.05f, 1.5f)
                gl.dist = (gl.dist / zoom).coerceAtLeast(0.5f)
                gl.requestRender()
            }
        }
    )
}

@Composable
private fun OptionRow(checked: Boolean, onChange: (Boolean) -> Unit, label: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Konversi model ke OBJ di memori, sesuai ekstensi file. */
private fun convertModel(name: String, bytes: ByteArray): GlbConverter.Result =
    if (name.lowercase().endsWith(".fbx")) FbxConverter.convert(bytes) else GlbConverter.convert(bytes)

/** Nama model: huruf kecil, angka, underscore, maks 22 karakter (batas COL). */
private fun cleanName(s: String): String =
    s.trim().lowercase().replace(Regex("[^a-z0-9_]"), "_").take(22)

/** Decode gambar, skala ke power of 2 (maks 512), lalu ubah ke BGRA. */
private fun decodeTex(ctx: Context, u: Uri, key: String, whiteKey: Int? = null): TexImg? {
    val src = ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it) } ?: return null
    return texFromBitmap(src, key, whiteKey)
}

/** Decode gambar dari byte (texture tertanam di GLB). */
private fun decodeTexBytes(key: String, bytes: ByteArray, whiteKey: Int? = null): TexImg? {
    val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
    return texFromBitmap(src, key, whiteKey)
}

/** Skala ke power of 2 (maks 512), lalu ubah ke BGRA. Alpha 0 jika opsi putih transparan aktif. */
private fun texFromBitmap(src: Bitmap, key: String, whiteKey: Int?): TexImg {
    val w = pow2(minOf(src.width, 512))
    val h = pow2(minOf(src.height, 512))
    val bmp: Bitmap = if (w == src.width && h == src.height) src else Bitmap.createScaledBitmap(src, w, h, true)
    val argb = IntArray(w * h)
    bmp.getPixels(argb, 0, w, 0, 0, w, h)
    val out = ByteArray(w * h * 4)
    for (i in argb.indices) {
        val c = argb[i]
        var a = (c ushr 24) and 0xFF
        if (whiteKey != null) {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val bl = c and 0xFF
            if (r >= whiteKey && g >= whiteKey && bl >= whiteKey) a = 0
        }
        out[i * 4] = c.toByte()
        out[i * 4 + 1] = (c shr 8).toByte()
        out[i * 4 + 2] = (c shr 16).toByte()
        out[i * 4 + 3] = a.toByte()
    }
    return TexImg(key, w, h, out)
}

private fun pow2(n: Int): Int {
    var p = 4
    while (p * 2 <= n) p *= 2
    return p
}

/** Tulis DFF, TXD, dan COL ke folder yang dipilih pengguna (SAF). */
private fun writeOut(ctx: Context, tree: Uri, name: String, r: BuildResult): List<String> {
    val dir = DocumentFile.fromTreeUri(ctx, tree) ?: error("Folder tidak bisa dibuka")
    val written = ArrayList<String>()
    fun save(ext: String, data: ByteArray) {
        val f = dir.createFile("application/octet-stream", "$name.$ext") ?: error("Gagal membuat $name.$ext")
        ctx.contentResolver.openOutputStream(f.uri)?.use { it.write(data) } ?: error("Gagal menulis $name.$ext")
        written.add("$name.$ext")
    }
    save("dff", r.dff)
    r.txd?.let { save("txd", it) }
    r.col?.let { save("col", it) }
    return written
}
