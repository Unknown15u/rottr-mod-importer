package com.kronos.rottrmodimporter

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.ContentValues
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.documentfile.provider.DocumentFile
import org.apache.commons.compress.archivers.sevenz.SevenZFile
import rikka.shizuku.Shizuku
import java.io.File
import java.util.concurrent.Executors
import java.util.zip.ZipFile

class MainActivity : Activity() {

    companion object {
        const val DEFAULT_GAME_PATH =
            "/storage/emulated/0/Android/data/com.rottr.android/files/game"
        const val SHIZUKU_REQUEST = 1001
        const val REQUEST_PICK_FOLDER = 2001
        const val REQUEST_PICK_MOD = 2002
    }

    private val ui = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var folderLabel: TextView
    private lateinit var modLabel: TextView
    private lateinit var modsLayout: LinearLayout
    private lateinit var logView: TextView
    private lateinit var progress: ProgressBar
    private lateinit var progressLabel: TextView
    private var overallProgress = 0f
    private var lastProgressUiMs = 0L
    private lateinit var installButton: Button
    private lateinit var exportButton: Button
    private lateinit var folderStatus: TextView
    private lateinit var modStatus: TextView
    private val allButtons = mutableListOf<Button>()

    private var gameFolder: GameFolder? = null
    private var folderDescription: String = ""
    // Queue of selected mod files (one or many), installed in order.
    private var modQueue: List<Pair<Uri, String>> = emptyList()
    private var modFileName: String = ""
    private var queuePrefix: String = ""
    private var fileService: IFileService? = null
    private var busy = false

