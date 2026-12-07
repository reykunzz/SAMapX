package com.smpe.mapeditor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.documentfile.provider.DocumentFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Layar Object Tools: OBJ + MTL + texture menjadi DFF, TXD, dan COL. */
@Composable
fun ObjToolsScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val cs = MaterialTheme.colorScheme

    var objName by remember { mutableStateOf("") }
    var objText by remember { mutableStateOf<String?>(null) }
    var mtlName by remember { mutableStateOf("") }
    var mtlText by remember { mutableStateOf<String?>(null) }
    var texUris by remember { mutableStateOf<List<Pair<String, Uri>>>(emptyList()) }
    var modelName by remember { mutableStateOf("") }
    var idText by remember { mutableStateOf("") }
    var scaleText by remember { mutableStateOf("1") }
    var yUp by remember { mutableStateOf(true) }
    var makeTxd by remember { mutableStateOf(true) }
    var makeCol by remember { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }

    val pickObj = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { u: Uri? ->
        if (u != null) scope.launch {
            val text = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(u)?.bufferedReader()?.use { it.readText() } }.getOrNull()
            }
            if (text == null) status = I18n.t("Gagal membaca file OBJ.")
            else {
                objText = text
                objName = nameOf(ctx, u)
                if (modelName.isBlank()) modelName = cleanName(objName.substringBeforeLast('.'))
                status = I18n.t("OBJ dibaca") + ": " + objName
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

    val pickOut = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree: Uri? ->
        val text = objText
        if (tree != null && text != null) scope.launch {
            busy = true
            status = I18n.t("Membangun file...")
            val name = cleanName(modelName)
            val id = idText.toIntOrNull() ?: 0
            val scale = scaleText.toFloatOrNull() ?: 1f
            val opts = BuildOpts(name, id, yUp, scale, makeTxd, makeCol)
            val textures = texUris
            val mtl = mtlText
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    val map = textures.mapNotNull { (k, u) -> decodeTex(ctx, u, k) }.associateBy { it.name }
                    val r = ObjBuilder.build(text, mtl, map, opts)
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
    val nameOk = cleanName(modelName).isNotEmpty()
    val canBuild = objText != null && nameOk && idOk && !busy

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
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

                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = cs.surface.copy(alpha = 0.92f), border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.35f))) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(I18n.t("1. Model OBJ (wajib)"), fontWeight = FontWeight.SemiBold)
                        OutlinedButton(onClick = { pickObj.launch(arrayOf("*/*")) }, shape = RoundedCornerShape(14.dp)) {
                            Text(if (objName.isEmpty()) I18n.t("Pilih file .obj") else objName)
                        }
                        Text(I18n.t("2. File MTL (opsional)"), fontWeight = FontWeight.SemiBold)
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

                Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = cs.surface.copy(alpha = 0.92f), border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.35f))) {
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
                            singleLine = true, isError = idText.isNotEmpty() && !idOk,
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
                    }
                }

                Button(
                    onClick = { pickOut.launch(null) },
                    enabled = canBuild,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp)
                ) { Text(if (busy) I18n.t("Membangun...") else I18n.t("Pilih folder & buat file")) }

                if (!canBuild && objText != null && !busy) Text(
                    if (!nameOk) I18n.t("Isi nama model dulu.")
                    else if (!idOk) I18n.t("ID harus antara 1 sampai 19999.")
                    else "",
                    style = MaterialTheme.typography.bodySmall, color = cs.error
                )

                if (status.isNotEmpty()) Surface(Modifier.fillMaxWidth(), shape = RoundedCornerShape(16.dp), color = cs.surface.copy(alpha = 0.92f), border = BorderStroke(1.dp, cs.outline.copy(alpha = 0.35f))) {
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

@Composable
private fun OptionRow(checked: Boolean, onChange: (Boolean) -> Unit, label: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Spacer(Modifier.width(6.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium)
    }
}

/** Nama model: huruf kecil, angka, underscore, maks 22 karakter (batas COL). */
private fun cleanName(s: String): String =
    s.trim().lowercase().replace(Regex("[^a-z0-9_]"), "_").take(22)

/** Decode gambar, skala ke power of 2 (maks 512), lalu ubah ke BGRA. */
private fun decodeTex(ctx: Context, u: Uri, key: String): TexImg? {
    val src = ctx.contentResolver.openInputStream(u)?.use { BitmapFactory.decodeStream(it) } ?: return null
    val w = pow2(minOf(src.width, 512))
    val h = pow2(minOf(src.height, 512))
    val bmp: Bitmap = if (w == src.width && h == src.height) src else Bitmap.createScaledBitmap(src, w, h, true)
    val argb = IntArray(w * h)
    bmp.getPixels(argb, 0, w, 0, 0, w, h)
    val out = ByteArray(w * h * 4)
    for (i in argb.indices) {
        val c = argb[i]
        out[i * 4] = c.toByte()               // B
        out[i * 4 + 1] = (c shr 8).toByte()   // G
        out[i * 4 + 2] = (c shr 16).toByte()  // R
        out[i * 4 + 3] = (c ushr 24).toByte() // A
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
