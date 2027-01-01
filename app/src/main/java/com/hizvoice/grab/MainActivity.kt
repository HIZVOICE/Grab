package com.hizvoice.grab

import android.Manifest
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.WindowInsets
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import kotlin.concurrent.thread

/**
 * Grab UI — Hizvoice taste: own UI, word pills, thumb-zone bottom
 * actions, destructive actions away from thumb path (in ⋯ sheet),
 * no duplicates, no silent grey (every state says why in words),
 * non-blocking progress circle bottom-corner, Classic + Liquid Glass.
 */
class MainActivity : Activity() {
    private val ui = Handler(Looper.getMainLooper())
    private lateinit var listBox: LinearLayout
    private lateinit var linkField: EditText
    private lateinit var statusLine: TextView
    private lateinit var usageLine: TextView
    private lateinit var circle: ProgressCircle
    private var glass = false

    // palette
    private val bg get() = if (glass) Color.parseColor("#10131F") else Color.parseColor("#0B0E14")
    private val card get() = if (glass) Color.argb(46, 255, 255, 255) else Color.parseColor("#151A24")
    private val cardStroke get() = if (glass) Color.argb(90, 255, 255, 255) else Color.parseColor("#232B3A")
    private val textMain = Color.parseColor("#F2F5FA")
    private val textDim = Color.parseColor("#9AA7BC")
    private val accent = Color.parseColor("#2EE6A8")
    private val accentText = Color.parseColor("#06281B")
    private val danger = Color.parseColor("#FF7A7A")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        GrabEngine.init(this)
        glass = getSharedPreferences("grab", MODE_PRIVATE).getBoolean("glass", false)
        // V1.3: repo is public, update check needs no token — drop any
        // token saved by V1.2 so it is never sent again.
        prefs().edit().remove("githubToken").apply()
        if (Build.VERSION.SDK_INT >= 30) window.setDecorFitsSystemWindows(false)
        buildUi()
        GrabEngine.listener = { ui.post { render() } }
        render()
        requestPerms()
        handleIntent(intent)
        maybeAutoUpdateCheck()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onDestroy() {
        if (GrabEngine.listener != null) GrabEngine.listener = null
        super.onDestroy()
    }

    private fun requestPerms() {
        val want = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            want += Manifest.permission.POST_NOTIFICATIONS
        if (Build.VERSION.SDK_INT <= 28 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED)
            want += Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (want.isNotEmpty()) requestPermissions(want.toTypedArray(), 7)
    }

