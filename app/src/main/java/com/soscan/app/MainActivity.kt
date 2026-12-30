package com.soscan.app

import android.app.AlertDialog
import android.content.*
import android.graphics.*
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.core.content.FileProvider
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.*
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.documentscanner.*
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var list: LinearLayout
    private val root by lazy { File(filesDir, "docs").apply { mkdirs() } }
    private val signature by lazy { File(filesDir, "signature.png") }

    private val docScan = register { save("Document", it) }
    private val idScan = register { idCard(it) }
    private val passScan = register { uris -> save("Passeport", uris)?.let { ocr(it, true) } }

    private fun register(done: (List<Uri>) -> Unit) = registerForActivityResult(StartIntentSenderForResult()) { r ->
        val uris = GmsDocumentScanningResult.fromActivityResultIntent(r.data)?.pages?.map { it.imageUri }
        if (!uris.isNullOrEmpty()) { done(uris); refresh() }
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val box = column()
        box.addView(button("Scanner un document") { scan(docScan, 30) })
        box.addView(button("Carte d’identité (recto puis verso)") { scan(idScan, 2) })
        box.addView(button("Passeport") { scan(passScan, 1) })
        box.addView(button("Lire un QR code") { qr() })
        box.addView(button("Ma signature") { sign() })
        list = column(); box.addView(list)
        setContentView(ScrollView(this).apply { addView(box) })
        refresh()
    }

    private fun column() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(24, 24, 24, 24) }
    private fun button(label: String, run: () -> Unit) = Button(this).apply { text = label; setOnClickListener { run() } }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun fail(e: Exception) = toast("Échec : ${e.localizedMessage}")

    private fun scan(launcher: androidx.activity.result.ActivityResultLauncher<IntentSenderRequest>, max: Int) {
        val options = GmsDocumentScannerOptions.Builder()
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .setGalleryImportAllowed(true).setPageLimit(max)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_JPEG).build()
        GmsDocumentScanning.getClient(options).getStartScanIntent(this)
            .addOnSuccessListener { launcher.launch(IntentSenderRequest.Builder(it).build()) }
            .addOnFailureListener { fail(it) }
    }

    private fun pages(doc: File) = doc.listFiles { f -> f.extension == "jpg" }!!.sortedBy { it.nameWithoutExtension.toInt() }
    private fun title(doc: File) = File(doc, "title").readText()
    private fun newDoc(name: String) = File(root, "${System.currentTimeMillis()}").apply { mkdirs(); File(this, "title").writeText(name) }

    private fun save(name: String, uris: List<Uri>): File? = try {
        newDoc(name).also { doc ->
            uris.forEachIndexed { i, u -> contentResolver.openInputStream(u)!!.use { input -> File(doc, "$i.jpg").outputStream().use { input.copyTo(it) } } }
        }
    } catch (e: Exception) { fail(e); null }

    /* Les deux faces sur une seule page A4 */
    private fun idCard(uris: List<Uri>) {
        val page = Bitmap.createBitmap(1240, 1754, Bitmap.Config.ARGB_8888)
        val c = Canvas(page); c.drawColor(Color.WHITE)
        uris.take(2).forEachIndexed { i, u ->
            val b = contentResolver.openInputStream(u)!!.use { BitmapFactory.decodeStream(it) }
            val k = minOf(1011f / b.width, 700f / b.height)
            val x = (1240 - b.width * k) / 2; val y = 120f + i * 800
            c.drawBitmap(b, null, RectF(x, y, x + b.width * k, y + b.height * k), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        File(newDoc("Carte d’identité"), "0.jpg").outputStream().use { page.compress(Bitmap.CompressFormat.JPEG, 92, it) }
    }

    private fun refresh() {
        list.removeAllViews()
        root.listFiles()!!.sortedByDescending { it.name }.forEach { d ->
            list.addView(button("${title(d)} (${pages(d).size} p.)") { menu(d) })
        }
    }

    private fun menu(doc: File) {
        val items = arrayOf("Partager en PDF", "Partager en PDF signé", "Lire le texte (OCR)", "Renommer", "Fusionner avec…", "Supprimer")
        AlertDialog.Builder(this).setTitle(title(doc)).setItems(items) { _, i ->
            when (i) {
                0 -> share(doc, false)
                1 -> if (signature.exists()) share(doc, true) else sign()
                2 -> ocr(doc, false)
                3 -> rename(doc)
                4 -> merge(doc)
                5 -> AlertDialog.Builder(this).setMessage("Supprimer ce document ?")
                    .setPositiveButton("Supprimer") { _, _ -> doc.deleteRecursively(); refresh() }
                    .setNegativeButton("Annuler", null).show()
            }
        }.show()
    }

    private fun rename(doc: File) {
        val input = EditText(this).apply { setText(title(doc)) }
        AlertDialog.Builder(this).setTitle("Nom du document").setView(input)
            .setPositiveButton("Renommer") { _, _ -> File(doc, "title").writeText(input.text.toString()); refresh() }.show()
    }

    private fun merge(doc: File) {
        val others = root.listFiles()!!.filter { it != doc }
        AlertDialog.Builder(this).setTitle("Ajouter les pages de")
            .setItems(others.map { title(it) }.toTypedArray()) { _, i ->
                var n = pages(doc).maxOf { it.nameWithoutExtension.toInt() } + 1
                pages(others[i]).forEach { it.copyTo(File(doc, "${n++}.jpg")) }
                refresh()
            }.show()
    }

    private fun share(doc: File, signed: Boolean) {
        val pdf = PdfDocument()
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        pages(doc).forEachIndexed { i, f ->
            val b = BitmapFactory.decodeFile(f.path)
            val h = 595 * b.height / b.width
            val page = pdf.startPage(PdfDocument.PageInfo.Builder(595, h, i + 1).create())
            page.canvas.drawBitmap(b, null, Rect(0, 0, 595, h), paint)
            if (signed) {
                val s = BitmapFactory.decodeFile(signature.path)
                val sh = 200 * s.height / s.width
                page.canvas.drawBitmap(s, null, Rect(365, h - sh - 30, 565, h - 30), paint)
            }
            pdf.finishPage(page)
        }
        val out = File(cacheDir, title(doc).replace(Regex("[\\\\/:*?\"<>|]"), "-") + ".pdf")
        out.outputStream().use { pdf.writeTo(it) }; pdf.close()
        val uri = FileProvider.getUriForFile(this, "com.soscan.app.files", out)
        val send = Intent(Intent.ACTION_SEND).setType("application/pdf").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(send, "Partager le PDF"))
    }

    private fun ocr(doc: File, passport: Boolean) {
        val reader = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        val files = pages(doc); val all = StringBuilder()
        fun next(i: Int) {
            if (i == files.size) {
                reader.close()
                val mrz = all.lines().filter { "<<" in it }.joinToString("\n") { it.replace(" ", "") }
                showText(if (passport && mrz.isNotEmpty()) "Zone lisible par machine (à vérifier) :\n$mrz\n\n$all" else all.toString())
                return
            }
            reader.process(InputImage.fromFilePath(this, Uri.fromFile(files[i])))
                .addOnSuccessListener { all.appendLine(it.text); next(i + 1) }
                .addOnFailureListener { reader.close(); fail(it) }
        }
        next(0)
    }

    private fun showText(text: String) {
        val view = TextView(this).apply { this.text = text.ifBlank { "Aucun texte reconnu." }; setTextIsSelectable(true); setPadding(40, 20, 40, 20) }
        AlertDialog.Builder(this).setTitle("Texte").setView(ScrollView(this).apply { addView(view) })
            .setPositiveButton("Traduire") { _, _ -> chooseLanguage(text) }
            .setNeutralButton("Copier") { _, _ -> copy(text) }
            .setNegativeButton("Fermer", null).show()
    }

    private fun copy(s: String) = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
        .setPrimaryClip(ClipData.newPlainText("SO Scan", s))

    private fun chooseLanguage(text: String) {
        val names = arrayOf("Français", "Anglais", "Espagnol", "Allemand", "Arabe")
        val codes = arrayOf("fr", "en", "es", "de", "ar")
        AlertDialog.Builder(this).setTitle("Traduire vers").setItems(names) { _, i -> translate(text, codes[i]) }.show()
    }

    private fun translate(text: String, target: String) {
        LanguageIdentification.getClient().identifyLanguage(text).addOnSuccessListener { code ->
            val source = TranslateLanguage.fromLanguageTag(code)
            if (source == null) { toast("Langue d’origine non reconnue."); return@addOnSuccessListener }
            val t = Translation.getClient(TranslatorOptions.Builder().setSourceLanguage(source).setTargetLanguage(target).build())
            toast("Traduction en cours (téléchargement du modèle la première fois)…")
            t.downloadModelIfNeeded().onSuccessTask { t.translate(text) }
                .addOnSuccessListener { showText(it) }
                .addOnFailureListener { fail(it) }
                .addOnCompleteListener { t.close() }
        }.addOnFailureListener { fail(it) }
    }

    private fun qr() {
        GmsBarcodeScanning.getClient(this).startScan().addOnSuccessListener { code ->
            val value = code.rawValue ?: return@addOnSuccessListener
            val d = AlertDialog.Builder(this).setTitle("Contenu du code").setMessage(value)
                .setPositiveButton("Copier") { _, _ -> copy(value) }
            if (value.startsWith("https://") || value.startsWith("http://"))
                d.setNeutralButton("Ouvrir le lien") { _, _ -> startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(value))) }
            d.show()
        }.addOnFailureListener { fail(it) }
    }

    private fun sign() {
        val bmp = Bitmap.createBitmap(800, 320, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(16, 36, 107); strokeWidth = 7f; strokeCap = Paint.Cap.ROUND }
        var drawn = false
        val pad = object : View(this) {
            var px = 0f; var py = 0f
            override fun onMeasure(w: Int, h: Int) { val width = MeasureSpec.getSize(w); setMeasuredDimension(width, width * 2 / 5) }
            override fun onDraw(c: Canvas) { c.drawBitmap(bmp, null, Rect(0, 0, width, height), null) }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                val x = e.x * 800 / width; val y = e.y * 320 / height
                parent.requestDisallowInterceptTouchEvent(true)
                if (e.action == MotionEvent.ACTION_MOVE) { canvas.drawLine(px, py, x, y, pen); drawn = true; invalidate() }
                px = x; py = y
                return true
            }
        }
        AlertDialog.Builder(this).setTitle("Signez ci-dessous").setView(pad)
            .setPositiveButton("Enregistrer") { _, _ -> if (drawn) signature.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            .setNegativeButton("Annuler", null).show()
    }
}