    private fun pickFolder() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(
                Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                    Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            )
        }
        startActivityForResult(intent, REQUEST_PICK_FOLDER)
    }

    private fun pickMod() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, REQUEST_PICK_MOD)
    }

    // --- Remembered game folder (SAF persistable permission + saved URI) ---
    private val prefs by lazy { getSharedPreferences("importer", MODE_PRIVATE) }

    private fun saveFolderUri(uri: Uri) {
        val previous = prefs.getString("game_folder_uri", null)
        if (previous != null && previous != uri.toString()) {
            try {
                contentResolver.releasePersistableUriPermission(
                    Uri.parse(previous),
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
            } catch (e: Exception) {
                // Old grant already gone; nothing to release.
            }
        }
        prefs.edit().putString("game_folder_uri", uri.toString()).apply()
    }

    private fun restoreSavedFolder() {
        val saved = prefs.getString("game_folder_uri", null) ?: return
        try {
            val uri = Uri.parse(saved)
            val granted = contentResolver.persistedUriPermissions.any {
                it.uri == uri && it.isReadPermission && it.isWritePermission
            }
            val tree = if (granted) DocumentFile.fromTreeUri(this, uri) else null
            if (tree != null && tree.exists() && tree.canRead()) {
                gameFolder = SafGameFolder(contentResolver, tree)
                folderDescription = (tree.name ?: uri).toString()
                log(getString(R.string.log_folder_restored, folderDescription))
            } else {
                // Permission revoked or folder gone: forget it and ask again.
                prefs.edit().remove("game_folder_uri").apply()
            }
        } catch (e: Exception) {
            prefs.edit().remove("game_folder_uri").apply()
        }
    }

    @Deprecated("Framework activity result, no AndroidX needed")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        when (requestCode) {
            REQUEST_PICK_FOLDER -> {
                val uri = data?.data ?: return
                contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                val tree = DocumentFile.fromTreeUri(this, uri)
                if (tree != null) {
                    gameFolder = SafGameFolder(contentResolver, tree)
                    folderDescription = (tree.name ?: uri).toString()
                    saveFolderUri(uri)
                    log(getString(R.string.log_folder_selected))
                    refreshState()
                }
            }
            REQUEST_PICK_MOD -> {
                val uris = mutableListOf<Uri>()
                val clip = data?.clipData
                if (clip != null) {
                    for (i in 0 until clip.itemCount) {
                        clip.getItemAt(i).uri?.let { uris.add(it) }
                    }
                }
                if (uris.isEmpty()) data?.data?.let { uris.add(it) }
                if (uris.isEmpty()) return
                modQueue = uris.distinct().map { it to queryDisplayName(it) }
                for ((_, name) in modQueue) {
                    log(getString(R.string.log_mod_selected, name))
                }
                refreshState()
            }
        }
    }

    private val shizukuConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            if (binder != null && binder.pingBinder()) {
                fileService = IFileService.Stub.asInterface(binder)
                gameFolder = ShizukuGameFolder(fileService!!, DEFAULT_GAME_PATH)
                folderDescription = DEFAULT_GAME_PATH
                log(getString(R.string.log_shizuku_connected))
                refreshState()
            } else {
                log(getString(R.string.log_shizuku_no_response))
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            fileService = null
            log(getString(R.string.log_shizuku_disconnected))
        }
    }

    private val shizukuPermissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_REQUEST) {
                if (grantResult == PackageManager.PERMISSION_GRANTED) bindShizukuService()
                else log(getString(R.string.log_shizuku_denied))
            }
        }

    // Diagnostic trail written by the app itself on every launch, so a
    // close-on-open can be pinpointed without logcat. Goes to
    // Download/rottr-importer-diag.txt via MediaStore (no permission needed).
    private fun diag(stage: String) {
        try {
            val line = "${java.util.Date()} $stage\n"
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "rottr-importer-diag.txt")
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            }
            val existing = contentResolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                "${MediaStore.Downloads.DISPLAY_NAME} = ?",
                arrayOf("rottr-importer-diag.txt"), null
            )?.use { c ->
                if (c.moveToFirst()) android.content.ContentUris.withAppendedId(
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0)
                ) else null
            }
            val uri = existing ?: contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
            )
            if (uri != null) {
                contentResolver.openOutputStream(uri, "wa")?.use {
                    it.write(line.toByteArray())
                }
            }
        } catch (e: Exception) {
            // Diagnostics must never break startup.
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        diag("onCreate start v1.6")
        Thread.setDefaultUncaughtExceptionHandler { _, e ->
            diag("UNCAUGHT: ${e.javaClass.name}: ${e.message}\n" +
                e.stackTraceToString())
        }
        try {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            try {
                Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)
                diag("shizuku listener ok")
            } catch (e: Throwable) {
                diag("shizuku listener FAILED: ${e.javaClass.name}: ${e.message}")
            }
            buildUi()
            diag("ui built ok")
            log(getString(R.string.log_intro))
            restoreSavedFolder()
            if (gameFolder == null) log(getString(R.string.log_main_path))
            refreshState()
            diag("onCreate done")
        } catch (e: Throwable) {
            diag("onCreate FAILED: ${e.javaClass.name}: ${e.message}\n" +
                e.stackTraceToString())
            // Show the error on screen instead of closing silently.
            val tv = TextView(this).apply {
                text = getString(R.string.err_open_title) + "\n\n${e.javaClass.name}\n${e.message}\n\n" + getString(R.string.err_open_details)
                textSize = 16f
                setPadding(48, 48, 48, 48)
            }
            setContentView(ScrollView(this).apply { addView(tv) })
        }
    }

    override fun onDestroy() {
        try {
            Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        } catch (e: Throwable) {
            // Never let cleanup crash the app.
        }
        super.onDestroy()
    }

    // --- Design: dark ice/stone theme, cards over themed artwork. ---
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private val colBg = Color.parseColor("#0B141A")
    // Slightly translucent so the themed background shows around/through
    // the cards while text stays readable.
    private val colCard = Color.argb(238, 0x14, 0x24, 0x2E)
    private val colStroke = Color.parseColor("#24404F")
    private val colText = Color.parseColor("#EAF4F8")
    private val colMuted = Color.parseColor("#9DB8C4")
    private val colAccent = Color.parseColor("#7FC8DB")
    private val colTeal = Color.parseColor("#2E7D8C")
    private val colDanger = Color.parseColor("#E8A0A0")

    private fun rounded(fill: Int, stroke: Int? = null, radius: Int = 16) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radius).toFloat()
            setColor(fill)
            if (stroke != null) setStroke(dp(1), stroke)
        }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(colCard, colStroke, 18)
        setPadding(dp(16), dp(14), dp(16), dp(14))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(12) }
    }

    private fun label(res: Int, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            setText(res); textSize = size; setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun statusChip(): TextView = TextView(this).apply {
        textSize = 13f; setTextColor(colMuted)
        background = rounded(Color.parseColor("#0E1B24"), colStroke, 999)
        setPadding(dp(12), dp(6), dp(12), dp(6))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(8); bottomMargin = dp(4) }
    }

    private fun styledButton(res: Int, primary: Boolean, action: () -> Unit): Button {
        val b = Button(this).apply {
            setText(res)
            isAllCaps = false
            textSize = if (primary) 17f else 15f
            if (primary) setTypeface(typeface, Typeface.BOLD)
            minHeight = dp(if (primary) 56 else 50)
            background = if (primary) GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(colTeal, colAccent)
            ).apply { cornerRadius = dp(14).toFloat() }
            else rounded(Color.parseColor("#1A303D"), colStroke, 14)
            setTextColor(if (primary) Color.parseColor("#06222B") else colText)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            setOnClickListener { action() }
        }
        allButtons.add(b)
        return b
    }

    private fun buildUi() {
        // Themed background: ice peaks, moon, climber, ruins (bg_main),
        // darkened by an overlay gradient so cards/text stay readable.
        val frame = FrameLayout(this)
        frame.addView(ImageView(this).apply {
            setImageResource(R.drawable.bg_main)
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        })
        frame.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.TOP_BOTTOM,
                intArrayOf(
                    Color.argb(120, 0x0B, 0x14, 0x1A),
                    Color.argb(185, 0x0B, 0x14, 0x1A)
                )
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        })
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(20), dp(16), dp(12))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        frame.addView(root)
        // Header
        root.addView(TextView(this).apply {
            setText(R.string.app_name); textSize = 26f
            setTextColor(colText); setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.02f
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
        })
        root.addView(label(R.string.subtitle, 14f, colMuted).apply {
            setPadding(0, dp(4), 0, dp(16))
            setShadowLayer(6f, 0f, 2f, Color.BLACK)
        })

        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
            addView(content)
        }
        root.addView(scroll)

        // Card 1: game folder
        val folderCard = card()
        folderCard.addView(label(R.string.step_folder, 15f, colAccent, true))
        folderStatus = statusChip(); folderCard.addView(folderStatus)
        folderLabel = TextView(this).apply {
            textSize = 14f; setTextColor(colMuted); setPadding(0, dp(4), 0, 0)
        }
        folderCard.addView(folderLabel)
        folderCard.addView(styledButton(R.string.pick_folder, true) { pickFolder() })
        folderCard.addView(label(R.string.pick_folder_hint, 12f, colMuted).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(6), 0, 0)
        })
        folderCard.addView(styledButton(R.string.other_folder, false) { pickFolder() })
        folderCard.addView(styledButton(R.string.shizuku, false) { startShizuku() })
        content.addView(folderCard)

        // Card 2: mod file + install
        val modCard = card()
        modCard.addView(label(R.string.step_mod, 15f, colAccent, true))
        modStatus = statusChip(); modCard.addView(modStatus)
        modLabel = TextView(this).apply {
            textSize = 14f; setTextColor(colMuted); setPadding(0, dp(4), 0, 0)
        }
        modCard.addView(modLabel)
        modCard.addView(styledButton(R.string.pick_mod, false) { pickMod() })
        modCard.addView(label(R.string.step_install, 15f, colAccent, true).apply {
            setPadding(0, dp(14), 0, 0)
        })
        installButton = styledButton(R.string.install, true) { installMod() }
        modCard.addView(installButton)
        progressLabel = TextView(this).apply {
            textSize = 14f; setTextColor(colAccent); visibility = View.GONE
            setPadding(0, dp(12), 0, dp(6))
        }
        modCard.addView(progressLabel)
        progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            visibility = View.GONE; max = 1000; isIndeterminate = false
            progressDrawable = android.graphics.drawable.LayerDrawable(arrayOf(
                rounded(Color.parseColor("#0E1B24"), null, 999),
                android.graphics.drawable.ClipDrawable(
                    GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT,
                        intArrayOf(colTeal, colAccent)).apply {
                        cornerRadius = dp(999).toFloat()
                    },
                    Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL
                )
            )).apply {
                setId(0, android.R.id.background)
                setId(1, android.R.id.progress)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(10)
            )
        }
        modCard.addView(progress)
        exportButton = styledButton(R.string.export, false) { exportMods() }
        modCard.addView(exportButton)
        content.addView(modCard)

        // Card 3: installed mods
        val modsCard = card()
        modsCard.addView(label(R.string.installed_mods, 15f, colAccent, true))
        modsLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        modsCard.addView(modsLayout)
        content.addView(modsCard)

        // Card 4: log (own scroll area)
        val logCard = card()
        logCard.addView(label(R.string.log_title, 15f, colAccent, true))
        logView = TextView(this).apply {
            textSize = 13f; setTextColor(colMuted); setLineSpacing(0f, 1.25f)
        }
        val logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(170)
            ).apply { topMargin = dp(8) }
            addView(logView)
        }
        logCard.addView(logScroll)
        content.addView(logCard)

        setContentView(frame)
        refreshState()
    }

    private fun log(message: String) {
        ui.post {
            logView.append(message + "\n")
            (logView.parent as? ScrollView)?.post {
                (logView.parent as ScrollView).fullScroll(View.FOCUS_DOWN)
            }
        }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        ui.post {
            progress.visibility = if (value) View.VISIBLE else View.GONE
            progressLabel.visibility = if (value) View.VISIBLE else View.GONE
            if (value) {
                overallProgress = 0f
                progress.progress = 0
                progressLabel.text = getString(R.string.preparing)
            } else {
                progress.progress = 1000
                progressLabel.text = getString(R.string.done)
            }
            refreshState()
        }
    }

    // Each stage owns a slice of the overall bar; the fraction inside the
    // stage comes from real done/total counts, so the bar moves steadily
    // and never goes backwards.
    private fun stageRange(stage: String): Pair<Float, Float> = when (stage) {
        Stages.EXTRACT -> 0f to 0.08f
        Stages.LOAD -> 0.08f to 0.14f
        Stages.SCAN -> 0.14f to 0.70f
        Stages.LOCATE -> 0.70f to 0.76f
        Stages.EXTERNAL -> 0.76f to 0.82f
        Stages.GENERATE -> 0.82f to 0.84f
        Stages.WRITE -> 0.84f to 0.98f
        Stages.FINALIZE -> 0.98f to 1.0f
        else -> 0f to 1f
    }

    private fun stageTitle(stage: String): String = getString(when (stage) {
        Stages.EXTRACT -> R.string.stage_extract
        Stages.LOAD -> R.string.stage_load
        Stages.SCAN -> R.string.stage_scan
        Stages.LOCATE -> R.string.stage_locate
        Stages.EXTERNAL -> R.string.stage_external
        Stages.GENERATE -> R.string.stage_generate
        Stages.WRITE -> R.string.stage_write
        Stages.FINALIZE -> R.string.stage_finalize
        else -> R.string.working
    })

    private fun onProgressEvent(event: ProgressEvent) {
        val (from, to) = stageRange(event.stage)
        val frac = event.fraction
        val overall = if (frac >= 0f) from + (to - from) * frac else from
        val now = System.currentTimeMillis()
        ui.post {
            if (overall > overallProgress) overallProgress = overall
            // Throttle redraws to ~12/s, but always show stage changes.
            if (now - lastProgressUiMs < 80 && frac < 1f) return@post
            lastProgressUiMs = now
            progress.progress = (overallProgress * 1000).toInt()
            val pct = (overallProgress * 100).toInt()
            val stageText = if (event.total > 0)
                getString(R.string.progress_detail, stageTitle(event.stage), pct, event.done, event.total)
            else getString(R.string.progress_simple, stageTitle(event.stage), pct)
            progressLabel.text =
                if (queuePrefix.isEmpty()) stageText else "$queuePrefix\n$stageText"
        }
    }

    private fun refreshState() {
        ui.post {
            val hasFolder = gameFolder != null
            folderStatus.text = getString(
                if (hasFolder) R.string.folder_ready else R.string.folder_none)
            folderStatus.setTextColor(if (hasFolder) colAccent else colMuted)
            folderLabel.text = if (hasFolder)
                getString(R.string.folder_selected, folderDescription)
            else getString(R.string.pick_folder_hint)
            val hasMod = modQueue.isNotEmpty()
            modStatus.text = getString(
                if (hasMod) R.string.mod_ready else R.string.mod_none)
            modStatus.setTextColor(if (hasMod) colAccent else colMuted)
            modLabel.text = if (hasMod) {
                getString(R.string.mods_selected_count, modQueue.size) + "\n" +
                    modQueue.mapIndexed { i, (_, name) -> "${i + 1}. $name" }
                        .joinToString("\n")
            } else ""
            installButton.isEnabled = !busy && hasFolder && hasMod
            installButton.alpha = if (installButton.isEnabled) 1f else 0.45f
            exportButton.isEnabled = !busy && hasFolder
            exportButton.alpha = if (exportButton.isEnabled) 1f else 0.45f
            for (b in allButtons) {
                if (b !== installButton && b !== exportButton) {
                    b.isEnabled = !busy
                    b.alpha = if (busy) 0.45f else 1f
                }
            }
            refreshModsList()
        }
    }

    private fun refreshModsList() {
        modsLayout.removeAllViews()
        val folder = gameFolder ?: return
        executor.execute {
            val mods = try {
                listInstalledMods(folder)
            } catch (e: Exception) {
                log(getString(R.string.log_list_error, e.message))
                emptyList()
            }
            ui.post {
                modsLayout.removeAllViews()
                if (mods.isEmpty()) {
                    modsLayout.addView(TextView(this).apply {
                        setText(R.string.mods_none); textSize = 14f
                        setTextColor(colMuted)
                    })
                }
                for ((display, tigerName) in mods) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        background = rounded(Color.parseColor("#0E1B24"), colStroke, 12)
                        setPadding(dp(12), dp(8), dp(8), dp(8))
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(8) }
                    }
                    row.addView(TextView(this).apply {
                        text = display; textSize = 15f; setTextColor(colText)
                        layoutParams = LinearLayout.LayoutParams(0,
                            LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    })
                    row.addView(Button(this).apply {
                        setText(R.string.remove); isAllCaps = false; textSize = 13f
                        minHeight = dp(44)
                        background = rounded(Color.TRANSPARENT, colStroke, 10)
                        setTextColor(colDanger)
                        isEnabled = !busy
                        setOnClickListener { confirmRemove(display, tigerName) }
                    })
                    modsLayout.addView(row)
                }
            }
        }
    }

    private fun confirmRemove(display: String, tigerName: String) {
        AlertDialog.Builder(this)
            .setTitle(R.string.remove_title)
            .setMessage(getString(R.string.remove_message, display))
            .setPositiveButton(R.string.remove) { _, _ ->
                val folder = gameFolder ?: return@setPositiveButton
                executor.execute {
                    try {
                        removeInstalledMod(folder, tigerName)
                        log(getString(R.string.log_removed, display))
                    } catch (e: Exception) {
                        log(getString(R.string.log_remove_error, e.message))
                    }
                    refreshState()
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun startShizuku() {
        try {
            if (!Shizuku.pingBinder()) {
                log(getString(R.string.log_shizuku_not_running))
                return
            }
            if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                bindShizukuService()
            } else {
                Shizuku.requestPermission(SHIZUKU_REQUEST)
            }
        } catch (e: Exception) {
            log(getString(R.string.log_shizuku_error, e.message))
        }
    }

    private fun bindShizukuService() {
        val args = Shizuku.UserServiceArgs(
            ComponentName(packageName, FileUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("fileservice")
            .debuggable(false)
            .version(1)
        Shizuku.bindUserService(args, shizukuConnection)
        log(getString(R.string.log_shizuku_connecting))
    }

    private fun queryDisplayName(uri: Uri): String {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) return cursor.getString(0) ?: "mod"
            }
        return uri.lastPathSegment ?: "mod"
    }

    private fun installMod() {
        val folder = gameFolder ?: return
        val queue = modQueue
        if (queue.isEmpty()) return
        setBusy(true)
        executor.execute {
            var installed = 0
            var failed = 0
            try {
                // Install the whole queue in order; each install reuses the
                // persistent usage index, and one failure does not stop
                // the rest of the queue.
                for ((index, item) in queue.withIndex()) {
                    val (uri, name) = item
                    modFileName = name
                    queuePrefix = if (queue.size > 1)
                        getString(R.string.queue_progress, index + 1, queue.size, name)
                    else ""
                    overallProgress = 0f
                    lastProgressUiMs = 0L
                    if (queue.size > 1) log(queuePrefix)
                    try {
                        doInstall(folder, uri)
                        installed++
                    } catch (e: Throwable) {
                        // Throwable, not just Exception: a NoClassDefFoundError
                        // here used to kill the install thread silently and
                        // leave the screen stuck on "Extraindo…" forever.
                        failed++
                        log(getString(R.string.log_mod_failed, name,
                            "${e.javaClass.simpleName}: ${e.message}"))
                        diag("install FAILED ($name): ${e.javaClass.name}: ${e.message}\n" +
                            e.stackTraceToString())
                        e.printStackTrace()
                    }
                }
                if (queue.size > 1) {
                    log(getString(R.string.log_queue_done, installed, failed))
                }
            } finally {
                queuePrefix = ""
                setBusy(false)
                refreshState()
            }
        }
    }

    private fun doInstall(folder: GameFolder, uri: Uri) {
        // 1) Copy + extract the mod package into cache.
        onProgressEvent(ProgressEvent(Stages.EXTRACT, 0, 0, getString(R.string.log_extracting, modFileName)))
        log(getString(R.string.log_extracting, modFileName))
        val cacheMod = File(cacheDir, "mod-package")
        cacheMod.deleteRecursively()
        cacheMod.mkdirs()
        val archiveFile = File(cacheDir, "mod-archive")
        contentResolver.openInputStream(uri)?.use { input ->
            archiveFile.outputStream().buffered(256 * 1024).use { out ->
                input.copyTo(out, 256 * 1024)
            }
        } ?: throw IllegalStateException(getString(R.string.err_read_mod))
        extractArchive(archiveFile, cacheMod)
        archiveFile.delete()

        val (modRoot, modName) = detectModRoot(cacheMod)
        val modFiles = walkModFiles(modRoot)
        if (modFiles.none { tryGetResourceKey(it.relPath) != null }) {
            throw IllegalStateException(getString(R.string.err_no_resources))
        }
        log(getString(R.string.log_mod_files, modName, modFiles.size))

        // 2) Ask before replacing an existing mod with the same name.
        val simplified = ArchiveSet(
            emptyList(), folder, HashLookup(emptySequence()), emptySet()
        ).simplifiedModName(modName)
        val existingTiger = "bigfile._mod.$simplified.000.000.tiger"
        if (folder.file(existingTiger) != null) {
            val replace = askReplace(modName)
            if (!replace) {
                log(getString(R.string.log_replace_cancelled))
                return
            }
            removeInstalledMod(folder, existingTiger)
            log(getString(R.string.log_previous_removed))
        }

        // 3) Load game archives + generate the package.
        log(getString(R.string.log_loading_names))
        val hashLookup = HashLookup(
            assets.open("ROTR_PC_Release.list").bufferedReader(Charsets.UTF_8)
                .lineSequence()
        )
        val cacheFile = File(filesDir, "usage-index-cache.bin")
        val loaded = loadGameFolder(folder, hashLookup, cacheFile = cacheFile) { event ->
            onProgressEvent(event)
        }
        log(getString(R.string.log_game_loaded, loaded.archiveSet.archives.size))
        val report = InstallReport()
        val pkg = FolderModPackage(modName, modFiles, loaded.archiveSet, loaded.usageCache, report)
        if (pkg.duplicates.isNotEmpty()) {
            log(getString(R.string.log_duplicates, pkg.duplicates.toString()))
        }
        val installer = ModInstaller(loaded.archiveSet, loaded.usageCache)
        val archive = installer.install(
            pkg, loaded.nextVersion, loaded.nextPackageId, report
        ) { event -> onProgressEvent(event) }
        onProgressEvent(ProgressEvent(Stages.FINALIZE, 1, 1, getString(R.string.stage_finalize)))

        log(getString(R.string.log_installed, archive.baseName, loaded.nextVersion, loaded.nextPackageId))
        log(getString(R.string.log_resources, report.resourcesWritten, pkg.resources.size, report.collectionsCopied))
        if (report.resourcesNotFound.isNotEmpty()) {
            log(getString(R.string.log_not_found, report.resourcesNotFound.size, report.resourcesNotFound.toString()))
        }
        report.warnings.forEach { log(getString(R.string.log_warning, it)) }
        log(getString(R.string.log_open_game))
    }

    private fun askReplace(modName: String): Boolean {
        var answer = false
        val latch = java.util.concurrent.CountDownLatch(1)
        ui.post {
            AlertDialog.Builder(this)
                .setTitle(R.string.replace_title)
                .setMessage(getString(R.string.replace_message, modName))
                .setPositiveButton(R.string.replace) { _, _ -> answer = true; latch.countDown() }
                .setNegativeButton(R.string.cancel) { _, _ -> latch.countDown() }
                .setOnCancelListener { latch.countDown() }
                .show()
        }
        latch.await()
        return answer
    }

    private fun extractArchive(archiveFile: File, destDir: File) {
        val name = modFileName.lowercase()
        var count = 0
        var extractedBytes = 0L
        fun safeTarget(entryName: String): File {
            val target = File(destDir, entryName)
            val canonicalDest = destDir.canonicalPath
            if (!target.canonicalPath.startsWith(canonicalDest)) {
                throw IllegalStateException(getString(R.string.err_suspicious_path, entryName))
            }
            return target
        }
        fun reportExtract(totalBytes: Long) {
            onProgressEvent(
                ProgressEvent(
                    Stages.EXTRACT, extractedBytes, totalBytes,
                    getString(R.string.log_extracting, modFileName)
                )
            )
        }
        when {
            name.endsWith(".zip") -> {
                ZipFile(archiveFile).use { zip ->
                    val entries = zip.entries().toList().filter { !it.isDirectory }
                    val totalBytes = entries.sumOf { maxOf(it.size, 0L) }
                    for (entry in entries) {
                        val target = safeTarget(entry.name)
                        target.parentFile?.mkdirs()
                        zip.getInputStream(entry).use { input ->
                            target.outputStream().buffered(256 * 1024).use { out ->
                                val buf = ByteArray(256 * 1024)
                                while (true) {
                                    val n = input.read(buf)
                                    if (n <= 0) break
                                    out.write(buf, 0, n)
                                    extractedBytes += n
                                }
                            }
                        }
                        count++
                        reportExtract(totalBytes)
                    }
                }
            }
            name.endsWith(".7z") -> {
                @Suppress("DEPRECATION") SevenZFile(archiveFile).use { sevenZ ->
                    val totalBytes = sevenZ.entries.sumOf { maxOf(it.size, 0L) }
                    var entry = sevenZ.getNextEntry()
                    while (entry != null) {
                        if (!entry.isDirectory) {
                            val target = safeTarget(entry.name)
                            target.parentFile?.mkdirs()
                            // Archive already copied to internal storage;
                            // extract from the local file with big buffers.
                            sevenZ.getInputStream(entry).buffered(256 * 1024).use { input ->
                                target.outputStream().buffered(256 * 1024).use { out ->
                                    val buf = ByteArray(256 * 1024)
                                    while (true) {
                                        val n = input.read(buf)
                                        if (n <= 0) break
                                        out.write(buf, 0, n)
                                        extractedBytes += n
                                        if (extractedBytes % (4L * 1024 * 1024) < n) {
                                            reportExtract(totalBytes)
                                        }
                                    }
                                }
                            }
                            count++
                            reportExtract(totalBytes)
                        }
                        entry = sevenZ.getNextEntry()
                    }
                }
            }
            else -> throw IllegalStateException(getString(R.string.err_unsupported, modFileName))
        }
        if (count == 0) throw IllegalStateException(getString(R.string.err_empty))
        onProgressEvent(
            ProgressEvent(Stages.EXTRACT, 1, 1, getString(R.string.log_extracted, count))
        )
        log(getString(R.string.log_extracted, count))
    }

    private fun detectModRoot(extractDir: File): Pair<File, String> {
        val children = extractDir.listFiles()?.toList() ?: emptyList()
        val dirs = children.filter { it.isDirectory }
        if (dirs.size == 1 && children.size == 1) {
            return dirs[0] to dirs[0].name
        }
        val baseName = modFileName.substringBeforeLast('.')
        return extractDir to baseName
    }

    private fun walkModFiles(root: File): List<ModFile> {
        val result = mutableListOf<ModFile>()
        fun walk(dir: File, prefix: String) {
            val entries = (dir.listFiles() ?: emptyArray()).sortedBy { it.name }
            for (e in entries) {
                if (e.isDirectory) walk(e, prefix + e.name + "/")
                else result.add(ModFile(prefix + e.name) { e.readBytes() })
            }
        }
        walk(root, "")
        return result
    }

    private fun exportMods() {
        val folder = gameFolder ?: return
        setBusy(true)
        executor.execute {
            try {
                val mods = folder.list().filter {
                    it.name.startsWith("bigfile._mod.") &&
                        (it.name.endsWith(".tiger") || it.name.endsWith(".nfo"))
                }
                if (mods.isEmpty()) {
                    log(getString(R.string.log_no_export))
                    return@execute
                }
                for (modFile in mods) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, modFile.name)
                        put(MediaStore.Downloads.MIME_TYPE, "application/octet-stream")
                        put(
                            MediaStore.Downloads.RELATIVE_PATH,
                            Environment.DIRECTORY_DOWNLOADS + "/ROTTR-Mods"
                        )
                    }
                    val uri = contentResolver.insert(
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                    ) ?: throw IllegalStateException(getString(R.string.err_create_download, modFile.name))
                    contentResolver.openOutputStream(uri)?.use { out ->
                        modFile.openRead().use { ra ->
                            var pos = 0L
                            val total = ra.length()
                            while (pos < total) {
                                val chunk = ra.readAt(pos, minOf(1024 * 1024, (total - pos).toInt()))
                                out.write(chunk)
                                pos += chunk.size
                            }
                        }
                    }
                    log(getString(R.string.log_exported, modFile.name))
                }
                log(getString(R.string.log_export_move))
            } catch (e: Exception) {
                log(getString(R.string.log_export_error, e.message))
            } finally {
                setBusy(false)
            }
        }
    }
}