    // ---------- UI construction ----------
    private fun pill(label: String, filled: Boolean, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label; textSize = 14f; gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setTextColor(if (filled) accentText else textMain)
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(if (filled) accent else card)
                setStroke(dp(1), if (filled) accent else cardStroke)
            }
            isClickable = true; isFocusable = true
            setOnClickListener { onClick() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(8) }
        }

    private fun cardBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = GradientDrawable().apply {
            cornerRadius = dp(if (glass) 24 else 16).toFloat()
            setColor(card); setStroke(dp(1), cardStroke)
        }
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(10) }
    }


    /** [left, top, right, bottom] system-bar + cutout insets. */
    private fun systemInsets(insets: WindowInsets): List<Int> =
        if (Build.VERSION.SDK_INT >= 30) {
            val bars = insets.getInsets(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
            listOf(bars.left, bars.top, bars.right, bars.bottom)
        } else @Suppress("DEPRECATION") listOf(
            insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
            insets.systemWindowInsetRight, insets.systemWindowInsetBottom)

    // ---------- Word-pill bottom sheets (no plain dialogs anywhere) ----------
    private class SheetAction(
        val label: String, val filled: Boolean = false,
        val danger: Boolean = false, val keepOpen: Boolean = false,
        val onClick: () -> Unit
    )

    private fun sheetPill(a: SheetAction, onTap: () -> Unit): TextView =
        TextView(this).apply {
            text = a.label; textSize = 15f; gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            setPadding(dp(16), dp(13), dp(16), dp(13))
            setTextColor(when {
                a.filled -> accentText
                a.danger -> danger
                else -> textMain
            })
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat()
                setColor(if (a.filled) accent else card)
                setStroke(dp(1), when {
                    a.filled -> accent
                    a.danger -> danger
                    else -> cardStroke
                })
            }
            isClickable = true; isFocusable = true
            setOnClickListener { onTap() }
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) }
        }

    /**
     * Every former AlertDialog is this sheet: title, plain-words
     * subtitle, stacked word pills, Cancel/Close pill at the very
     * bottom in the thumb zone, nav-bar inset padding, Classic or
     * Liquid Glass colours. [build] re-runs for keepOpen toggles so
     * Settings state pills refresh in place.
     */
    private fun pillSheet(
        title: String, subtitle: String?, cancelLabel: String = "Close",
        build: () -> List<SheetAction>
    ) {
        val dialog = Dialog(this)
        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(16))
            background = GradientDrawable().apply {
                val r = dp(28).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
                setColor(if (glass) Color.argb(244, 22, 27, 44)
                         else Color.parseColor("#121722"))
                setStroke(dp(1), cardStroke)
            }
        }
        sheet.addView(View(this).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(999).toFloat(); setColor(cardStroke)
            }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(5)).apply {
                gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = dp(12)
            }
        })
        sheet.addView(TextView(this).apply {
            text = title; textSize = 18f; setTextColor(textMain)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 2
        })
        if (!subtitle.isNullOrBlank()) sheet.addView(TextView(this).apply {
            text = subtitle; textSize = 13.5f; setTextColor(textDim)
            setPadding(0, dp(4), 0, dp(12))
            setTextIsSelectable(true)
        })
        val actionsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply { addView(actionsBox) }
        fun renderActions() {
            actionsBox.removeAllViews()
            val actions = build()
            for (a in actions) actionsBox.addView(sheetPill(a) {
                if (a.keepOpen) { a.onClick(); renderActions() }
                else { dialog.dismiss(); a.onClick() }
            })
            scroll.layoutParams = LinearLayout.LayoutParams(-1,
                minOf(dp(58) * actions.size,
                    (resources.displayMetrics.heightPixels * 0.52).toInt()))
            scroll.requestLayout()
        }
        renderActions()
        sheet.addView(scroll)
        sheet.addView(sheetPill(SheetAction(cancelLabel) {}) { dialog.dismiss() }.apply {
            (layoutParams as LinearLayout.LayoutParams).apply {
                bottomMargin = 0; topMargin = dp(4)
            }
        })
        // Sheet clears nav bar / cutout on every device.
        sheet.setOnApplyWindowInsetsListener { _, insets ->
            val (l, _, r, b) = systemInsets(insets)
            sheet.setPadding(dp(16) + l, dp(10), dp(16) + r, dp(16) + b)
            insets
        }
        dialog.setContentView(sheet)
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.55f)
        }
        dialog.show()
        sheet.requestApplyInsets()
    }

    private fun buildUi() {
        window.statusBarColor = bg
        window.navigationBarColor = bg
        val root = FrameLayout(this)
        root.setBackgroundColor(bg)
        if (glass) {
            // aurora backdrop behind frosted cards
            val aurora = View(this).apply {
                background = GradientDrawable(
                    GradientDrawable.Orientation.TL_BR,
                    intArrayOf(Color.parseColor("#1B2A6B"), Color.parseColor("#0E4D3A"),
                        Color.parseColor("#4A1458"), Color.parseColor("#10131F"))
                )
            }
            root.addView(aurora, FrameLayout.LayoutParams(-1, -1))
        }

        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Header: title + theme/wifi word pills (no duplicates elsewhere)
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(14), dp(8), dp(6))
        }
        header.addView(TextView(this).apply {
            text = "Grab"; textSize = 26f; setTextColor(textMain)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
        })
        header.addView(pill("Settings", false) { showSettings() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        })
        column.addView(header)

        column.addView(TextView(this).apply {
            text = "Paste or share any link — video, file, magnet, .torrent. Saves to Download/Grab."
            textSize = 13f; setTextColor(textDim); setPadding(dp(16), 0, dp(16), dp(2))
        })

        // V1.6 today usage + active limits, always visible.
        usageLine = TextView(this).apply {
            textSize = 12.5f; setTextColor(textDim)
            setPadding(dp(16), 0, dp(16), dp(8))
        }
        column.addView(usageLine)

        // Link field
        val fieldCard = cardBox().apply {
            (layoutParams as LinearLayout.LayoutParams).apply { marginStart = dp(12); marginEnd = dp(12) }
        }
        linkField = EditText(this).apply {
            hint = "https://… or magnet:?…"
            setHintTextColor(textDim); setTextColor(textMain); textSize = 15f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            background = null; setPadding(0, dp(2), 0, dp(2))
            maxLines = 2
        }
        fieldCard.addView(linkField)
        column.addView(fieldCard)

        statusLine = TextView(this).apply {
            textSize = 13f; setTextColor(accent); setPadding(dp(16), 0, dp(16), dp(6))
            visibility = View.GONE
        }
        column.addView(statusLine)

        // Task list (active + history in one list, newest first)
        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(-1, 0, 1f)
            isFillViewport = true
        }
        listBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(2), dp(12), dp(90))
        }
        scroll.addView(listBox)
        column.addView(scroll)

        root.addView(column, FrameLayout.LayoutParams(-1, -1))

        // Non-blocking progress circle, bottom corner above thumb bar
        circle = ProgressCircle(this, accent, cardStroke).apply {
            visibility = View.GONE
            setOnClickListener { toast(circleLabel()) }
        }
        root.addView(circle, FrameLayout.LayoutParams(dp(56), dp(56),
            Gravity.BOTTOM or Gravity.END).apply { marginEnd = dp(14); bottomMargin = dp(92) })

        // Thumb-zone bottom actions: Paste | Grab (big) | Torrent
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(14))
            background = GradientDrawable().apply {
                setColor(if (glass) Color.argb(70, 20, 24, 38) else Color.parseColor("#10141D"))
                cornerRadii = floatArrayOf(dp(24).toFloat(), dp(24).toFloat(), dp(24).toFloat(),
                    dp(24).toFloat(), 0f, 0f, 0f, 0f)
                setStroke(dp(1), cardStroke)
            }
        }
        bottom.addView(pill("Paste", false) { pasteAndGrab() })
        bottom.addView(pill("Grab it", true) { grabFromField() }.apply {
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) }
            textSize = 17f; setPadding(dp(16), dp(14), dp(16), dp(14))
        })
        bottom.addView(pill("Torrent", false) { pickTorrent() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = 0
        })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))

        // Status/navigation/cutout insets on every surface: header
        // pills never sit under the status bar, thumb bar and sheets
        // clear the nav bar (targetSdk 35 is edge-to-edge).
        root.setOnApplyWindowInsetsListener { _, insets ->
            val (l, t, r, b) = systemInsets(insets)
            column.setPadding(l, t, r, 0)
            (bottom.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = b; leftMargin = l; rightMargin = r
            }
            (circle.layoutParams as FrameLayout.LayoutParams).bottomMargin =
                dp(92) + b
            bottom.requestLayout(); circle.requestLayout()
            insets
        }
        root.requestApplyInsets()

        setContentView(root)
    }

    private fun circleLabel(): String {
        val active = GrabEngine.tasks.filter { it.state == TaskState.RUNNING }
        return if (active.isEmpty()) "No active download"
        else active.joinToString("\n") { "${it.title}: ${(it.progress * 100).toInt()}%" }
    }

    // ---------- Rendering ----------
    private fun render() {
        if (!::listBox.isInitialized) return
        if (::usageLine.isInitialized) {
            val sb = StringBuilder("Today: ${fmtSize(GrabEngine.dailyUsedBytes())}")
            if (GrabEngine.dailyLimitBytes() > 0)
                sb.append(" / ${LimitOptions.dailyLabel(GrabEngine.dailyLimitBytes())}")
            if (GrabEngine.speedLimitBps() > 0)
                sb.append(" · Speed limit ${LimitOptions.speedLabel(GrabEngine.speedLimitBps())}")
            if (GrabEngine.dailyLimitReached())
                sb.append(" · Daily limit reached — Resume overrides today")
            usageLine.text = sb.toString()
            usageLine.setTextColor(
                if (GrabEngine.dailyLimitReached()) danger else textDim)
        }
        listBox.removeAllViews()
        val tasks = synchronized(GrabEngine.tasks) { GrabEngine.tasks.toList() }
        if (tasks.isEmpty()) {
            listBox.addView(TextView(this).apply {
                text = "Nothing yet.\nShare a TikTok/YouTube video to Grab, paste a file link, or open a magnet — it downloads here and lands in Download/Grab (shows in Recent)."
                textSize = 14f; setTextColor(textDim); setPadding(dp(6), dp(18), dp(6), dp(6))
            })
        }
        for (t in tasks) listBox.addView(taskCard(t))
        val running = tasks.filter { it.state == TaskState.RUNNING }
        if (running.isEmpty()) circle.visibility = View.GONE
        else {
            circle.visibility = View.VISIBLE
            circle.progress = running.map { it.progress }.average().toFloat()
            circle.invalidate()
        }
    }

    private fun taskCard(t: GrabTask): View {
        val box = cardBox()
        box.addView(TextView(this).apply {
            text = t.title; textSize = 15f; setTextColor(textMain)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            maxLines = 2
        })
        val meta = StringBuilder()
        meta.append(t.status)
        if (t.total > 0) meta.append(" · ${fmtSize(t.downloaded)} / ${fmtSize(t.total)} · ${(t.progress * 100).toInt()}%")
        else if (t.downloaded > 0) meta.append(" · ${fmtSize(t.downloaded)}")
        if (t.state == TaskState.RUNNING && t.speedBps > 0) meta.append(" · ${fmtSize(t.speedBps)}/s")
        if (t.state == TaskState.DONE && t.resultPath != null) meta.append("\n${t.resultPath}")
        box.addView(TextView(this).apply {
            text = meta.toString(); textSize = 12.5f; setTextColor(textDim)
            setPadding(0, dp(3), 0, dp(6))
        })
        if (t.state == TaskState.RUNNING || t.state == TaskState.QUEUED || t.state == TaskState.PAUSED) {
            box.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                max = 1000; progress = (t.progress * 1000).toInt()
                isIndeterminate = t.total == 0L && t.state == TaskState.RUNNING
                progressTintList = android.content.res.ColorStateList.valueOf(accent)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(cardStroke)
                layoutParams = LinearLayout.LayoutParams(-1, dp(6)).apply { bottomMargin = dp(8) }
            })
        }
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        when (t.state) {
            TaskState.RUNNING, TaskState.QUEUED ->
                row.addView(pill("Pause", false) { GrabEngine.pause(t); render() })
            TaskState.PAUSED, TaskState.FAILED ->
                row.addView(pill("Resume", true) { GrabEngine.resume(t); render() })
            TaskState.DONE -> {
                row.addView(pill("Open", true) { openTask(t) })
                row.addView(pill("SHA-256", false) { showSha(t) })
            }
            TaskState.CANCELLED ->
                row.addView(pill("Retry", true) { GrabEngine.resume(t); render() })
        }
        // destructive / secondary away from thumb path, in ⋯ sheet
        row.addView(pill("⋯", false) { taskMenu(t) })
        box.addView(row)
        return box
    }

    private fun taskMenu(t: GrabTask) {
        pillSheet(t.title, t.status, cancelLabel = "Cancel") {
            val actions = mutableListOf(SheetAction("Copy link") {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("link", t.url))
                toast("Link copied")
            })
            if (t.state == TaskState.DONE)
                actions += SheetAction("Open in Files") { openTask(t, inFiles = true) }
            if (t.state == TaskState.RUNNING || t.state == TaskState.QUEUED ||
                t.state == TaskState.PAUSED)
                actions += SheetAction("Cancel download", danger = true) {
                    confirm("Cancel this download?",
                        "Progress is kept — Resume continues where it stopped.",
                        "Yes, cancel") { GrabEngine.cancel(t); render() }
                }
            actions += SheetAction("Remove from list", danger = true) {
                confirm("Remove from list?",
                    "The downloaded file in Download/Grab is not deleted.",
                    "Yes, remove") { GrabEngine.remove(t); render() }
            }
            actions
        }
    }

    private fun confirm(title: String, body: String, yesLabel: String,
                        action: () -> Unit) {
        pillSheet(title, body, cancelLabel = "Keep") {
            listOf(SheetAction(yesLabel, filled = true) { action() })
        }
    }

    // ---------- Settings + update check ----------
    private fun prefs() = getSharedPreferences("grab", MODE_PRIVATE)
    private fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "1.6"

    private fun showSettings() {
        pillSheet("Settings",
            "Grab ${appVersion()} by HIZVOICE · downloads save to Download/Grab",
            cancelLabel = "Close") {
            val auto = prefs().getBoolean("autoUpdateCheck", true)
            listOf(
                SheetAction(
                    "Wi-Fi only — " + if (GrabEngine.wifiOnly) "On" else "Off",
                    filled = GrabEngine.wifiOnly, keepOpen = true) {
                    GrabEngine.updateWifiOnly(!GrabEngine.wifiOnly)
                    toast(if (GrabEngine.wifiOnly) "Downloads wait for Wi-Fi"
                          else "Downloads use any connection")
                },
                SheetAction(
                    "Speed limit — " +
                        LimitOptions.speedLabel(GrabEngine.speedLimitBps())) {
                    showSpeedLimitPicker()
                },
                SheetAction(
                    "Daily data limit — " +
                        LimitOptions.dailyLabel(GrabEngine.dailyLimitBytes()) +
                        " (today ${fmtSize(GrabEngine.dailyUsedBytes())})") {
                    showDailyLimitPicker()
                },
                SheetAction("Theme — Classic", filled = !glass) {
                    if (glass) { setGlass(false) } else showSettings()
                },
                SheetAction("Theme — Liquid Glass", filled = glass) {
                    if (!glass) { setGlass(true) } else showSettings()
                },
                SheetAction(
                    "Auto update check — " + if (auto) "On" else "Off",
                    filled = auto, keepOpen = true) {
                    prefs().edit().putBoolean("autoUpdateCheck", !auto).apply()
                    toast(if (!auto) "Grab checks for updates on launch (once a day)"
                          else "Auto update check off")
                },
                SheetAction("Check for updates now", filled = true) {
                    checkUpdates(manual = true)
                }
            )
        }
    }

    private fun showSpeedLimitPicker() {
        pillSheet("Speed limit",
            "Total cap across all downloads. Applies live to " +
            "downloads already running.",
            cancelLabel = "Back") {
            LimitOptions.speedBps.mapIndexed { i, bps ->
                SheetAction(LimitOptions.speedLabels[i],
                    filled = GrabEngine.speedLimitBps() == bps) {
                    GrabEngine.setSpeedLimit(bps)
                    toast(if (bps == 0L) "Speed limit off"
                          else "Speed limit ${LimitOptions.speedLabels[i]}")
                    render(); showSettings()
                }
            }
        }
    }

    private fun showDailyLimitPicker() {
        pillSheet("Daily data limit",
            "Today so far: ${fmtSize(GrabEngine.dailyUsedBytes())}. " +
            "When the limit is hit downloads pause; Resume " +
            "overrides for today, or wait for the midnight reset.",
            cancelLabel = "Back") {
            LimitOptions.dailyBytes.mapIndexed { i, bytes ->
                SheetAction(LimitOptions.dailyLabels[i],
                    filled = GrabEngine.dailyLimitBytes() == bytes) {
                    GrabEngine.setDailyLimit(bytes)
                    toast(if (bytes == 0L) "Daily limit off"
                          else "Daily limit ${LimitOptions.dailyLabels[i]}")
                    render(); showSettings()
                }
            }
        }
    }

    private fun setGlass(on: Boolean) {
        glass = on
        prefs().edit().putBoolean("glass", glass).apply()
        buildUi(); render()
        showSettings() // reopen in the new theme so the change is visible
    }

    private fun maybeAutoUpdateCheck() {
        // Default on, at most once a day, silent unless an update exists.
        if (!prefs().getBoolean("autoUpdateCheck", true)) return
        val last = prefs().getLong("lastAutoUpdateCheck", 0L)
        if (System.currentTimeMillis() - last < 24L * 60 * 60 * 1000) return
        prefs().edit().putLong("lastAutoUpdateCheck",
            System.currentTimeMillis()).apply()
        checkUpdates(manual = false)
    }

    private fun checkUpdates(manual: Boolean) {
        if (manual) setStatus("Checking for updates…")
        thread {
            val result = UpdateCheck.check(appVersion())
            ui.post {
                if (manual) {
                    setStatus(null)
                    pillSheet("Updates", result.message, cancelLabel = "Close") {
                        if (result.kind == UpdateKind.UPDATE_AVAILABLE &&
                            result.url != null)
                            listOf(SheetAction("Open release", filled = true) {
                                runCatching {
                                    startActivity(Intent(Intent.ACTION_VIEW,
                                        Uri.parse(result.url)))
                                }.onFailure { toast("Could not open the release page") }
                            })
                        else emptyList()
                    }
                } else if (result.kind == UpdateKind.UPDATE_AVAILABLE) {
                    setStatus(result.message + " — Settings, Check for updates now")
                }
            }
        }
    }

    // ---------- Actions ----------
    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_LONG).show()

    private fun setStatus(msg: String?) {
        ui.post {
            statusLine.text = msg ?: ""
            statusLine.visibility = if (msg.isNullOrBlank()) View.GONE else View.VISIBLE
        }
    }

    private fun pasteAndGrab() {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
        if (text.isNullOrBlank()) { toast("Clipboard is empty — copy a link first"); return }
        linkField.setText(text)
        grab(text)
    }

    private fun grabFromField() {
        val text = linkField.text.toString().trim()
        if (text.isBlank()) { toast("Paste a link first, or tap Paste"); return }
        grab(text)
    }

    private fun pickTorrent() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-bittorrent", "application/octet-stream"))
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(intent, 42)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 42 && resultCode == RESULT_OK) {
            data?.data?.let { uri -> openTorrentUri(uri) }
        }
    }

    private fun openTorrentUri(uri: Uri) {
        thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: throw IllegalStateException("Could not read that file")
                if (bytes.size > 20_000_000) throw IllegalStateException("That .torrent is too large")
                val name = uri.lastPathSegment ?: "torrent"
                val t = GrabEngine.enqueueTorrentFile(bytes, name)
                setStatus("Torrent added: ${t.title}")
                ui.post { render() }
            } catch (e: Exception) {
                ui.post { toast("Torrent failed: ${e.message}") }
            }
        }
    }

    /** Entry point for paste/share/view. */
    fun grab(raw: String) {
        val url = extractUrl(raw) ?: raw.trim()
        when {
            url.startsWith("magnet:") -> {
                runCatching { GrabEngine.enqueueMagnet(url) }
                    .onSuccess { setStatus("Magnet added — finding peers"); render() }
                    .onFailure { toast("Bad magnet link: ${it.message}") }
            }
            url.endsWith(".torrent", ignoreCase = true) || url.contains(".torrent?") -> {
                setStatus("Fetching .torrent file…")
                thread {
                    try {
                        val conn = (java.net.URL(url).openConnection()
                            as java.net.HttpURLConnection).apply {
                            connectTimeout = 15000; readTimeout = 30000
                            instanceFollowRedirects = true
                            StreamHeaders.default().copy(
                                accept = "application/x-bittorrent,*/*").applyTo(this)
                        }
                        if (conn.responseCode !in 200..299)
                            throw IllegalStateException("Server refused (HTTP ${conn.responseCode})")
                        val bytes = conn.inputStream.use { it.readBytes() }
                        val t = GrabEngine.enqueueTorrentFile(bytes, url)
                        setStatus("Torrent added: ${t.title}")
                        ui.post { render() }
                    } catch (e: Exception) {
                        setStatus(null); ui.post { toast("Torrent fetch failed: ${e.message}") }
                    }
                }
            }
            LinkExtractor.isPageLink(url) -> extractAndChoose(url)
            url.startsWith("http://") || url.startsWith("https://") -> {
                val name = url.substringBefore('?').substringAfterLast('/')
                    .ifBlank { "download" }
                val decoded = runCatching { java.net.URLDecoder.decode(name, "UTF-8") }.getOrDefault(name)
                GrabEngine.enqueueHttp(url, decoded, DownloadNaming.ensureExtension(
                    DownloadNaming.sanitizeTitle(decoded.substringBeforeLast('.')) +
                        decoded.substringAfterLast('.', "").let { if (it.isNotBlank()) ".$it" else "" },
                    null))
                setStatus("Downloading direct file"); render()
            }
            else -> toast("That does not look like a link Grab can use")
        }
    }

    private fun extractAndChoose(url: String) {
        setStatus("Reading page for video streams…")
        thread {
            try {
                val result = LinkExtractor.extract(url)
                ui.post {
                    setStatus(null)
                    // Picker ALWAYS shows — even a single stream —
                    // so video vs audio is Hizvoice's choice, never a
                    // silent default. Order: No watermark, Normal
                    // (qualities), Audio only.
                    val ordered = result.options.sortedBy {
                        when (it.kind) {
                            ExtractKind.NO_WATERMARK -> 0
                            ExtractKind.NORMAL -> 1
                            ExtractKind.AUDIO -> 2
                        }
                    }
                    pillSheet(result.title,
                        "Choose what to download — nothing starts until you tap a pill.",
                        cancelLabel = "Cancel") {
                        val actions = ordered.mapIndexed { i, opt ->
                            SheetAction(opt.label, filled = i == 0) {
                                GrabEngine.enqueueHttp(opt.url, result.title,
                                    DownloadNaming.fileName(result.title, opt.ext),
                                    headers = opt.headers,
                                    sourceUrl = result.sourceUrl.ifBlank { url },
                                    optionLabel = opt.label,
                                    audioOnly = opt.audioOnly,
                                    companionUrl = opt.companionUrl)
                                setStatus("Downloading: ${opt.label}")
                                render()
                            }
                        }.toMutableList()
                        if (ordered.none { it.kind == ExtractKind.AUDIO })
                            actions += SheetAction(
                                "Audio only — not exposed by this page",
                                keepOpen = true) {
                                toast("This page exposes no separate audio " +
                                    "stream — pick a video pill above")
                            }
                        actions
                    }
                }
            } catch (e: Exception) {
                setStatus(null)
                ui.post { toast("Extract failed: ${e.message}") }
            }
        }
    }

    private fun extractUrl(text: String): String? =
        Regex("""(magnet:\?[^\s]+|https?://[^\s]+)""").find(text)?.value?.trimEnd(')', ']', '"', '\'')

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return
                linkField.setText(extractUrl(text) ?: text)
                grab(text)
            }
            Intent.ACTION_VIEW -> {
                val data = intent.data ?: return
                if (data.scheme == "magnet") {
                    linkField.setText(data.toString()); grab(data.toString())
                } else openTorrentUri(data)
            }
        }
    }

    private fun openTask(t: GrabTask, inFiles: Boolean = false) {
        val uri = t.resultUri?.let { Uri.parse(it) }
        if (uri == null) { toast("File location unknown — check Download/Grab"); return }
        val mime = MimeTypeMap.getSingleton()
            .getMimeTypeFromExtension(t.fileName.substringAfterLast('.', "").lowercase())
            ?: "*/*"
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mime)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (inFiles) setPackage("com.hizvoice.filemanger")
        }
        runCatching { startActivity(intent) }
            .onFailure {
                if (inFiles) { toast("Files app not found — opening normally"); openTask(t) }
                else toast("No app can open this file")
            }
    }

    private fun showSha(t: GrabTask) {
        val sha = t.sha256
        if (sha == null) { toast("SHA not computed for this download"); return }
        pillSheet("SHA-256", sha, cancelLabel = "Close") {
            listOf(SheetAction("Copy", filled = true) {
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(ClipData.newPlainText("sha256", sha))
                toast("SHA-256 copied")
            })
        }
    }

    private fun fmtSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
        else -> "%.2f GB".format(bytes / 1073741824.0)
    }
}

/** Non-blocking progress ring, bottom corner. */
class ProgressCircle(context: Context, private val accent: Int, private val track: Int) : View(context) {
    var progress: Float = 0f
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
    }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val stroke = width * 0.11f
        paint.strokeWidth = stroke
        val rect = RectF(stroke, stroke, width - stroke, height - stroke)
        paint.color = track
        canvas.drawArc(rect, 0f, 360f, false, paint)
        paint.color = accent
        canvas.drawArc(rect, -90f, 360f * progress.coerceIn(0f, 1f), false, paint)
        textPaint.textSize = width * 0.26f
        canvas.drawText("${(progress * 100).toInt()}%", width / 2f,
            height / 2f - (textPaint.descent() + textPaint.ascent()) / 2, textPaint)
    }
}
