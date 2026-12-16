package com.meraj.niceexcel

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.os.SystemClock
import android.text.InputType
import android.view.Gravity
import android.view.inputmethod.InputMethodManager
import android.widget.*
import android.widget.FrameLayout
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.max
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : Activity() {
    private var rowCount = 50
    private val colLimit = 26
    private val sheets = linkedMapOf<String, MutableMap<String,String>>()
    private val styles = linkedMapOf<String, MutableMap<String, CellStyle>>()
    // OOXML merged ranges, keyed by worksheet name (e.g. A1:B3).
    private val mergedRangesBySheet = linkedMapOf<String, MutableList<String>>()
    private var reportingMetadata: String? = null
    // Native validation rules are scoped to their worksheet and retained for this workbook session.
    private val dataValidationRulesBySheet = linkedMapOf<String, MutableList<DataValidationRule>>()
    private val conditionalFormattingRulesBySheet = linkedMapOf<String, MutableList<ConditionalFormatRule>>()

    /** Keep app-owned validation rules inside the existing hidden XLSX metadata sheet. */
    private fun workbookMetadataForSave(): String? {
        if (dataValidationRulesBySheet.isEmpty() && conditionalFormattingRulesBySheet.isEmpty()) return reportingMetadata
        val root = org.json.JSONObject()
            .put("_niceExcelAppMetadataVersion", 1)
            .put("originalReportingMetadata", reportingMetadata ?: org.json.JSONObject.NULL)
        val rules = org.json.JSONArray()
        dataValidationRulesBySheet.forEach { (sheet, entries) ->
            entries.forEach { rule ->
                rules.put(org.json.JSONObject()
                    .put("sheet", sheet)
                    .put("range", rule.range)
                    .put("type", rule.type.name)
                    .put("allowedValues", org.json.JSONArray(rule.allowedValues))
                    .put("minimum", rule.minimum ?: org.json.JSONObject.NULL)
                    .put("maximum", rule.maximum ?: org.json.JSONObject.NULL))
            }
        }
        root.put("dataValidationRules", rules)
        val conditionalRules = org.json.JSONArray()
        conditionalFormattingRulesBySheet.forEach { (sheet, entries) -> entries.forEach { rule ->
            conditionalRules.put(org.json.JSONObject().put("sheet", sheet).put("id", rule.id).put("type", rule.type).put("range", rule.range).put("operator", rule.operator).put("value", rule.value ?: org.json.JSONObject.NULL).put("value2", rule.value2 ?: org.json.JSONObject.NULL).put("text", rule.text).put("fillColor", rule.fillColor ?: org.json.JSONObject.NULL).put("fontColor", rule.fontColor ?: org.json.JSONObject.NULL).put("stopIfTrue", rule.stopIfTrue))
        } }
        root.put("conditionalFormattingRules", conditionalRules)
        return root.toString()
    }

    /** Decode our metadata envelope while leaving third-party/legacy metadata untouched. */
    private fun restoreWorkbookMetadata(raw: String?) {
        dataValidationRulesBySheet.clear()
        conditionalFormattingRulesBySheet.clear()
        reportingMetadata = raw
        if (raw.isNullOrBlank()) return
        try {
            val root = org.json.JSONObject(raw)
            if (root.optInt("_niceExcelAppMetadataVersion", -1) != 1) return
            reportingMetadata = if (root.isNull("originalReportingMetadata")) null else root.optString("originalReportingMetadata", null)
            val rules = root.optJSONArray("dataValidationRules") ?: org.json.JSONArray()
            for (i in 0 until rules.length()) {
                val item = rules.optJSONObject(i) ?: continue
                val sheet = item.optString("sheet")
                val range = item.optString("range").uppercase(Locale.ROOT)
                val type = runCatching { DataValidationRule.Type.valueOf(item.optString("type")) }.getOrNull() ?: continue
                val valuesJson = item.optJSONArray("allowedValues") ?: org.json.JSONArray()
                val values = (0 until valuesJson.length()).mapNotNull { valuesJson.optString(it).takeIf(String::isNotBlank) }
                val minimum = if (item.isNull("minimum")) null else item.optDouble("minimum").takeIf(Double::isFinite)
                val maximum = if (item.isNull("maximum")) null else item.optDouble("maximum").takeIf(Double::isFinite)
                val rule = DataValidationRule(sheet, range, type, values, minimum, maximum)
                if (sheets.containsKey(sheet) && rule.validateDefinition() == null) {
                    dataValidationRulesBySheet.getOrPut(sheet) { mutableListOf() }.add(rule)
                }
            }
            val conditionalRules = root.optJSONArray("conditionalFormattingRules") ?: org.json.JSONArray()
            for (i in 0 until conditionalRules.length()) {
                val item = conditionalRules.optJSONObject(i) ?: continue
                val sheet = item.optString("sheet")
                fun nullable(name: String): String? = if (item.isNull(name)) null else item.optString(name).takeIf(String::isNotBlank)
                val rule = ConditionalFormatRule(id = item.optString("id"), type = item.optString("type"), range = item.optString("range").uppercase(Locale.ROOT), operator = item.optString("operator", "greaterThan"), value = nullable("value"), value2 = nullable("value2"), text = item.optString("text"), fillColor = nullable("fillColor"), fontColor = nullable("fontColor"), stopIfTrue = item.optBoolean("stopIfTrue", false))
                if (sheets.containsKey(sheet) && ConditionalFormatting.validate(rule) == null) conditionalFormattingRulesBySheet.getOrPut(sheet) { mutableListOf() }.add(rule)
            }
        } catch (_: Exception) {
            // An unrelated legacy reportingMetadata value must remain preserved.
        }
    }
    private var filterColumn: String? = null
    private var filterText: String? = null
    private val filterCriteria = linkedMapOf<String, String>()
    private var filterFillColor: Int? = null
    private var tableHeaderRow: Int? = null
    private var sheetName = "Sheet1"
    private var selected = "A1"
    private var activeTopSection = "Home"
    private var dayPaletteIndex = 0
    private var darkMode = false
    private data class DayPalette(
        val name: String, val primary: Int, val pale: Int, val ink: Int,
        val soft: Int, val border: Int, val light: Int, val accent: Int, val gridLine: Int, val highlight: Int
    )
    private val dayPalettes = listOf(
DayPalette("Green", Color.rgb(17,94,57), Color.rgb(209,250,229), Color.rgb(6,78,59), Color.rgb(227,244,234), Color.rgb(204,218,209), Color.rgb(213,229,218), Color.rgb(21,93,66), Color.rgb(220,228,222), Color.rgb(209,250,229)),
DayPalette("Ocean Blue", Color.rgb(30,86,150), Color.rgb(219,234,254), Color.rgb(30,64,115), Color.rgb(230,240,255), Color.rgb(190,210,238), Color.rgb(214,228,247), Color.rgb(37,99,235), Color.rgb(214,224,239), Color.rgb(219,234,254)),
DayPalette("Royal Purple", Color.rgb(105,55,150), Color.rgb(237,224,255), Color.rgb(76,29,120), Color.rgb(245,237,255), Color.rgb(215,196,238), Color.rgb(230,215,246), Color.rgb(126,58,180), Color.rgb(226,216,237), Color.rgb(237,224,255)),
DayPalette("Teal", Color.rgb(0,105,105), Color.rgb(204,251,241), Color.rgb(17,78,78), Color.rgb(224,247,244), Color.rgb(180,222,216), Color.rgb(205,232,228), Color.rgb(13,148,136), Color.rgb(211,229,225), Color.rgb(204,251,241)),
DayPalette("Sunset Orange", Color.rgb(180,83,9), Color.rgb(255,237,213), Color.rgb(124,45,18), Color.rgb(255,244,230), Color.rgb(240,205,174), Color.rgb(247,224,202), Color.rgb(234,120,35), Color.rgb(239,222,205), Color.rgb(255,237,213)),
DayPalette("Ruby Red", Color.rgb(159,35,55), Color.rgb(255,228,230), Color.rgb(136,19,35), Color.rgb(255,239,240), Color.rgb(239,190,196), Color.rgb(247,215,219), Color.rgb(190,45,65), Color.rgb(239,216,219), Color.rgb(255,228,230)),
DayPalette("Rose Pink", Color.rgb(157,45,105), Color.rgb(252,231,243), Color.rgb(131,24,85), Color.rgb(253,242,248), Color.rgb(235,195,218), Color.rgb(246,218,235), Color.rgb(219,39,119), Color.rgb(239,220,232), Color.rgb(252,231,243)),
DayPalette("Indigo", Color.rgb(67,56,150), Color.rgb(224,231,255), Color.rgb(49,46,129), Color.rgb(238,240,255), Color.rgb(194,199,239), Color.rgb(216,220,248), Color.rgb(79,70,229), Color.rgb(219,221,241), Color.rgb(224,231,255)),
DayPalette("Earth Brown", Color.rgb(120,72,38), Color.rgb(245,230,211), Color.rgb(92,51,23), Color.rgb(250,242,232), Color.rgb(225,204,180), Color.rgb(238,222,202), Color.rgb(161,98,50), Color.rgb(235,224,210), Color.rgb(245,230,211)),
DayPalette("Slate Gray", Color.rgb(71,85,105), Color.rgb(226,232,240), Color.rgb(51,65,85), Color.rgb(241,245,249), Color.rgb(203,213,225), Color.rgb(222,229,238), Color.rgb(100,116,139), Color.rgb(222,228,235), Color.rgb(226,232,240)),
DayPalette("Black", Color.rgb(24,28,36), Color.rgb(238,238,238), Color.rgb(20,20,20), Color.rgb(250,250,250), Color.rgb(205,205,205), Color.rgb(225,225,225), Color.rgb(65,78,98), Color.rgb(65,78,98), Color.rgb(220,220,220)),
    )
    private fun themedColor(color: Int): Int {
        val p = dayPalettes[dayPaletteIndex.coerceIn(dayPalettes.indices)]
        if (darkMode) return when (color) {
            Color.rgb(17,94,57), Color.rgb(21,93,66) -> p.primary
            Color.rgb(209,250,229), Color.rgb(207,239,220) -> Color.rgb(35,48,68)
            Color.rgb(6,78,59), Color.rgb(34,75,54), Color.rgb(35,70,50), Color.rgb(45,65,54) -> Color.rgb(232,240,250)
            Color.rgb(227,244,234), Color.rgb(236,246,239), Color.rgb(232,240,235), Color.rgb(225,242,232), Color.rgb(231,237,233) -> Color.rgb(20,29,44)
            Color.rgb(204,218,209), Color.rgb(198,207,214) -> Color.rgb(43,57,77)
            Color.rgb(213,229,218), Color.rgb(224,232,239) -> Color.rgb(31,44,64)
            Color.rgb(174,187,198) -> Color.rgb(65,82,106)
            Color.rgb(24,32,39) -> Color.rgb(235,241,250)
            Color.rgb(55,67,77) -> Color.rgb(190,204,224)
            else -> color
        }
        return when (color) {
            Color.rgb(17,94,57), Color.rgb(21,93,66) -> p.primary
            Color.rgb(209,250,229), Color.rgb(207,239,220) -> p.pale
            Color.rgb(6,78,59), Color.rgb(34,75,54), Color.rgb(35,70,50), Color.rgb(45,65,54) -> p.ink
            Color.rgb(227,244,234), Color.rgb(236,246,239), Color.rgb(232,240,235), Color.rgb(225,242,232), Color.rgb(231,237,233) -> p.soft
            Color.rgb(204,218,209), Color.rgb(198,207,214) -> p.border
            Color.rgb(213,229,218), Color.rgb(224,232,239) -> p.light
            Color.rgb(174,187,198) -> p.gridLine
            else -> color
        }
    }
    private fun themedSurface(color: Int): Int {
        if (!darkMode) return themedColor(color)
        return when (color) {
            Color.WHITE -> Color.BLACK
            Color.rgb(245,247,249) -> Color.rgb(11,16,32)
            Color.rgb(232,240,235), Color.rgb(227,244,234), Color.rgb(236,246,239) -> Color.rgb(18,26,43)
            Color.rgb(225,242,232), Color.rgb(224,232,239), Color.rgb(213,229,218), Color.rgb(231,237,233) -> Color.rgb(25,37,56)
            else -> themedColor(color)
        }
    }

    private fun themedCellTextColor(color: Int): Int {
        if (!darkMode) return themedColor(color)
        // Existing workbooks may store explicit dark font colours. On a black
        // sheet those colours become invisible, so lift only low-luminance text.
        val luminance = (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000
        return if (luminance < 145) Color.rgb(235,241,250) else color
    }

    private fun updateSystemBars() {
        // Black Theme must override the selected day-palette accent.
        window.statusBarColor = if (darkMode) Color.BLACK
            else dayPalettes[dayPaletteIndex.coerceIn(dayPalettes.indices)].primary
        window.navigationBarColor = if (darkMode) Color.BLACK else Color.rgb(20,30,40)
        window.decorView.systemUiVisibility = 0
    }

    private fun toggleDarkTheme() {
        darkMode = !darkMode
        getSharedPreferences("niceexcel_theme", MODE_PRIVATE).edit()
            .putBoolean("dark_mode", darkMode)
            .putInt("day_palette_index", dayPaletteIndex)
            .putInt("day_palette_primary", dayPalettes[dayPaletteIndex].primary)
            .apply()
        updateSystemBars()
        val currentSheet = sheetName
        val currentCell = selected
        buildUi()
        sheetName = currentSheet
        selected = currentCell
        render()
        showTopMenu(activeTopSection)
        status.text = if (darkMode) "Black theme applied" else "Day theme applied"
    }

    private fun chooseDayPalette() {
        val names = dayPalettes.map { it.name }.toTypedArray()
        android.app.AlertDialog.Builder(this)
            .setTitle("Choose Day Mode Colour")
            .setSingleChoiceItems(names, dayPaletteIndex) { dialog, which ->
                dayPaletteIndex = which
                darkMode = dayPalettes[which].name.equals("Black", ignoreCase = true)
                getPreferences(MODE_PRIVATE).edit().putInt("day_palette_index", which).apply()
                getSharedPreferences("niceexcel_theme", MODE_PRIVATE).edit()
                    .putInt("day_palette_index", which)
                    .putInt("day_palette_primary", dayPalettes[which].primary)
                    .putBoolean("dark_mode", darkMode)
                    .apply()
                updateSystemBars()
                dialog.dismiss()
                val currentSheet = sheetName
                val currentCell = selected
                buildUi()
                sheetName = currentSheet
                selected = currentCell
                render()
                showTopMenu(activeTopSection)
                status.text = "${dayPalettes[which].name} day colour applied"
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private var ribbonToolsVisible = false
    private val undoHistory = mutableMapOf<String, MutableList<Map<String, String>>>()
    private val redoHistory = mutableMapOf<String, MutableList<Map<String, String>>>()
    private lateinit var grid: LinearLayout
    private lateinit var verticalScroll: ScrollView
    private lateinit var headerHorizontal: HorizontalScrollView
    private lateinit var frozenRowHorizontal: HorizontalScrollView
    private lateinit var bodyHorizontal: HorizontalScrollView
    private lateinit var columnHeader: LinearLayout
    private lateinit var frozenFirstRow: LinearLayout
    private lateinit var cellName: TextView
    private lateinit var formula: EditText
    private lateinit var status: TextView
    private lateinit var sheetTabs: LinearLayout
    private lateinit var ribbonTools: LinearLayout
    private var pendingCsv = ""
    private var selectedCellView: TextView? = null
    private val cellViews = mutableMapOf<String, TextView>()
    // Cache each cell view's rendered background signature. Sheet switching often reuses
    // the same 1,300 TextViews; do not allocate a new GradientDrawable when its appearance
    // (fill, border, selection state) has not actually changed.
    private val appliedCellBackgrounds = java.util.WeakHashMap<TextView, String>()
    private val mergedOriginalTextSizes = java.util.WeakHashMap<TextView, Float>()
    // Formula results are calculated by HyperFormula; reuse them across style-only renders.
    private val formulaDisplayCache = mutableMapOf<String, String>()
    // Array-formula result cells are cached separately; the workbook stores only the anchor formula.
    private val formulaSpillCache = mutableMapOf<String, String>()
    // CPU-heavy data operations run off the UI thread; Android views are updated only on main.
    // Bounded four-worker pool: independent CPU tasks may run in parallel without
    // allowing an unlimited backlog. Never use CallerRunsPolicy because it could
    // accidentally execute expensive work on Android's UI thread.
    private val backgroundExecutor = ThreadPoolExecutor(
        4, 4,
        30L, TimeUnit.SECONDS,
        ArrayBlockingQueue<Runnable>(64),
        { runnable ->
            Thread(runnable, "NiceExcel-Worker").apply { isDaemon = true }
        },
        ThreadPoolExecutor.AbortPolicy()
    )
    private val mainHandler = Handler(Looper.getMainLooper())
    private val filterJobId = AtomicInteger(0)
    private val sortJobId = AtomicInteger(0)
    private val formulaRecalcJobId = AtomicInteger(0)
    // Incremented whenever the UI rebuilds after a workbook mutation; workers must
    // validate this token before committing snapshots computed from older state.
    private val workbookRevision = AtomicInteger(0)
    // Cached pixel-independent column widths from the last full layout.
    private var lastColumnWidths: List<Int> = List(26) { 39 }
    // Widths are cached per sheet so switching sheets does not rescan every workbook cell.
    private val columnWidthsBySheet = mutableMapOf<String, List<Int>>()
    // Build row line counts in one pass and reuse them during grid layout. Null means invalidated.
    private var cachedExplicitLineCountsByRow: Map<Int, Int>? = null
    // Cancels stale frame-batched grid builds when the user switches sheets or rerenders.
    private var renderGeneration = 0
    private val cellAddressRowPattern = Regex("^[A-Z]+(\\d+)$")
    private var lastTapAddress: String? = null
    private var lastTapAt = 0L
    private var editingAddress: String? = null
    // If a user taps another cell while an inline editor is still losing focus,
    // queue that target and start editing it after the previous editor commits.
    private var pendingEditAddress: String? = null
    private var keepEditingOnNextCellTap = false
    // Commits an active inline edit when the IME is dismissed or Android Back is pressed.
    private var activeInlineCommit: (() -> Unit)? = null
    private var activeInlineCommitForCellChange: (() -> Unit)? = null
    // Monotonic edit-session token prevents delayed IME/focus callbacks from committing
    // a newer cell after the user has already moved on.
    private var inlineEditGeneration = 0L
    private var keyboardWasVisible = false
    private var backInvokedCallback: OnBackInvokedCallback? = null
    private var selectedRangeCells: List<String> = emptyList()
    private var selectedRangeLabel: String? = null
    // Rows in this set wrap text into at most two lines; other rows stay single-line.
    private val wrappedRowsBySheet = mutableMapOf<String, MutableSet<Int>>()
    private val wrappedRows get() = wrappedRowsBySheet.getOrPut(sheetName) { mutableSetOf() }

    private val data get() = sheets.getOrPut(sheetName) { mutableMapOf() }
    private val sheetStyles get() = styles.getOrPut(sheetName) { mutableMapOf() }
    private fun styleFor(address: String) = sheetStyles.getOrPut(address) { CellStyle() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val themePrefs = getSharedPreferences("niceexcel_theme", MODE_PRIVATE)
        dayPaletteIndex = themePrefs.getInt("day_palette_index", getPreferences(MODE_PRIVATE).getInt("day_palette_index", 0)).coerceIn(dayPalettes.indices)
        darkMode = themePrefs.getBoolean("dark_mode", false)
        updateSystemBars()
        themePrefs.edit().putInt("day_palette_primary", dayPalettes[dayPaletteIndex].primary).apply()
        if (!restoreLastWorkbook()) {
            sheets["Sheet1"] = mutableMapOf(
                "A1" to "Item", "B1" to "Qty", "C1" to "Price", "D1" to "Total",
                "A2" to "Notebook", "B2" to "3", "C2" to "12.5", "D2" to "=B2*C2",
                "A3" to "Pen", "B3" to "5", "C3" to "2", "D3" to "=B3*C3",
                "A4" to "Grand Total", "D4" to "=SUM(D2:D3)"
            )
            sheets["Sheet2"] = mutableMapOf()
            sheets["Sheet3"] = mutableMapOf()
            styles["Sheet1"] = mutableMapOf()
            styles["Sheet2"] = mutableMapOf()
            styles["Sheet3"] = mutableMapOf()
            val defaultWidths = List(colLimit) { c -> autoFitWidth(colName(c).length) }
            columnWidthsBySheet["Sheet1"] = defaultWidths
            columnWidthsBySheet["Sheet2"] = defaultWidths
            columnWidthsBySheet["Sheet3"] = defaultWidths
        }
        buildUi()
        handleIncomingFileIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingFileIntent(intent)
    }

    /** Open a document shared by Android's file manager without modifying its source. */
    private fun handleIncomingFileIntent(incoming: Intent?) {
        if (incoming == null || (incoming.action != Intent.ACTION_VIEW && incoming.action != Intent.ACTION_SEND)) return
        val uri = incoming.data ?: (incoming.getParcelableExtra(Intent.EXTRA_STREAM) as? android.net.Uri) ?: return
        try {
            val displayName = contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            } ?: uri.lastPathSegment ?: "document"
            val extension = displayName.substringAfterLast('.', "").lowercase(Locale.ROOT)
            val requestCode = when (extension) {
                "csv" -> 12
                "xlsx" -> 14
                else -> {
                    Toast.makeText(this, "Nice Excel supports .xlsx and .csv files", Toast.LENGTH_LONG).show()
                    return
                }
            }
            onActivityResult(requestCode, RESULT_OK, Intent().setData(uri))
        } catch (error: Exception) {
            Log.e("NiceExcel", "Could not open incoming file", error)
            Toast.makeText(this, "Could not open file: ${error.message ?: "unknown error"}", Toast.LENGTH_LONG).show()
        }
    }

    private fun lastWorkbookFile() = java.io.File(filesDir, "niceexcel_last_session.xlsx")

    /** Restore the last locally autosaved workbook before showing the demo workbook. */
    private fun restoreLastWorkbook(): Boolean {
        val file = lastWorkbookFile()
        if (!file.isFile || file.length() <= 0L) return false
        return try {
            val restored = file.inputStream().use { XlsxCodec.read(it) }
            if (restored.sheets.isEmpty()) return false
            sheets.clear(); sheets.putAll(restored.sheets)
            styles.clear(); styles.putAll(restored.styles)
            mergedRangesBySheet.clear()
            restored.mergedRanges.forEach { (name, ranges) -> mergedRangesBySheet[name] = ranges.toMutableList() }
            restoreWorkbookMetadata(restored.reportingMetadata)
            sheetName = getPreferences(MODE_PRIVATE).getString("last_session_sheet", null)
                ?.takeIf { restored.sheets.containsKey(it) } ?: restored.sheets.keys.first()
            selected = getPreferences(MODE_PRIVATE).getString("last_session_cell", "A1") ?: "A1"
            val lastRow = sheets.values.flatMap { it.keys }
                .mapNotNull { Regex("[A-Z]+([0-9]+)").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
                .maxOrNull() ?: 50
            val lastMergeRow = mergedRangesBySheet.values.flatten().flatMap { it.split(":") }
                .mapNotNull { Regex("[A-Z]+([0-9]+)").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
                .maxOrNull() ?: 50
            rowCount = max(50, max(lastRow, lastMergeRow))
            val widths = List(colLimit) { c -> autoFitWidth(colName(c).length) }
            sheets.keys.forEach { name -> columnWidthsBySheet[name] = widths }
            true
        } catch (error: Exception) {
            Log.e("NiceExcel", "Last workbook recovery failed", error)
            false
        }
    }

    /** Atomic internal autosave; this is independent of the user's original file. */
    private fun persistLastWorkbook() {
        if (sheets.isEmpty()) return
        try {
            activeInlineCommit?.invoke()
            val snapshotSheets = sheets.mapValues { it.value.toMap() }
            val snapshotStyles = styles.mapValues { (_, values) -> values.mapValues { it.value.copy() } }
            val snapshotMerges = mergedRangesBySheet.mapValues { it.value.toList() }
            val temp = java.io.File(filesDir, "niceexcel_last_session.tmp")
            java.io.FileOutputStream(temp).use { output ->
                XlsxCodec.write(output, snapshotSheets, snapshotStyles, workbookMetadataForSave(), snapshotMerges)
                output.fd.sync()
            }
            val target = lastWorkbookFile()
            if (!temp.renameTo(target)) {
                temp.copyTo(target, overwrite = true)
                temp.delete()
            }
            getPreferences(MODE_PRIVATE).edit()
                .putString("last_session_sheet", sheetName)
                .putString("last_session_cell", selected)
                .apply()
        } catch (error: Exception) {
            Log.e("NiceExcel", "Local workbook autosave failed", error)
        }
    }

    override fun onStop() {
        // Save a recovery copy even when Android removes the app from recent tasks.
        persistLastWorkbook()
        super.onStop()
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setBackgroundColor(themedSurface(Color.rgb(245,247,249))) }
        // Compact spreadsheet-style menu bar replaces the large app title.
        val menuScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(themedColor(Color.rgb(17, 94, 57)))
        }
        val toolbar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(6), dp(5), dp(6), dp(5))
            setBackgroundColor(themedColor(Color.rgb(17, 94, 57)))
        }
        listOf("File", "Home", "Insert", "Format", "Data", "Advanced", "Formula", "View").forEach { label ->
            val button = tool(label) { showTopMenu(label) }.apply {
                textSize = 13f
                minHeight = dp(34)
                setPadding(dp(12), dp(8), dp(12), dp(8))
                background = roundedToolbarBackground(
                    if (label == activeTopSection) themedColor(Color.rgb(209, 250, 229)) else themedColor(Color.rgb(17, 94, 57)),
                    if (label == activeTopSection) themedColor(Color.rgb(209, 250, 229)) else themedColor(Color.rgb(17, 94, 57)),
                    10
                )
                setTextColor(if (label == activeTopSection) themedColor(Color.rgb(6, 78, 59)) else themedColor(Color.WHITE))
                if (label == activeTopSection) typeface = Typeface.DEFAULT_BOLD
                else typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setOnClickListener {
                    val sameSection = label == activeTopSection
                    if (sameSection && ribbonToolsVisible) {
                        ribbonTools.visibility = android.view.View.GONE
                        (ribbonTools.parent as? android.view.View)?.visibility = android.view.View.GONE
                        ribbonToolsVisible = false
                    } else {
                        activeTopSection = label
                        for (i in 0 until toolbar.childCount) {
                            val tab = toolbar.getChildAt(i) as? TextView ?: continue
                            val active = tab.text.toString() == activeTopSection
                            val tabColor = if (active) themedColor(Color.rgb(209, 250, 229)) else themedColor(Color.rgb(17, 94, 57))
                            tab.background = roundedToolbarBackground(tabColor, tabColor, 10)
                            tab.setTextColor(if (active) themedColor(Color.rgb(6, 78, 59)) else themedColor(Color.WHITE))
                            tab.typeface = if (active) Typeface.DEFAULT_BOLD else Typeface.create("sans-serif-medium", Typeface.NORMAL)
                        }
                        showTopMenu(label)
                        (ribbonTools.parent as? android.view.View)?.visibility = android.view.View.VISIBLE
                        ribbonTools.visibility = android.view.View.VISIBLE
                        ribbonToolsVisible = true
                    }
                }
            }
            toolbar.addView(button, LinearLayout.LayoutParams(-2, -2))
        }
        menuScroll.addView(toolbar)
        root.addView(menuScroll)

        // The active section's tools stay in a slim horizontal row directly below the tabs.
        // This is part of the screen layout, not a dialog, so touching cells won't dismiss it.
        val toolScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setFillViewport(false)
            setBackgroundColor(themedSurface(Color.rgb(232, 240, 235)))
            clipToPadding = false
            overScrollMode = android.view.View.OVER_SCROLL_IF_CONTENT_SCROLLS
        }
        ribbonTools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(7), dp(4), dp(7), dp(4))
            setBackgroundColor(themedSurface(Color.rgb(232, 240, 235)))
        }
        toolScroll.addView(ribbonTools, android.widget.FrameLayout.LayoutParams(-2, dp(42)))
        root.addView(toolScroll, LinearLayout.LayoutParams(-1, dp(44)))
        toolScroll.visibility = android.view.View.GONE

        val formulaBar=LinearLayout(this).apply { orientation=LinearLayout.HORIZONTAL; gravity=Gravity.CENTER_VERTICAL; setPadding(dp(6),dp(4),dp(6),dp(4)); setBackgroundColor(themedSurface(Color.rgb(255,255,255))) }
        cellName=TextView(this).apply { text=selected; textSize=14f; typeface=Typeface.DEFAULT_BOLD; gravity=Gravity.CENTER; setTextColor(if (darkMode) Color.WHITE else themedColor(Color.rgb(17,94,57))); setPadding(dp(10),dp(11),dp(10),dp(11)); setBackgroundColor(themedSurface(Color.rgb(225,242,232))) }
        formulaBar.addView(cellName)
        formula=EditText(this).apply { setSingleLine(true); textSize=14f; hint="Enter value or formula"; inputType=InputType.TYPE_CLASS_TEXT; setPadding(dp(8),dp(3),dp(8),dp(3)); setBackgroundColor(themedSurface(Color.WHITE)); setTextColor(if (darkMode) Color.WHITE else themedCellTextColor(Color.rgb(24,32,39))); setHintTextColor(if (darkMode) Color.rgb(205,215,230) else Color.rgb(126,143,133)); setText(data[selected].orEmpty()); setOnEditorActionListener { _,_,_ -> applyFormula(); true } }
        formulaBar.addView(formula,LinearLayout.LayoutParams(0,-2,1f))
        formulaBar.addView(TextView(this).apply { text="ƒx ▾"; textSize=12f; setTextColor(if (darkMode) Color.WHITE else themedColor(Color.rgb(17,94,57))); setPadding(dp(7),dp(10),dp(7),dp(10)); setOnClickListener { formulaPickerMenu() } })
        root.addView(formulaBar)

        // Keep the column letters and worksheet row 1 outside the vertical scroller.
        // Their horizontal scroll positions are synchronized with the scrolling body.
        // Column letters and frozen row 1 must touch edge-to-edge: no margins,
        // padding, or spacer views between the two header strips.
        columnHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 0)
            clipToPadding = false
        }
        headerHorizontal = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            setPadding(0, 0, 0, 0)
            clipToPadding = false
            clipChildren = false
            addView(columnHeader, FrameLayout.LayoutParams(-2, dp(24)))
        }
        root.addView(headerHorizontal, LinearLayout.LayoutParams(-1, dp(24)).apply {
            setMargins(0, 0, 0, 0)
        })

        frozenFirstRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, 0)
            clipToPadding = false
        }
        frozenRowHorizontal = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            isFillViewport = false
            setPadding(0, 0, 0, 0)
            clipToPadding = false
            clipChildren = false
            addView(frozenFirstRow, FrameLayout.LayoutParams(-2, dp(24)))
        }
        root.addView(frozenRowHorizontal, LinearLayout.LayoutParams(-1, dp(24)).apply {
            setMargins(0, 0, 0, 0)
        })

        bodyHorizontal = HorizontalScrollView(this).apply { isFillViewport=false; isHorizontalScrollBarEnabled=false }
        grid=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; clipChildren = false; clipToPadding = false }
        bodyHorizontal.addView(grid)
        verticalScroll=ScrollView(this).apply { isFillViewport=true; isVerticalScrollBarEnabled=true; addView(bodyHorizontal) }
        root.addView(verticalScroll,LinearLayout.LayoutParams(-1,0,1f))
        val syncScroll = { source: HorizontalScrollView, targets: List<HorizontalScrollView> ->
            source.setOnScrollChangeListener { _, scrollX, _, _, _ ->
                targets.forEach { target -> if (target.scrollX != scrollX) target.scrollTo(scrollX, 0) }
            }
        }
        syncScroll(headerHorizontal, listOf(frozenRowHorizontal, bodyHorizontal))
        syncScroll(frozenRowHorizontal, listOf(headerHorizontal, bodyHorizontal))
        syncScroll(bodyHorizontal, listOf(headerHorizontal, frozenRowHorizontal))

        val sheetTabsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = true
            isFillViewport = false
            overScrollMode = android.view.View.OVER_SCROLL_IF_CONTENT_SCROLLS
            setBackgroundColor(themedColor(Color.rgb(231,237,233)))
        }
        sheetTabs=LinearLayout(this).apply {
            orientation=LinearLayout.HORIZONTAL
            gravity=Gravity.CENTER_VERTICAL
            setPadding(dp(6),dp(5),dp(6),dp(5))
            setBackgroundColor(themedColor(Color.rgb(231,237,233)))
            layoutParams = FrameLayout.LayoutParams(-2, -2)
        }
        sheetTabsScroll.addView(sheetTabs)
        root.addView(sheetTabsScroll, LinearLayout.LayoutParams(-1, -2))
        status=TextView(this).apply { text="Ready • Offline workbook"; textSize=12f; setTextColor(themedColor(Color.WHITE)); setPadding(dp(10),dp(7),dp(10),dp(7)); setBackgroundColor(if (darkMode) Color.rgb(5,9,18) else Color.rgb(20,30,40)) }
        root.addView(status)
        setContentView(root)
        // Save inline edits when the keyboard is dismissed (including Android navigation Back).
        // Capture the current edit-session token: a delayed callback from an old editor must
        // never commit a newer editor opened while the IME was animating closed/open.
        root.viewTreeObserver.addOnGlobalLayoutListener {
            val visibleNow = isSoftKeyboardVisible()
            if (keyboardWasVisible && !visibleNow) {
                val closingGeneration = inlineEditGeneration
                mainHandler.postDelayed({
                    if (!isFinishing && !isDestroyed && !isSoftKeyboardVisible() &&
                        closingGeneration == inlineEditGeneration) {
                        activeInlineCommit?.invoke()
                    }
                }, 220L)
            }
            keyboardWasVisible = visibleNow
        }
        // Android 13+ uses the predictive/system back dispatcher. Handle it explicitly so
        // Back commits/closes an active cell editor rather than leaving a stale editor alive.
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            backInvokedCallback = OnBackInvokedCallback {
                if (editingAddress != null) {
                    activeInlineCommit?.invoke()
                } else {
                    finish()
                }
            }
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                backInvokedCallback!!
            )
        }
        render()
    }

    /**
     * Shared visual styling for native dialogs. Only presentation changes here:
     * titles, surfaces, input fields and action buttons; dialog actions remain untouched.
     */
    private fun AlertDialog.Builder.showProfessional(): AlertDialog {
        val dialog = create()
        dialog.setOnShowListener {
            val deepGreen = themedColor(Color.rgb(21, 93, 66))
            val paleGreen = themedColor(Color.rgb(227, 244, 234))
            val ink = themedColor(Color.rgb(31, 45, 38))
            dialog.window?.setBackgroundDrawable(
                GradientDrawable().apply {
                    setColor(themedColor(Color.rgb(250, 252, 250)))
                    cornerRadius = dp(18).toFloat()
                    setStroke(dp(1), themedColor(Color.rgb(210, 225, 216)))
                }
            )
            dialog.window?.decorView?.setPadding(dp(2), dp(2), dp(2), dp(2))

            val titleView = dialog.findViewById<TextView>(androidxResourceId("alertTitle"))
                ?: dialog.findViewById(android.R.id.title)
            titleView?.apply {
                setTextColor(deepGreen)
                textSize = 19f
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(22), dp(18), dp(22), dp(8))
            }
            val messageView = dialog.findViewById<TextView>(android.R.id.message)
            messageView?.apply {
                setTextColor(ink)
                textSize = 14f
                setLineSpacing(dp(2).toFloat(), 1.05f)
            }

            val positive = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val negative = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            val neutral = dialog.getButton(AlertDialog.BUTTON_NEUTRAL)
            listOf(positive, negative, neutral).forEach { button ->
                button?.apply {
                    textSize = 13f
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    isAllCaps = false
                    setPadding(dp(12), dp(8), dp(12), dp(8))
                    if (this === positive) {
                        setTextColor(themedColor(Color.WHITE))
                        background = GradientDrawable().apply {
                            setColor(deepGreen)
                            cornerRadius = dp(10).toFloat()
                        }
                    } else {
                        setTextColor(deepGreen)
                        background = GradientDrawable().apply {
                            setColor(paleGreen)
                            cornerRadius = dp(10).toFloat()
                            setStroke(dp(1), themedColor(Color.rgb(190, 220, 202)))
                        }
                    }
                }
            }
            styleDialogInputs(dialog.window?.decorView, ink, deepGreen)
            styleDialogList(dialog.window?.decorView, ink, deepGreen, paleGreen)
        }
        dialog.show()
        return dialog
    }

    private fun androidxResourceId(name: String): Int =
        resources.getIdentifier(name, "id", "android")

    private fun styleDialogInputs(view: android.view.View?, textColor: Int, accent: Int) {
        when (view) {
            is EditText -> view.apply {
                setTextColor(textColor)
                setHintTextColor(themedColor(Color.rgb(126, 143, 133)))
                textSize = 14f
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = GradientDrawable().apply {
                    setColor(themedColor(Color.WHITE))
                    cornerRadius = dp(9).toFloat()
                    setStroke(dp(1), themedColor(Color.rgb(198, 216, 204)))
                }
            }
            is android.view.ViewGroup -> {
                for (i in 0 until view.childCount) styleDialogInputs(view.getChildAt(i), textColor, accent)
            }
        }
    }

    private fun styleDialogList(view: android.view.View?, textColor: Int, accent: Int, selectedFill: Int) {
        when (view) {
            is ListView -> view.apply {
                divider = ColorDrawable(themedColor(Color.rgb(226, 235, 229)))
                dividerHeight = dp(1)
                selector = GradientDrawable().apply {
                    setColor(selectedFill)
                    cornerRadius = dp(6).toFloat()
                }
                setPadding(dp(6), dp(4), dp(6), dp(4))
            }
            is android.view.ViewGroup -> {
                for (i in 0 until view.childCount) styleDialogList(view.getChildAt(i), textColor, accent, selectedFill)
            }
        }
    }

    private fun roundedToolbarBackground(fillColor: Int, strokeColor: Int, radiusDp: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(fillColor)
            cornerRadius = dp(radiusDp).toFloat()
            setStroke(dp(1), strokeColor)
        }
    }

    private fun showTopMenu(section: String) {
        val items: List<Pair<String, () -> Unit>> = when (section) {
            "File" -> listOf(
                "New workbook" to { newWorkbook() },
                "Open workbook…" to { openMenu() },
                "Save" to { saveMenu() },
                "Save As…" to { saveMenu() },
                "Export CSV…" to { saveCsv() },
                "Export PDF…" to { savePdf() }
            )
            "Home" -> listOf(
                "Undo" to { undo() }, "Redo" to { redo() },
                "Copy selected cell" to { copySelectedCell() },
                "Paste range from clipboard" to { pasteRangeFromClipboard() },
                "Clear selected cell" to { clearSelectedCell() },
                "Cell formatting…" to { formattingMenu() },
                "Find / Replace…" to { findReplaceMenu() }
            )
            "Insert" -> listOf(
                "Add row at bottom" to { addRows(1) },
                "Add 5 rows at bottom" to { addRows(5) },
                "Add 10 rows at bottom" to { addRows(10) },
                "Duplicate selected row to bottom" to { duplicateSelectedRowToBottom() },
                "Clear selected row…" to { clearSelectedRowConfirm() },
                "Merge Top to Bottom" to { mergeCellsDialog(vertical = true) },
                "Merge Left to Right" to { mergeCellsDialog(vertical = false) },
                "Unmerge selected range…" to { unmergeCellsDialog() },
                "AI Auto Fill…" to { autoFillDialog() },
                "Table tools…" to { tableMenu() },
                "Insert symbol…" to { insertSymbolMenu() }
            )
            "Format" -> listOf(
                "Format cells…" to { formattingMenu() },
                "Range formatting…" to { rangeToolsMenu() },
                "Font size…" to { chooseFontSize() },
                "Text alignment…" to { chooseAlignment() },
                "Number format…" to { chooseNumberFormat() },
                "Selected row: Single / Double line…" to { selectedRowTextModeMenu() },
                "Table styles…" to { tableMenu() }
            )
            "Data" -> listOf(
                "Sort column A → Z" to { sortColumn() },
                "Sort column Z → A" to { sortColumn(descending = true) },
                "Filter column…" to { filterMenu() },
                "Clear filter" to { filterColumn = null; filterText = null; filterCriteria.clear(); filterFillColor = null; refreshFilterVisibility() },
                "Find / Replace…" to { findReplaceMenu() },
                "Workbook data range info" to { val used = usedRange(); status.text = "Used range: A1:${colName(used.second)}${used.first}" }
            )
            "Advanced" -> listOf(
                "Conditional Formatting…" to { conditionalFormattingMenu() },
                "Data Validation…" to { dataValidationMenu() },
                "Data Cleaning…" to { dataCleaningMenu() },
                "Filter by Cell Colour" to { filterByCellColour() },
                "Clear Advanced Filters" to { clearAdvancedFilters() },
                "Pivot Summary…" to { pivotSummaryMenu(false) },
                "Dashboard Builder…" to { pivotSummaryMenu(true) },
                "Formula dependencies…" to { formulaDependenciesMenu() }
            )
            "Formula" -> listOf("Insert function…" to { formulaPickerMenu() }, "Formula dependencies…" to { formulaDependenciesMenu() }, "Formula help" to { formulaHelp() }, "Formula examples" to { formulaHelp() })
            "View" -> buildList {
                add("Choose Colour • ${dayPalettes[dayPaletteIndex].name}" to { chooseDayPalette() })
                add(if (darkMode) "Switch to Day Theme" to { toggleDarkTheme() } else "Switch to Black Theme" to { toggleDarkTheme() })
                add("Refresh cells grid" to { refreshCurrentSheetGrid() })
                add("Refresh current sheet formulas" to { refreshCurrentSheetFormulas() })
                add("Workbook info" to { status.text = "${sheets.size} sheet(s) • $rowCount rows • Offline workbook" })
            }
            else -> listOf(
                "Workbook info" to { status.text = "${sheets.size} sheet(s) • $rowCount rows • Offline workbook" }
            )
        }
        ribbonTools.removeAllViews()
        val compactLabels = mapOf(
            "New workbook" to "＋ New", "Open workbook…" to "Open", "Save" to "Save", "Save As…" to "Save As",
            "Export CSV…" to "CSV", "Export PDF…" to "PDF", "Undo" to "↶ Undo", "Redo" to "↷ Redo", "Copy selected cell" to "Copy",
            "Clear selected cell" to "Clear", "Cell formatting…" to "Format", "Paste range from clipboard" to "Paste Range",
            "Find / Replace…" to "Find", "Table tools…" to "Table", "Insert symbol…" to "Ω Symbols",
            "Merge Top to Bottom" to "Merge ↓", "Merge Left to Right" to "Merge →",
            "Unmerge selected range…" to "Unmerge",
            "Format cells…" to "Cells", "Range formatting…" to "Range", "Font size…" to "Size", "Text alignment…" to "Align",
            "Number format…" to "Number", "Selected row: Single / Double line…" to "↵ Wrap", "Table styles…" to "Styles",
            "Sort column A → Z" to "Sort A→Z", "Sort column Z → A" to "Sort Z→A", "Filter column…" to "Filter", "Clear filter" to "Clear filter", "Find / Replace…" to "Find",
            "Workbook data range info" to "Range info", "Conditional Formatting…" to "Conditional", "Data Validation…" to "Validation", "Data Cleaning…" to "Clean Data", "Filter by Cell Colour" to "Filter Colour", "Clear Advanced Filters" to "Clear Filters", "Pivot Summary…" to "Pivot", "Dashboard Builder…" to "Dashboard", "Formula dependencies…" to "Dependencies", "Insert function…" to "ƒx Insert", "Formula help" to "ƒx Help",
            "Workbook info" to "Info", "Refresh current sheet formulas" to "↻ Refresh"
        )
        items.forEach { item ->
            val label = compactLabels[item.first] ?: item.first
            val isEmphasis = item.first == "AI Auto Fill…"
            val button = TextView(this).apply {
                text = label
                contentDescription = item.first
                textSize = 10.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(if (isEmphasis) themedColor(Color.rgb(25, 74, 132)) else themedColor(Color.rgb(35, 70, 50)))
                setPadding(dp(10), dp(6), dp(10), dp(6))
                background = roundedToolbarBackground(
                    if (isEmphasis) themedSurface(Color.rgb(219, 234, 254)) else themedSurface(Color.WHITE),
                    if (isEmphasis) themedColor(Color.rgb(147, 197, 253)) else themedColor(Color.rgb(204, 218, 209)),
                    9
                )
                elevation = dp(1).toFloat()
                isClickable = true
                isFocusable = true
                setOnClickListener { item.second.invoke() }
            }
            ribbonTools.addView(button, LinearLayout.LayoutParams(-2, dp(32)).apply {
                marginEnd = dp(6)
            })
        }
    }

    private fun copySelectedCell() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("$sheetName!$selected", data[selected].orEmpty()))
        status.text = "Copied $sheetName!$selected"
    }

    private fun clearSelectedCell() {
        AlertDialog.Builder(this).setTitle("Clear cell")
            .setMessage("Clear contents of $sheetName!$selected?")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear") { _, _ ->
                putCell(selected, "")
                render(); formula.setText("")
                status.text = "Cleared $sheetName!$selected"
            }.showProfessional()
    }

    /** Safely paste tab/newline-separated clipboard text into a rectangular range. */
    private fun pasteRangeFromClipboard() {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
            val clip = clipboard?.primaryClip
            if (clip == null || clip.itemCount == 0) {
                status.text = "Clipboard is empty. Copy a table first, then tap Paste Range."
                return
            }

            // Android clipboard items can be plain text, styled text, or URI-backed items.
            // Convert safely and report a recoverable message instead of crashing the app.
            val text = try {
                clip.getItemAt(0).coerceToText(this)?.toString().orEmpty()
            } catch (_: Exception) {
                ""
            }
            if (text.isBlank()) {
                status.text = "Clipboard has no readable text. Copy the table again and retry."
                return
            }

            val normalized = text.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n')
            val rows = normalized.split('\n').map { line -> line.split('\t') }
            val startMatch = Regex("^([A-Z]+)([1-9][0-9]*)$", RegexOption.IGNORE_CASE).matchEntire(selected)
            if (startMatch == null) {
                status.text = "Select a starting cell first"
                return
            }
            val startCol = columnIndex(startMatch.groupValues[1].uppercase(Locale.ROOT))
            val startRow = startMatch.groupValues[2].toIntOrNull() ?: 1
            val maxCols = rows.maxOfOrNull { it.size } ?: 0
            if (maxCols == 0 || rows.isEmpty()) {
                status.text = "No table data found"
                return
            }
            if (startCol < 0 || startCol + maxCols > colLimit) {
                AlertDialog.Builder(this)
                    .setMessage("Pasted data exceeds the ${colLimit}-column grid. Select an earlier starting column.")
                    .setPositiveButton("OK", null).showProfessional()
                return
            }
            if (startRow < 1 || startRow + rows.size - 1 > 10000) {
                status.text = "Pasted data exceeds the 10,000-row safety limit"
                return
            }

            // Validate the complete paste before changing any cell, so a rejected paste is atomic.
            val rejected = rows.flatMapIndexed { ri, row ->
                row.mapIndexedNotNull { ci, value ->
                    val address = "${colName(startCol + ci)}${startRow + ri}"
                    val error = dataValidationRulesBySheet[sheetName].orEmpty()
                        .filter { address in parseCellRange(it.range) }
                        .firstNotNullOfOrNull { it.validateValue(value) }
                    if (error == null) null else "$address: $error"
                }
            }
            if (rejected.isNotEmpty()) {
                status.text = "Paste rejected • ${rejected.take(4).joinToString("; ")}"
                Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                return
            }
            // Keep one undo snapshot before making any changes.
            formulaDisplayCache.clear()
            undoHistory.getOrPut(sheetName) { mutableListOf() }.add(data.toMap())
            redoHistory.getOrPut(sheetName) { mutableListOf() }.clear()
            rows.forEachIndexed { ri, row ->
                row.forEachIndexed { ci, value ->
                    val address = "${colName(startCol + ci)}${startRow + ri}"
                    if (value.isEmpty()) data.remove(address) else data[address] = value
                }
            }
            rowCount = max(rowCount, startRow + rows.size - 1)
            selected = "${colName(startCol)}$startRow"
            render()
            cellName.text = selected
            formula.setText(data[selected].orEmpty())
            status.text = "Pasted ${rows.size} rows × $maxCols columns into $sheetName!$selected"
        } catch (e: Exception) {
            // Clipboard failures must never close the workbook.
            status.text = "Paste failed safely: ${e.message ?: "unsupported clipboard content"}"
        }
    }

    private fun selectedRowTextModeMenu() {
        val row = Regex("^[A-Z]+(\\d+)$").matchEntire(selected)?.groupValues?.get(1)?.toIntOrNull()
        if (row == null) {
            status.text = "Select a cell in the row you want to format first"
            return
        }
        val isWrapped = row in wrappedRows
        AlertDialog.Builder(this)
            .setTitle("Row $row text layout")
            .setSingleChoiceItems(arrayOf("Single line (auto-expand column)", "Double line (wrap text)"), if (isWrapped) 1 else 0) { dialog, which ->
                if (which == 1) wrappedRows.add(row) else wrappedRows.remove(row)
                dialog.dismiss()
                render()
                status.text = if (which == 1) "Row $row set to double-line text" else "Row $row set to single-line text"
            }
            .setNegativeButton("Cancel", null)
            .showProfessional()
    }

    private fun newWorkbook() {
        AlertDialog.Builder(this)
            .setTitle("New workbook")
            .setMessage("Create a blank workbook? Current unsaved changes will be cleared.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Create") { _, _ ->
                sheets.clear(); styles.clear(); dataValidationRulesBySheet.clear(); reportingMetadata = null; formulaDisplayCache.clear(); clearFormulaSpillCache(); columnWidthsBySheet.clear()
                sheetName = "Sheet1"; selected = "A1"; rowCount = 50
                sheets["Sheet1"] = mutableMapOf(); styles["Sheet1"] = mutableMapOf()
                sheets["Sheet2"] = mutableMapOf(); styles["Sheet2"] = mutableMapOf()
                sheets["Sheet3"] = mutableMapOf(); styles["Sheet3"] = mutableMapOf()
                val defaultWidths = List(colLimit) { c -> autoFitWidth(colName(c).length) }
                columnWidthsBySheet["Sheet1"] = defaultWidths
                columnWidthsBySheet["Sheet2"] = defaultWidths
                columnWidthsBySheet["Sheet3"] = defaultWidths
                selectedRangeCells = emptyList(); selectedRangeLabel = null
                render(); cellName.text = selected; formula.setText("")
                status.text = "New blank workbook"
            }.showProfessional()
    }

    private fun tool(label:String, action:()->Unit)=TextView(this).apply {
        text=label; textSize=14f; gravity=Gravity.CENTER; setTextColor(themedColor(Color.WHITE)); setPadding(dp(9),dp(9),dp(9),dp(9)); setOnClickListener { action() }
    }
    private fun ribbonButton(label:String, action:()->Unit)=TextView(this).apply {
        text=label; textSize=12f; gravity=Gravity.CENTER; setTextColor(themedColor(Color.rgb(34,75,54))); setBackgroundColor(themedColor(Color.rgb(236,246,239))); setOnClickListener { action() }
    }

    /** Update only the affected cell views after formatting; avoid touching the whole 1,300-cell grid. */
    private fun refreshStyledCells(addresses: Collection<String>) {
        var needsFullLayout = false
        addresses.forEach { address ->
            val view = cellViews[address] ?: return@forEach
            val text = gridDisplay(address)
            val match = Regex("^([A-Z]+)(\\d+)$").matchEntire(address)
            val col = match?.groupValues?.get(1)?.let { columnIndex(it) } ?: -1
            if (col in lastColumnWidths.indices && text.length * 7 + 18 > lastColumnWidths[col]) {
                needsFullLayout = true
            }
            view.text = text
            val st = sheetStyles[address]
            val conditionalFont = conditionalStyleFor(address).second
            view.setTextColor(themedCellTextColor(conditionalFont ?: st?.textColor ?: Color.rgb(24, 32, 39)))
            view.textSize = st?.fontSize ?: 13f
            view.typeface = Typeface.create(
                Typeface.DEFAULT,
                (if (st?.bold == true) Typeface.BOLD else Typeface.NORMAL) or
                    (if (st?.italic == true) Typeface.ITALIC else Typeface.NORMAL)
            )
            view.paint.isUnderlineText = st?.underline == true
            view.gravity = st?.alignment ?: (Gravity.CENTER_VERTICAL or Gravity.START)
            applyCellBackground(view, address, false)
        }
        selectedCellView = cellViews[selected]
        if (needsFullLayout) render()
    }

    /** Compute filter matches on a worker thread, then apply only if its input is still current. */
    private fun refreshFilterVisibility() {
        val jobId = filterJobId.incrementAndGet()
        val capturedSheet = sheetName
        val capturedRevision = workbookRevision.get()
        val criteria = filterCriteria.toMap().ifEmpty {
            if (filterColumn != null && filterText != null) mapOf(filterColumn!! to filterText!!) else emptyMap()
        }
        val rowLimit = rowCount
        val capturedHeaderRow = tableHeaderRow ?: 1
        val capturedFillColor = filterFillColor
        // Snapshot active text and fill-colour criteria on the UI thread.
        val columnValues = criteria.mapValues { (col, _) ->
            (2..rowLimit).associateWith { row -> gridDisplay("${col}$row") }
        }
        val rowFillSnapshot = if (capturedFillColor == null) emptyMap() else
            (2..rowLimit).associateWith { row ->
                (0 until colLimit).any { c -> sheetStyles["${colName(c)}$row"]?.fillColor == capturedFillColor }
            }
        val rowFillMatches = rowFillSnapshot.filterValues { it }.keys
        val hasActiveFilter = criteria.isNotEmpty() || capturedFillColor != null
        status.text = if (hasActiveFilter) "Applying filters…" else "Clearing filters…"
        try {
            backgroundExecutor.execute {
                try {
                    val headerLimit = capturedHeaderRow
                    val visibleRows = (2..rowLimit).filter { row ->
                        row <= headerLimit || (criteria.all { (col, query) ->
                            columnValues[col]?.get(row).orEmpty().contains(query, ignoreCase = true)
                        } && (capturedFillColor == null || row in rowFillMatches))
                    }.toSet()
                    mainHandler.post {
                        // Drop stale results after a sheet switch, newer filter, row-count change,
                        // or edits to the filtered column. Never apply yesterday's answer to new data.
                        if (isFinishing || isDestroyed || jobId != filterJobId.get() ||
                            sheetName != capturedSheet || rowCount != rowLimit || (tableHeaderRow ?: 1) != capturedHeaderRow ||
                            workbookRevision.get() != capturedRevision ||
                            filterCriteria.toMap().ifEmpty {
                                if (filterColumn != null && filterText != null) mapOf(filterColumn!! to filterText!!) else emptyMap()
                            } != criteria || filterFillColor != capturedFillColor) return@post
                        if (columnValues.any { (col, values) ->
                                values.any { (row, value) -> gridDisplay("${col}$row") != value }
                            }) return@post
                        if (capturedFillColor != null && rowFillSnapshot.any { (row, matched) ->
                                matched != (0 until colLimit).any { c -> sheetStyles["${colName(c)}$row"]?.fillColor == capturedFillColor }
                            }) return@post
                        for (i in 0 until grid.childCount) {
                            val rowView = grid.getChildAt(i) as? LinearLayout ?: continue
                            val row = rowView.tag as? Int ?: (i + 2)
                            val wanted = if (row in visibleRows) android.view.View.VISIBLE else android.view.View.GONE
                            if (rowView.visibility != wanted) rowView.visibility = wanted
                        }
                        frozenRowHorizontal.visibility = android.view.View.VISIBLE
                        grid.requestLayout()
                        status.text = if (!hasActiveFilter) "Filter cleared" else "Filters applied: " + criteria.entries.joinToString(" AND ") { "${it.key} contains '${it.value}'" } + if (capturedFillColor != null) " + selected cell colour" else ""
                    }
                } catch (error: Exception) {
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed && jobId == filterJobId.get() && sheetName == capturedSheet) {
                            status.text = "Filter failed safely: ${error.message ?: "please retry"}"
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            if (!isFinishing && !isDestroyed) status.text = "Filter cancelled; please retry"
        }
    }

    /**
     * Fast post-edit refresh for a single column. Full-sheet refresh scans every stored cell
     * and rewrites all visible layouts; doing that on every edit can make newly typed text
     * appear late on slower phones. Keep auto-width behavior, but scope the work to the edited
     * column and update formulas separately on the background executor.
     */
    /** Keep all cells in an edited row aligned to the row's committed content height. */
    private fun refreshRowHeightInPlace(address: String) {
        val row = cellAddressRowPattern.matchEntire(address)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return
        val height = dp(rowHeightPx(row))
        val rowView = (0 until grid.childCount)
            .asSequence()
            .mapNotNull { grid.getChildAt(it) as? LinearLayout }
            .firstOrNull { (it.tag as? Int) == row }
            ?: if (row == 1) frozenFirstRow else null

        rowView?.let { view ->
            view.layoutParams = (view.layoutParams ?: LinearLayout.LayoutParams(-2, height)).apply {
                this.height = height
            }
            for (i in 0 until view.childCount) {
                val child = view.getChildAt(i)
                child.layoutParams = (child.layoutParams ?: LinearLayout.LayoutParams(dp(48), height)).apply {
                    this.height = height
                }
            }
        }
        val rowPattern = Regex("^[A-Z]+${row}$")
        cellViews.forEach { (cellAddress, view) ->
            if (!rowPattern.matches(cellAddress)) return@forEach
            view.layoutParams = (view.layoutParams ?: LinearLayout.LayoutParams(-2, height)).apply {
                this.height = height
            }
            view.maxLines = rowLineCount(row)
            view.ellipsize = if (view.maxLines == 2) null else android.text.TextUtils.TruncateAt.END
        }
        rowView?.requestLayout()
    }

    private fun refreshEditedCellColumn(address: String) {
        val match = Regex("^([A-Z]+)(\\d+)$").matchEntire(address) ?: return
        val columnName = match.groupValues[1]
        val column = columnIndex(columnName)
        if (column !in 0 until colLimit) return

        var longest = columnName.length
        val addresses = ArrayList<Pair<String, Int>>()
        data.keys.forEach { candidate ->
            val m = Regex("^([A-Z]+)(\\d+)$").matchEntire(candidate) ?: return@forEach
            if (columnIndex(m.groupValues[1]) != column) return@forEach
            val row = m.groupValues[2].toIntOrNull() ?: return@forEach
            addresses.add(candidate to row)
            longest = max(longest, longestLineLength(gridDisplay(candidate)))
        }
        val widthPx = dp(autoFitWidth(longest))
        if (columnHeader.childCount > column + 1) {
            val header = columnHeader.getChildAt(column + 1)
            header.layoutParams = (header.layoutParams ?: LinearLayout.LayoutParams(widthPx, dp(24))).apply { width = widthPx }
        }
        if (frozenFirstRow.childCount > column + 1) {
            val frozen = frozenFirstRow.getChildAt(column + 1)
            frozen.layoutParams = (frozen.layoutParams ?: LinearLayout.LayoutParams(widthPx, dp(24))).apply { width = widthPx }
        }
        addresses.forEach { (cellAddress, row) ->
            val view = cellViews[cellAddress] ?: return@forEach
            view.layoutParams = (view.layoutParams ?: LinearLayout.LayoutParams(widthPx, dp(rowHeightPx(row)))).apply { width = widthPx }
            view.text = gridDisplay(cellAddress)
            view.maxLines = rowLineCount(row)
            view.ellipsize = if (view.maxLines == 2) null else android.text.TextUtils.TruncateAt.END
            applyCellBackground(view, cellAddress, false)
        }
        lastColumnWidths = lastColumnWidths.toMutableList().also { if (column < it.size) it[column] = autoFitWidth(longest) }
        columnWidthsBySheet[sheetName] = lastColumnWidths
        applyMergedCellPresentation()
    }

    /** Refresh existing cells in place, including widths, instead of rebuilding 1,300 TextViews. */
    private fun refreshVisibleCells() {
        val perfStarted = SystemClock.elapsedRealtime()
        val longestByColumn = IntArray(colLimit) { c -> colName(c).length }
        data.keys.forEach { address ->
            val match = cellAddressRowPattern.matchEntire(address) ?: return@forEach
            val column = columnIndex(match.groupValues[1])
            val row = match.groupValues[2].toIntOrNull() ?: return@forEach
            if (column in 0 until colLimit) {
                longestByColumn[column] = max(
                    longestByColumn[column],
                    longestLineLength(gridDisplay(address))
                )
            }
        }
        val columnWidths = longestByColumn.map { autoFitWidth(it) }
        lastColumnWidths = columnWidths
        columnWidthsBySheet[sheetName] = columnWidths

        for (c in 0 until colLimit) {
            val width = dp(columnWidths[c])
            if (columnHeader.childCount > c + 1) {
                val headerCell = columnHeader.getChildAt(c + 1)
                headerCell.layoutParams = (headerCell.layoutParams ?: LinearLayout.LayoutParams(width, dp(24))).apply { this.width = width }
            }
            if (frozenFirstRow.childCount > c + 1) {
                val frozenCell = frozenFirstRow.getChildAt(c + 1)
                frozenCell.layoutParams = (frozenCell.layoutParams ?: LinearLayout.LayoutParams(width, dp(24))).apply {
                    this.width = width
                    height = dp(rowHeightPx(1))
                }
            }
        }
        for (i in 0 until grid.childCount) {
            val rowView = grid.getChildAt(i) as? LinearLayout ?: continue
            val row = rowView.tag as? Int ?: (i + 2)
            val rowHeight = rowHeightPx(row)
            rowView.visibility = if (rowPassesFilter(row)) android.view.View.VISIBLE else android.view.View.GONE
            rowView.layoutParams = (rowView.layoutParams ?: LinearLayout.LayoutParams(-2, dp(rowHeight))).apply { height = dp(rowHeight) }
            rowView.minimumHeight = dp(rowHeight)
            for (c in 0 until minOf(colLimit + 1, rowView.childCount)) {
                val child = rowView.getChildAt(c)
                val width = if (c == 0) dp(48) else dp(columnWidths[c - 1])
                child.layoutParams = (child.layoutParams ?: LinearLayout.LayoutParams(width, dp(rowHeight))).apply {
                    this.width = width
                    height = dp(rowHeight)
                }
            }
        }
        cellViews.forEach { (address, view) ->
            view.text = gridDisplay(address)
            val st = sheetStyles[address]
            view.setTextColor(themedCellTextColor(st?.textColor ?: Color.rgb(24, 32, 39)))
            view.textSize = st?.fontSize ?: 13f
            view.typeface = Typeface.create(
                Typeface.DEFAULT,
                (if (st?.bold == true) Typeface.BOLD else Typeface.NORMAL) or
                    (if (st?.italic == true) Typeface.ITALIC else Typeface.NORMAL)
            )
            view.paint.isUnderlineText = st?.underline == true
            view.gravity = st?.alignment ?: (Gravity.CENTER_VERTICAL or Gravity.START)
            val row = Regex("^[A-Z]+(\\d+)$").matchEntire(address)?.groupValues?.get(1)?.toIntOrNull()
            view.maxLines = if (row != null) rowLineCount(row) else 1
            view.ellipsize = if (view.maxLines == 2) null else android.text.TextUtils.TruncateAt.END
            applyCellBackground(view, address, false)
        }
        selectedCellView = cellViews[selected]
        applyMergedCellPresentation()
        Log.d("NiceExcelPerf", "refreshVisibleCells sheet=$sheetName cells=${cellViews.size} ms=${SystemClock.elapsedRealtime() - perfStarted}")
    }

    /**
     * Fast sheet switch path: reuse existing grid and cached widths instead of rescanning
     * every workbook address and rewriting every layout parameter. All View mutations stay
     * on the Android main thread. Returns false when a structural render is required.
     */
    private fun refreshSheetInPlaceFast(): Boolean {
        if (cellViews.size != rowCount * colLimit ||
            columnHeader.childCount != colLimit + 1 ||
            frozenFirstRow.childCount != colLimit + 1 ||
            grid.childCount != (rowCount - 1).coerceAtLeast(0)) return false

        val widths = columnWidthsBySheet[sheetName] ?: return false
        if (widths.size != colLimit) return false
        val started = SystemClock.elapsedRealtime()
        workbookRevision.incrementAndGet()
        val previousWidths = lastColumnWidths
        val widthsChanged = previousWidths != widths
        lastColumnWidths = widths

        // Update column widths only when the target sheet's cached widths differ.
        for (c in 0 until colLimit) {
            val width = dp(widths[c])
            if (columnHeader.childCount > c + 1) {
                val v = columnHeader.getChildAt(c + 1)
                if (v.layoutParams.width != width) {
                    v.layoutParams = v.layoutParams.apply { this.width = width }
                }
            }
            if (frozenFirstRow.childCount > c + 1) {
                val v = frozenFirstRow.getChildAt(c + 1)
                val h = dp(rowHeightPx(1))
                if (v.layoutParams.width != width || v.layoutParams.height != h) {
                    v.layoutParams = v.layoutParams.apply { this.width = width; height = h }
                }
            }
        }

        // For a newly created blank sheet, avoid formula evaluation and expensive style lookups.
        val blankSheet = data.isEmpty() && sheetStyles.isEmpty() && wrappedRows.isEmpty()
        val cellRefreshStarted = SystemClock.elapsedRealtime()
        val addressPattern = if (blankSheet) null else Regex("^[A-Z]+(\\d+)$")
        for ((address, view) in cellViews) {
            // Blank-sheet creation is the hottest path: avoid parsing 1,300 cell
            // addresses and touching every TextView property when most are already default.
            if (blankSheet) {
                if (view.text.isNotEmpty()) view.text = ""
                if (view.currentTextColor != themedCellTextColor(Color.rgb(24, 32, 39))) view.setTextColor(themedCellTextColor(Color.rgb(24, 32, 39)))
                if (view.textSize != 13f) view.textSize = 13f
                if (view.typeface?.style != Typeface.NORMAL) view.typeface = Typeface.DEFAULT
                if (view.paint.isUnderlineText) view.paint.isUnderlineText = false
                val defaultGravity = Gravity.CENTER_VERTICAL or Gravity.START
                if (view.gravity != defaultGravity) view.gravity = defaultGravity
                if (view.maxLines != 1) view.maxLines = 1
                if (view.ellipsize != android.text.TextUtils.TruncateAt.END) view.ellipsize = android.text.TextUtils.TruncateAt.END
                applyCellBackground(view, address, false)
                continue
            }
            val match = addressPattern!!.matchEntire(address)
            val row = match?.groupValues?.get(1)?.toIntOrNull() ?: continue
            val text = gridDisplay(address)
            if (view.text.toString() != text) view.text = text
            val st = sheetStyles[address]
            val textColor = themedCellTextColor(st?.textColor ?: Color.rgb(24, 32, 39))
            if (view.currentTextColor != textColor) view.setTextColor(textColor)
            val textSize = st?.fontSize ?: 13f
            if (view.textSize != textSize) view.textSize = textSize
            val style = (if (st?.bold == true) Typeface.BOLD else Typeface.NORMAL) or
                (if (st?.italic == true) Typeface.ITALIC else Typeface.NORMAL)
            if (view.typeface?.style != style) view.typeface = Typeface.create(Typeface.DEFAULT, style)
            if (view.paint.isUnderlineText != (st?.underline == true)) view.paint.isUnderlineText = st?.underline == true
            val gravity = st?.alignment ?: (Gravity.CENTER_VERTICAL or Gravity.START)
            if (view.gravity != gravity) view.gravity = gravity
            val maxLines = rowLineCount(row)
            if (view.maxLines != maxLines) view.maxLines = maxLines
            val desiredEllipsize = if (maxLines == 2) null else android.text.TextUtils.TruncateAt.END
            if (view.ellipsize != desiredEllipsize) view.ellipsize = desiredEllipsize
            applyCellBackground(view, address, false)
        }

        val filterActive = filterCriteria.isNotEmpty() || (filterColumn != null && filterText != null) || filterFillColor != null
        for (i in 0 until grid.childCount) {
            val rowView = grid.getChildAt(i) as? LinearLayout ?: continue
            val row = rowView.tag as? Int ?: (i + 2)
            val height = dp(rowHeightPx(row))
            val rowHeightChanged = rowView.layoutParams.height != height
            if (rowHeightChanged) rowView.layoutParams = rowView.layoutParams.apply { this.height = height }
            if (rowView.minimumHeight != height) rowView.minimumHeight = height
            if (filterActive) {
                val visibility = if (rowPassesFilter(row)) android.view.View.VISIBLE else android.view.View.GONE
                if (rowView.visibility != visibility) rowView.visibility = visibility
            } else if (rowView.visibility != android.view.View.VISIBLE) {
                rowView.visibility = android.view.View.VISIBLE
            }
            // Reconcile every body cell against the target sheet's canonical widths.
            // Do not trust the previous sheet's layout state: a fast switch can reuse
            // TextViews after an earlier edit/refresh changed cached width metadata.
            for (c in 0 until minOf(colLimit + 1, rowView.childCount)) {
                val child = rowView.getChildAt(c)
                val width = dp(if (c == 0) 48 else widths[c - 1])
                if (child.layoutParams.width != width || child.layoutParams.height != height) {
                    child.layoutParams = child.layoutParams.apply { this.width = width; this.height = height }
                }
            }
        }
        val cellRefreshMs = SystemClock.elapsedRealtime() - cellRefreshStarted
        frozenRowHorizontal.visibility = android.view.View.VISIBLE
        selectedCellView = cellViews[selected]
        val tabsStarted = SystemClock.elapsedRealtime()
        renderTabs()
        val tabsMs = SystemClock.elapsedRealtime() - tabsStarted
        grid.requestLayout()
        // After widths are reconciled, keep all three horizontal strips at one
        // clamped scroll position so column edges remain vertically aligned.
        bodyHorizontal.post {
            val alignedX = bodyHorizontal.scrollX
            headerHorizontal.scrollTo(alignedX, 0)
            frozenRowHorizontal.scrollTo(alignedX, 0)
        }
        headerHorizontal.requestLayout()
        frozenRowHorizontal.requestLayout()
        bodyHorizontal.requestLayout()
        Log.d("NiceExcelPerf", "sheetSwitchFast sheet=$sheetName blank=$blankSheet cellRefreshMs=$cellRefreshMs tabsMs=$tabsMs totalMs=${SystemClock.elapsedRealtime() - started}")
        return true
    }

    private fun render() {
        cachedExplicitLineCountsByRow = null
        val perfStarted = SystemClock.elapsedRealtime()
        val generation = ++renderGeneration
        // Treat a full/in-place render as a workbook-state boundary. Any background
        // snapshot started before this boundary must revalidate before committing.
        workbookRevision.incrementAndGet()
        val canReuseGrid = cellViews.size == rowCount * colLimit &&
            columnHeader.childCount == colLimit + 1 &&
            frozenFirstRow.childCount == colLimit + 1 &&
            grid.childCount == (rowCount - 1).coerceAtLeast(0)
        if (canReuseGrid) {
            refreshVisibleCells()
            renderTabs()
            scheduleFormulaRecalculationIfNeeded()
            Log.d("NiceExcelPerf", "render sheet=$sheetName mode=reuse ms=${SystemClock.elapsedRealtime() - perfStarted}")
            return
        }
        selectedCellView = null
        cellViews.clear()
        grid.removeAllViews()
        columnHeader.removeAllViews()
        frozenFirstRow.removeAllViews()
        val header=columnHeader
        header.addView(makeCell("",48,true,null))
        // Default width is about three characters. Non-wrapped cell content expands the
        // whole column automatically, one character-space at a time.
        val longestByColumn = IntArray(colLimit) { c -> colName(c).length }
        val cellAddressPattern = Regex("^([A-Z]+)(\\d+)$")
        data.keys.forEach { address ->
            val match = cellAddressPattern.matchEntire(address) ?: return@forEach
            val column = columnIndex(match.groupValues[1])
            val row = match.groupValues[2].toIntOrNull() ?: return@forEach
            if (column in 0 until colLimit) {
                // Multiline cells still participate in auto-fit. Measure the longest
                // individual line, not the combined text including newline characters.
                val shownLength = longestLineLength(gridDisplay(address))
                if (shownLength > longestByColumn[column]) longestByColumn[column] = shownLength
            }
        }
        val columnWidths = longestByColumn.map { longest ->
            autoFitWidth(longest)
        }
        lastColumnWidths = columnWidths
        columnWidthsBySheet[sheetName] = columnWidths
        for(c in 0 until colLimit) {
            val headerCell = makeCell(colName(c),columnWidths[c],true,null)
            headerCell.setOnClickListener { selectColumn(c) }
            header.addView(headerCell)
        }
        frozenRowHorizontal.visibility = android.view.View.VISIBLE
        if (rowPassesFilter(1)) {
            frozenFirstRow.addView(createRowView(1, columnWidths))
        } else {
            frozenRowHorizontal.visibility = android.view.View.GONE
        }
        // Build only a small batch of rows per display frame. The previous synchronous
        // loop created up to 1,300 TextViews in onCreate()/sheet switches, delaying the
        // first focused window and causing input-dispatch ANRs on slower phones.
        renderTabs()
        appendRowsInBatches(2, columnWidths, generation, perfStarted)
    }

    private fun appendRowsInBatches(
        firstRow: Int,
        columnWidths: List<Int>,
        generation: Int,
        renderStarted: Long
    ) {
        if (generation != renderGeneration || isFinishing || isDestroyed) return
        val lastRow = minOf(rowCount, firstRow + 1) // two worksheet rows per frame
        if (firstRow <= lastRow) {
            for (row in firstRow..lastRow) {
                val rowView = createRowView(row, columnWidths)
                rowView.visibility = if (rowPassesFilter(row)) android.view.View.VISIBLE else android.view.View.GONE
                grid.addView(rowView)
            }
        }
        if (lastRow < rowCount) {
            grid.postOnAnimation {
                appendRowsInBatches(lastRow + 1, columnWidths, generation, renderStarted)
            }
            return
        }

        // Finalize merged-cell overlays and formula work only after all row views exist.
        applyMergedCellPresentation()
        selectedCellView = cellViews[selected]
        scheduleFormulaRecalculationIfNeeded()
        Log.d(
            "NiceExcelPerf",
            "render sheet=$sheetName mode=batched cells=${cellViews.size} ms=${SystemClock.elapsedRealtime() - renderStarted}"
        )
    }

    private fun rowPassesFilter(row: Int): Boolean {
        if (row <= (tableHeaderRow ?: 1)) return true
        val criteria = filterCriteria.toMap().ifEmpty {
            if (filterColumn != null && filterText != null) mapOf(filterColumn!! to filterText!!) else emptyMap()
        }
        val textMatches = criteria.all { (column, query) -> gridDisplay("${column}$row").contains(query, ignoreCase = true) }
        val colourMatches = filterFillColor == null || (0 until colLimit).any { c -> sheetStyles["${colName(c)}$row"]?.fillColor == filterFillColor }
        return textMatches && colourMatches
    }

    private fun createRowView(row: Int, columnWidths: List<Int>): LinearLayout {
        val rowHeight = rowHeightPx(row)
        // Give the row itself an explicit height matching every child cell. Otherwise
        // Android can measure a wrapped TextView taller than its siblings and expose
        // an inset-looking second rectangle around only the multi-line cells.
        val line = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            // Do not baseline-align cells in a row. A two-line TextView has a different
            // baseline from its one-line siblings; baseline alignment vertically offsets
            // its background and creates the apparent extra/inset rectangle.
            setBaselineAligned(false)
            clipChildren = false
            clipToPadding = false
            gravity = Gravity.TOP
            layoutParams = LinearLayout.LayoutParams(-2, dp(rowHeight))
            minimumHeight = dp(rowHeight)
            tag = row
        }
        val rowHeader = makeCell(row.toString(), 48, true, null, rowHeight)
        rowHeader.setOnClickListener { selectRow(row) }
        line.addView(rowHeader)
        for (c in 0 until colLimit) {
            val address = "${colName(c)}$row"
            line.addView(makeCell(gridDisplay(address), columnWidths[c], false, address, rowHeight))
        }
        return line
    }

    private fun refreshAfterCellEdit(address: String, value: String): Boolean {
        // Keep the existing grid and keyboard responsive for ordinary edits. Only rebuild
        // the 1,300-view grid when a value needs more width than the current column provides.
        val editedText = gridDisplay(address)
        val match = Regex("^([A-Z]+)(\\d+)$").matchEntire(address) ?: return false
        val col = columnIndex(match.groupValues[1])
        val currentWidth = lastColumnWidths.getOrNull(col) ?: return false
        if (longestLineLength(editedText) * 7 + 18 > currentWidth) return false
        val editedView = cellViews[address] ?: return false
        editedView.text = editedText
        conditionalFormattingRulesBySheet[sheetName].orEmpty().forEach { rule -> parseCellRange(rule.range).forEach { a -> cellViews[a]?.let { applyCellBackground(it, a, false); it.setTextColor(themedCellTextColor(conditionalStyleFor(a).second ?: sheetStyles[a]?.textColor ?: Color.rgb(24,32,39))) } } }
        var requiresLayout = false
        // Re-evaluate formula cells in-place so simple dependencies stay current without
        // destroying/recreating every cell view after each Enter key press.
        data.keys.filter { data[it].orEmpty().startsWith("=") }.forEach { formulaAddress ->
            val formulaText = gridDisplay(formulaAddress)
            val formulaMatch = Regex("^([A-Z]+)(\\d+)$").matchEntire(formulaAddress) ?: return@forEach
            val formulaCol = columnIndex(formulaMatch.groupValues[1])
            if (longestLineLength(formulaText) * 7 + 18 > (lastColumnWidths.getOrNull(formulaCol) ?: 0)) {
                requiresLayout = true
            } else {
                cellViews[formulaAddress]?.text = formulaText
            }
        }
        return !requiresLayout
    }

    /** Width is based on the longest visible line in a cell, including multiline cells. */
    private fun longestLineLength(value: String): Int =
        value.split('\n').maxOfOrNull { it.trimEnd('\r').length } ?: 0

    /**
     * Keep exactly 26 worksheet columns (A:Z), but never impose a maximum width.
     * The width grows from the longest line's character count. Saturate only at the
     * platform integer limit to avoid arithmetic overflow on pathological cell text.
     */
    private fun autoFitWidth(characterCount: Int): Int {
        val width = characterCount.toLong() * 7L + 18L
        return max(28, width.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
    }

    private fun calculatedColumnWidth(column: Int): Int {
        val name = colName(column)
        val longest = data.entries.asSequence()
            .filter { it.key.startsWith(name) && it.key.drop(name.length).toIntOrNull() != null }
            .map { longestLineLength(gridDisplay(it.key)) }
            .maxOrNull() ?: name.length
        // Three-character default; auto-expand by one character-space per extra character.
        return autoFitWidth(longest)
    }

    /** Row height follows explicit newlines in cell values, while preserving the existing
     * two-line row mode. Cap at six visible lines to keep the grid usable on mobile. */
    /**
     * Counts explicit newlines by row with one workbook scan, then serves repeated layout
     * queries in O(1). The cache is invalidated by render() and putCell().
     */
    private fun rowLineCount(row: Int): Int {
        var lineCounts = cachedExplicitLineCountsByRow
        if (lineCounts == null) {
            val counts = HashMap<Int, Int>()
            data.forEach { (address, value) ->
                val match = cellAddressRowPattern.matchEntire(address) ?: return@forEach
                val cellRow = match.groupValues[1].toIntOrNull() ?: return@forEach
                val lines = value.count { ch -> ch == '\n' } + 1
                if (lines > (counts[cellRow] ?: 1)) counts[cellRow] = lines
            }
            lineCounts = counts
            cachedExplicitLineCountsByRow = lineCounts
        }
        val explicitLines = lineCounts[row] ?: 1
        return max(if (row in wrappedRows) 2 else 1, explicitLines).coerceIn(1, 6)
    }

    private fun rowLineCountForEdit(row: Int, editedAddress: String, editedValue: String): Int {
        var lines = if (row in wrappedRows) 2 else 1
        data.forEach { (address, value) ->
            val match = cellAddressRowPattern.matchEntire(address) ?: return@forEach
            if (match.groupValues[1].toIntOrNull() != row || address == editedAddress) return@forEach
            lines = max(lines, value.count { it == '\n' } + 1)
        }
        if (cellAddressRowPattern.matchEntire(editedAddress)?.groupValues?.get(1)?.toIntOrNull() == row) {
            lines = max(lines, editedValue.count { it == '\n' } + 1)
        }
        return lines.coerceIn(1, 6)
    }

    // The 24dp single-line row already contains the desired top/bottom inset.
    // For multiline rows, add only the measured rendered text-line advance (not an
    // arbitrary fixed height). This keeps the free space around the text unchanged.
    private fun rowTextLineHeightDp(): Int {
        val paint = android.graphics.Paint().apply {
            textSize = 13f * resources.displayMetrics.scaledDensity
        }
        val metrics = paint.fontMetricsInt
        val lineHeightPx = ((metrics.descent - metrics.ascent) * 0.97f).toInt()
        return max(1, kotlin.math.ceil(lineHeightPx / resources.displayMetrics.density).toInt())
    }

    private fun rowHeightForLines(lines: Int): Int {
        val safeLines = lines.coerceIn(1, 6)
        return 24 + (safeLines - 1) * rowTextLineHeightDp()
    }

    private fun rowHeightPx(row: Int): Int = rowHeightForLines(rowLineCount(row))

    private fun rowHeightPxForEdit(row: Int, address: String, value: String): Int =
        rowHeightForLines(rowLineCountForEdit(row, address, value))

    /**
     * Display value used only inside the grid. In double-line mode, split at the first
     * whitespace so a row explicitly set to wrap actually displays two lines even when
     * another cell in the same column has caused that column to auto-expand.
     */
    private fun gridDisplay(address: String): String {
        val raw = displayForGrid(address)
        val row = Regex("^[A-Z]+(\\d+)$").matchEntire(address)
            ?.groupValues?.get(1)?.toIntOrNull()
        if (row == null || row !in wrappedRows || raw.contains('\n')) return raw
        val splitAt = raw.indexOfFirst { it.isWhitespace() }
        return if (splitAt > 0 && splitAt < raw.lastIndex) {
            raw.substring(0, splitAt) + "\n" + raw.substring(splitAt + 1).trimStart()
        } else raw
    }

    private fun makeCell(value:String,width:Int,header:Boolean,key:String?,cellHeight:Int = 24):TextView {
        val tv=TextView(this).apply {
            text=value; textSize=13f; gravity=if(header||key==null) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START
            setSingleLine(false)
            val cellRow = key?.let { Regex("^[A-Z]+(\\d+)$").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }
            maxLines = if (cellRow != null) rowLineCount(cellRow) else 1
            ellipsize = if (maxLines == 2) null else android.text.TextUtils.TruncateAt.END
            setHorizontallyScrolling(false)
            // Preserve complete glyph ascenders/descenders and use consistent line spacing.
            // Without font padding Android can clip the lower line on some device fonts.
            includeFontPadding = false
            setLineSpacing(0f, 0.97f)
            gravity = if (header || key == null) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START
            setPadding(dp(3), 0, dp(3), 0)
            val st = if (key != null) sheetStyles[key] else null
            val conditionalFont = key?.let { conditionalStyleFor(it).second }
            setTextColor(if (header) { if (darkMode) Color.WHITE else dayPalettes[dayPaletteIndex.coerceIn(dayPalettes.indices)].ink } else themedCellTextColor(conditionalFont ?: st?.textColor ?: Color.rgb(24,32,39)))
            textSize = st?.fontSize ?: 13f
            typeface = Typeface.create(Typeface.DEFAULT, (if (st?.bold == true || header) Typeface.BOLD else Typeface.NORMAL) or (if (st?.italic == true) Typeface.ITALIC else Typeface.NORMAL))
            paint.isUnderlineText = st?.underline == true
            gravity = st?.alignment ?: if(header||key==null) Gravity.CENTER else Gravity.CENTER_VERTICAL or Gravity.START
            tag = key
            applyCellBackground(this, key, header)
            if (key != null) cellViews[key] = this
            if (key == selected && key != null) selectedCellView = this
            setOnClickListener {
                if (key != null) {
                    val now = SystemClock.elapsedRealtime()
                    val isDoubleTap = lastTapAddress == key && now - lastTapAt <= 350L
                    val keyboardAlreadyOpen = isSoftKeyboardVisible() || keepEditingOnNextCellTap
                    keepEditingOnNextCellTap = false
                    val previousEditorAddress = editingAddress

                    // Route taps during an active edit through one hand-off path.
                    // Do not enqueue a separate startInlineEdit callback for every tap:
                    // rapid taps can race and leave stale editors or IME requests alive.
                    if (previousEditorAddress != null) {
                        if (previousEditorAddress != key) {
                            pendingEditAddress = key
                            lastTapAddress = null
                            lastTapAt = 0L
                            select(key)
                            activeInlineCommitForCellChange?.invoke()
                        }
                        return@setOnClickListener
                    }

                    select(key)
                    if (keyboardAlreadyOpen || isDoubleTap) {
                        lastTapAddress = null
                        lastTapAt = 0L
                        // Open only the most recently tapped cell. A previously queued
                        // hand-off checks editingAddress before opening its target.
                        startInlineEdit(this)
                    } else {
                        lastTapAddress = key
                        lastTapAt = now
                    }
                }
            }
            setOnLongClickListener {
                if (key != null) {
                    lastTapAddress = null
                    lastTapAt = 0L
                    select(key)
                    startInlineEdit(this)
                }
                true
            }
        }
        val lp=LinearLayout.LayoutParams(dp(width),dp(cellHeight)); lp.setMargins(0,0,0,0); tv.layoutParams=lp
        return tv
    }

    private fun renderTabs() {
        sheetTabs.removeAllViews()
        sheets.keys.toList().forEach { name ->
            val t=TextView(this).apply {
                text=name; textSize=13f; gravity=Gravity.CENTER; setPadding(dp(15),dp(9),dp(15),dp(9))
                setTextColor(if(name==sheetName) themedColor(Color.WHITE) else themedColor(Color.rgb(35,70,50)))
                setBackgroundColor(if(name==sheetName) themedColor(Color.rgb(17,94,57)) else themedSurface(Color.rgb(213,229,218)))
                setOnClickListener {
                    if (sheetName == name) return@setOnClickListener

                    // Switching tabs must preserve completed formula results. A sheet
                    // change alone is not a workbook edit and must not restart calculation.
                    sheetName = name
                    selected = "A1"
                    cellName.text = selected
                    formula.setText(data[selected].orEmpty())

                    // Reuse the existing 1,300-cell grid when the target sheet has
                    // cached column widths. This avoids destroying/recreating every TextView
                    // on each tab switch while keeping the workbook formula cache intact.
                    cachedExplicitLineCountsByRow = null
                    if (refreshSheetInPlaceFast()) {
                        scheduleFormulaRecalculationIfNeeded()
                    } else {
                        render()
                    }
                }
                setOnLongClickListener { renameSheet(name); true }
            }
            sheetTabs.addView(t)
        }
        sheetTabs.addView(tool("+") { sheetOptionsMenu() }.apply { setTextColor(themedColor(Color.rgb(17,94,57))) })
    }

    private fun addOneRow() = addRows(1)

    /** Add rows at the end in one operation, rendering at most once for a batch. */
    private fun addRows(count: Int) {
        if (count <= 0) return
        val started = SystemClock.elapsedRealtime()
        val oldCount = rowCount
        rowCount += count
        // Batch updates use one render so Add 5/10 does not repeatedly rebuild the UI.
        // If filtering is active, the full render keeps row visibility consistent.
        val fast = filterCriteria.isEmpty() && (filterColumn == null || filterText == null) && filterFillColor == null
        if (fast) {
            for (row in (oldCount + 1)..rowCount) {
                // The add-row footer was removed; append after the last real grid row.
                grid.addView(createRowView(row, lastColumnWidths), grid.childCount)
            }
        } else {
            render()
        }
        status.text = if (count == 1) "Added row $rowCount" else "Added $count rows ($oldCount → $rowCount)"
        Log.d("NiceExcelPerf", "addRows count=$count totalMs=${SystemClock.elapsedRealtime() - started} fastPath=$fast")
        verticalScroll.post { verticalScroll.smoothScrollTo(0, grid.height) }
    }

    private fun duplicateSelectedRowToBottom() {
        val match = Regex("^[A-Z]+(\\d+)$").matchEntire(selected)
        val sourceRow = match?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (sourceRow == null || sourceRow !in 1..rowCount) {
            status.text = "Select a valid cell first"
            return
        }
        val targetRow = rowCount + 1
        val copiedValues = mutableMapOf<String, String>()
        val copiedStyles = mutableMapOf<String, CellStyle>()
        for (column in 0 until colLimit) {
            val col = colName(column)
            val sourceAddress = "$col$sourceRow"
            val targetAddress = "$col$targetRow"
            data[sourceAddress]?.let { copiedValues[targetAddress] = it }
            sheetStyles[sourceAddress]?.let { copiedStyles[targetAddress] = it.copy() }
        }
        // Prepare row data first, then rebuild once so copied values/styles appear together.
        rowCount = targetRow
        data.putAll(copiedValues)
        sheetStyles.putAll(copiedStyles)
        formulaDisplayCache.clear()
        selected = "A$targetRow"
        cellName.text = selected
        formula.setText(data[selected].orEmpty())
        render()
        status.text = "Duplicated row $sourceRow to row $targetRow"
    }

    private fun clearSelectedRowConfirm() {
        val row = Regex("^[A-Z]+(\\d+)$").matchEntire(selected)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (row == null || row !in 1..rowCount) {
            status.text = "Select a valid cell first"
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Clear row $row?")
            .setMessage("This clears values and formatting in row $row. This action cannot be undone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Clear") { _, _ ->
                for (column in 0 until colLimit) {
                    val address = "${colName(column)}$row"
                    data.remove(address)
                    sheetStyles.remove(address)
                }
                wrappedRows.remove(row)
                formulaDisplayCache.clear()
                render()
                formula.setText(data[selected].orEmpty())
                status.text = "Cleared row $row"
            }
            .showProfessional()
    }

    private fun applyCellBackground(view: TextView, address: String?, header: Boolean) {
        val st = if (address != null) sheetStyles[address] else null
        val isSelected = address != null && (address == selected || address in selectedRangeCells)
        val fill = when {
            header -> if (darkMode) Color.rgb(24, 34, 50) else dayPalettes[dayPaletteIndex.coerceIn(dayPalettes.indices)].light
            isSelected -> if (darkMode) dayPalettes[dayPaletteIndex.coerceIn(dayPalettes.indices)].primary else dayPalettes[dayPaletteIndex.coerceIn(dayPalettes.indices)].highlight
            address != null && conditionalStyleFor(address).first != null -> conditionalStyleFor(address).first!!
            st != null -> if (darkMode && st.fillColor == Color.WHITE) Color.BLACK else st.fillColor
            else -> themedSurface(Color.WHITE)
        }
        val palette = dayPalettes[dayPaletteIndex.coerceIn(dayPalettes.indices)]
        val isTableBorder = st?.border == true && st.thickBorder
        val strokeColor = when {
            isSelected -> palette.primary
            isTableBorder -> palette.primary
            else -> if (darkMode) Color.rgb(65,82,106) else palette.gridLine
        }
        // Table borders are drawn as a 1-physical-pixel hairline. Each cell
        // paints its own four edges; using a dp-scaled 2dp stroke on both
        // neighbours made shared edges look like thick doubled separators.
        val strokeWidth = if (isSelected) dp(2) else if (isTableBorder) 1 else dp(1)
        val signature = "$fill|$strokeColor|$strokeWidth"
        if (appliedCellBackgrounds[view] == signature) return
        view.background = android.graphics.drawable.GradientDrawable().apply {
            setColor(fill)
            setStroke(strokeWidth, strokeColor)
        }
        appliedCellBackgrounds[view] = signature
    }

    private fun conditionalRuleMatches(rule: ConditionalFormatRule, address: String): Boolean {
        val cells = parseCellRange(rule.range)
        if (address !in cells) return false
        val key = data[address]?.trim()?.lowercase(Locale.ROOT).orEmpty()
        val duplicates = ConditionalFormatting.duplicateCounts(cells.map { data[it] })
        return ConditionalFormatting.matches(rule, data[address], duplicates[key] ?: 0)
    }

    private fun conditionalStyleFor(address: String): Pair<Int?, Int?> {
        for (rule in conditionalFormattingRulesBySheet[sheetName].orEmpty().asReversed()) {
            if (!conditionalRuleMatches(rule, address)) continue
            fun colour(value: String?): Int? = value?.removePrefix("#")?.let { runCatching { Color.parseColor("#" + it) }.getOrNull() }
            return colour(rule.fillColor) to colour(rule.fontColor)
        }
        return null to null
    }

    private fun selectColumn(column: Int) {
        val col = colName(column)
        selectedRangeLabel = "$col:$col"
        selectedRangeCells = (1..rowCount).map { "$col$it" }
        selected = "${col}1"
        cellName.text = selectedRangeLabel
        formula.setText("")
        render()
        status.text = "Selected entire column $col · ${selectedRangeCells.size} cells. Open Format or Range to apply changes."
    }

    private fun selectRow(row: Int) {
        selectedRangeLabel = "$row:$row"
        selectedRangeCells = (0 until colLimit).map { "${colName(it)}$row" }
        selected = "A$row"
        cellName.text = selectedRangeLabel
        formula.setText("")
        render()
        status.text = "Selected entire row $row · ${selectedRangeCells.size} cells. Open Format or Range to apply changes."
    }

    private fun select(address:String) {
        val previousRange = selectedRangeCells
        val previousRangeLabel = selectedRangeLabel
        selectedRangeCells = emptyList()
        selectedRangeLabel = null
        if (selected != address || previousRange.isNotEmpty()) {
            val oldView = selectedCellView
            val oldAddress = selected
            selected = address
            // Remove highlight from every cell in a previously selected column/range.
            previousRange.forEach { cellViews[it]?.let { view -> applyCellBackground(view, it, false) } }
            oldView?.let { applyCellBackground(it, oldAddress, false) }
            selectedCellView = cellViews[address]
            selectedCellView?.let { applyCellBackground(it, address, false) }
        }
        cellName.text = address
        if (editingAddress == null) formula.setText(data[address].orEmpty())
    }

    private fun startInlineEdit(cell: TextView) {
        val address = cell.tag as? String ?: return
        if (editingAddress != null) return
        val parent = cell.parent as? LinearLayout ?: return
        val index = parent.indexOfChild(cell)
        if (index < 0) return
        val params = cell.layoutParams
        val editor = EditText(this).apply {
            // Ordinary text uses a multiline editor: keyboard Enter inserts a newline.
            // Formula input keeps a Done action so Enter commits/evaluates the formula.
            setSingleLine(false)
            textSize = cell.textSize / resources.displayMetrics.scaledDensity
            setText(data[address].orEmpty())
            setTextColor(themedCellTextColor(Color.rgb(24,32,39)))
            setHintTextColor(if (darkMode) Color.rgb(150,165,185) else Color.rgb(126,143,133))
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setHorizontallyScrolling(false)
            // Center the complete multiline text block just like a normal grid cell.
            // This keeps the top and bottom inset equal to the single-line cell inset.
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            includeFontPadding = false
            setLineSpacing(0f, 0.97f)
            setPadding(dp(3), 0, dp(3), 0)
            setBackgroundColor(themedColor(Color.rgb(207, 239, 220)))
            imeOptions = (if (text.toString().trimStart().startsWith("=")) android.view.inputmethod.EditorInfo.IME_ACTION_DONE else android.view.inputmethod.EditorInfo.IME_ACTION_NONE) or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
            minHeight = dp(18)
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    val action = if (s?.toString()?.trimStart()?.startsWith("=") == true) android.view.inputmethod.EditorInfo.IME_ACTION_DONE else android.view.inputmethod.EditorInfo.IME_ACTION_NONE
                    val nextOptions = action or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
                    if (imeOptions != nextOptions) imeOptions = nextOptions
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
        }
        editor.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                // Keep the entire row at the height required by its tallest cell.
                // Include the live editor value, not only the previously saved workbook data.
                val row = cellAddressRowPattern.matchEntire(address)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: return
                val wantedHeight = dp(rowHeightPxForEdit(row, address, editor.text.toString()))
                val current = editor.layoutParams
                if (current != null && current.height != wantedHeight) {
                    current.height = wantedHeight
                    editor.layoutParams = current
                }
                val rowView = parent
                if (rowView != null) {
                    if (rowView.layoutParams.height != wantedHeight) {
                        rowView.layoutParams = rowView.layoutParams.apply { height = wantedHeight }
                    }
                    rowView.minimumHeight = wantedHeight
                    for (i in 0 until rowView.childCount) {
                        val child = rowView.getChildAt(i)
                        if (child !== editor && child.layoutParams.height != wantedHeight) {
                            child.layoutParams = child.layoutParams.apply { height = wantedHeight }
                        }
                    }
                    rowView.requestLayout()
                }
            }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        editingAddress = address
        val editGeneration = ++inlineEditGeneration
        parent.removeViewAt(index)
        parent.addView(editor, index, params)
        editor.requestFocus()
        editor.post {
            // Rapid cell switching can finish/remove this editor before the post runs.
            // Do not reopen the IME for a stale editor, even if a cell address is reused.
            if (editGeneration == inlineEditGeneration && editingAddress == address &&
                editor.parent === parent && editor.isAttachedToWindow && !isFinishing && !isDestroyed) {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
            }
        }
        var finished = false
        fun finish(save: Boolean, keepKeyboard: Boolean = false) {
            if (finished || editGeneration != inlineEditGeneration) return
            finished = true
            // Invalidate any queued callbacks before changing focus or touching the IME.
            inlineEditGeneration++
            val newValue = editor.text.toString()
            if (save) {
                putCell(address, newValue)
                val row = Regex("^[A-Z]+(\\d+)$").matchEntire(address)?.groupValues?.get(1)?.toIntOrNull()
                if (row != null) {
                    if (newValue.contains('\n')) wrappedRows.add(row) else wrappedRows.remove(row)
                    cachedExplicitLineCountsByRow = null
                }
            }
            editingAddress = null
            activeInlineCommit = null
            activeInlineCommitForCellChange = null
            keepEditingOnNextCellTap = keepKeyboard
            if (!keepKeyboard) {
                (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
                    .hideSoftInputFromWindow(editor.windowToken, 0)
            }

            // Restore the original TextView before trying the fast in-place refresh.
            // Previously the editor replaced this view, but the fast path updated the
            // detached TextView and skipped render(), leaving the cell stuck in edit mode.
            val editorIndex = parent.indexOfChild(editor)
            if (editorIndex >= 0) {
                parent.removeViewAt(editorIndex)
                parent.addView(cell, editorIndex, params)
            }
            // If the user tapped another cell while the keyboard is open, prioritize
            // handing focus to that cell. Full width scanning and formula refresh can be
            // comparatively expensive, so do them only after the next editor has opened.
            val nextAddress = pendingEditAddress
            pendingEditAddress = null
            val handoffToNextCell = keepKeyboard && nextAddress != null && nextAddress != address

            if (save) {
                if (handoffToNextCell) {
                    // Update the previous cell's visible value immediately without scanning
                    // every populated cell before the next cursor appears.
                    cell.text = gridDisplay(address)
                } else {
                    refreshEditedCellColumn(address)
                    refreshRowHeightInPlace(address)
                    scheduleFormulaRecalculation(setOf("$sheetName!$address"))
                }
            } else {
                cell.text = gridDisplay(address)
            }
            select(address)
            status.text = if (save) "Updated $sheetName!$address" else "Edit cancelled"

            if (handoffToNextCell) {
                mainHandler.post {
                    val target = cellViews[nextAddress!!]
                    if (target != null && editingAddress == null) {
                        select(nextAddress)
                        startInlineEdit(target)
                        // Preserve auto-width and formula recalculation, but do them after
                        // the destination editor has been created and requested focus.
                        mainHandler.post {
                                        refreshEditedCellColumn(address)
                            refreshRowHeightInPlace(address)
                            scheduleFormulaRecalculation(setOf("$sheetName!$address"))
                        }
                    } else {
                        // If the target view disappeared, refresh only the edited column.
                        refreshEditedCellColumn(address)
                        scheduleFormulaRecalculation(setOf("$sheetName!$address"))
                    }
                }
            }
        }
        // This callback is also used if the keyboard is hidden with the system Back button.
        activeInlineCommit = { finish(true) }
        activeInlineCommitForCellChange = { finish(true, keepKeyboard = true) }
        editor.setOnEditorActionListener { _, actionId, event ->
            val enterPressed =
                actionId == android.view.inputmethod.EditorInfo.IME_ACTION_DONE ||
                actionId == android.view.inputmethod.EditorInfo.IME_ACTION_GO ||
                actionId == android.view.inputmethod.EditorInfo.IME_ACTION_NEXT ||
                (event != null && event.keyCode == android.view.KeyEvent.KEYCODE_ENTER &&
                    event.action == android.view.KeyEvent.ACTION_UP)
            if (enterPressed && editor.text.toString().trimStart().startsWith("=")) {
                // Enter on a formula commits/evaluates it; for ordinary text, Enter inserts a newline.
                finish(true)
                true
            } else false
        }
        editor.setOnKeyListener { _, keyCode, event ->
            if (keyCode == android.view.KeyEvent.KEYCODE_ESCAPE && event.action == android.view.KeyEvent.ACTION_UP) {
                finish(false)
                true
            } else false
        }
        editor.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && editGeneration == inlineEditGeneration) {
                // Focus changes can be emitted during cell hand-off. The session guard ensures
                // this callback cannot finish an editor that has already been replaced.
                finish(true, keepKeyboard = true)
            }
        }
    }
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (editingAddress != null) {
            activeInlineCommit?.invoke()
            return
        }
        super.onBackPressed()
    }

    private fun isSoftKeyboardVisible(): Boolean {
        // getWindowVisibleDisplayFrame can be unreliable with edge-to-edge layouts on
        // recent Android versions. Prefer the IME inset API where available.
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val insets = window.decorView.rootWindowInsets
            if (insets != null && insets.isVisible(android.view.WindowInsets.Type.ime())) return true
        }
        val visible = android.graphics.Rect()
        window.decorView.getWindowVisibleDisplayFrame(visible)
        val totalHeight = window.decorView.rootView.height
        return totalHeight - visible.bottom > dp(120)
    }

    /**
     * Finds cell references used by a formula. Range references are expanded so edits
     * anywhere inside a referenced range invalidate the dependent formula.
     */
    private fun formulaDependencies(
        formulaSheet: String,
        formula: String,
        workbook: Map<String, Map<String, String>>
    ): Set<String> {
        val expression = formula.replace(Regex("\"(?:\"\"|[^\"])*\""), " ")
        val pattern = Regex(
            "(?i)(?:'([^']+)'|([A-Z0-9_]+))!\\$?([A-Z]{1,3})\\$?(\\d+)(?::\\$?([A-Z]{1,3})\\$?(\\d+))?" +
                "|(?<![A-Z0-9_!])\\$?([A-Z]{1,3})\\$?(\\d+)(?::\\$?([A-Z]{1,3})\\$?(\\d+))?"
        )
        val result = linkedSetOf<String>()
        pattern.findAll(expression).forEach { match ->
            val after = expression.substring(match.range.last + 1).trimStart()
            if (after.startsWith("(")) return@forEach // Ignore function names such as LOG10(
            val explicitSheet = match.groupValues[1].ifBlank { match.groupValues[2] }
            val requestedSheet = explicitSheet.ifBlank { formulaSheet }
            val targetSheet = workbook.keys.firstOrNull { it.equals(requestedSheet, ignoreCase = true) } ?: return@forEach
            val startColText = match.groupValues[3].ifBlank { match.groupValues[7] }
            val startRowText = match.groupValues[4].ifBlank { match.groupValues[8] }
            val endColText = match.groupValues[5].ifBlank { match.groupValues[9] }
            val endRowText = match.groupValues[6].ifBlank { match.groupValues[10] }
            val startCol = columnIndex(startColText)
            val startRow = startRowText.toIntOrNull() ?: return@forEach
            val endCol = if (endColText.isBlank()) startCol else columnIndex(endColText)
            val endRow = if (endRowText.isBlank()) startRow else endRowText.toIntOrNull() ?: startRow
            val minCol = minOf(startCol, endCol)
            val maxCol = maxOf(startCol, endCol)
            val minRow = minOf(startRow, endRow)
            val maxRow = maxOf(startRow, endRow)
            if (minRow < 1 || maxRow - minRow > 10000 || maxCol - minCol > 100) return@forEach
            for (row in minRow..maxRow) {
                for (col in minCol..maxCol) result.add("$targetSheet!${colName(col)}$row")
            }
        }
        return result
    }

    /**
     * Recalculate formulas off the UI thread. A null changedCells set is used for
     * initial workbook/sheet calculation. After an edit, only that cell and its
     * transitive formula dependents are recalculated; unrelated formulas are skipped.
     */
    /** Recalculate only when the active sheet has formula cells without a valid cached display. */
    private fun scheduleFormulaRecalculationIfNeeded() {
        val activeCells = sheets[sheetName].orEmpty()
        val needsCalculation = activeCells.any { (address, raw) ->
            if (!raw.trimStart().startsWith("=")) return@any false
            val style = styles[sheetName]?.get(address)
            val key = "$sheetName|$address|$raw|${style?.numberFormat ?: "General"}"
            !formulaDisplayCache.containsKey(key)
        }
        if (needsCalculation) {
            Log.i("NiceExcel-Formula", "HYPERFORMULA_CACHE_MISS sheet=$sheetName action=calculate")
            scheduleFormulaRecalculation()
        } else {
            Log.i("NiceExcel-Formula", "HYPERFORMULA_CACHE_HIT sheet=$sheetName action=skip")
        }
    }

    /** User-triggered refresh: clear this sheet's displayed results and recalculate the workbook. */
    private fun refreshCurrentSheetGrid() {
        val keepSheet = sheetName
        val keepCell = selected
        cachedExplicitLineCountsByRow = null
        if (!refreshSheetInPlaceFast()) render()
        sheetName = keepSheet
        selected = keepCell
        cellName.text = keepCell
        formula.setText(sheets[keepSheet]?.get(keepCell).orEmpty())
        selectedCellView = cellViews[keepCell]
        selectedCellView?.let { applyCellBackground(it, keepCell, false) }
        grid.requestLayout(); grid.invalidate()
        headerHorizontal.post {
            val x = bodyHorizontal.scrollX
            headerHorizontal.scrollTo(x, 0)
            frozenRowHorizontal.scrollTo(x, 0)
            bodyHorizontal.requestLayout()
        }
        headerHorizontal.requestLayout(); frozenRowHorizontal.requestLayout(); bodyHorizontal.requestLayout()
        status.text = "Cells grid refreshed • $keepSheet"
        Toast.makeText(this, "Cells grid refreshed", Toast.LENGTH_SHORT).show()
    }
    private fun refreshCurrentSheetFormulas() {
        val targetSheet = sheetName
        val formulaCells = sheets[targetSheet].orEmpty().filterValues { it.trimStart().startsWith("=") }
        if (formulaCells.isEmpty()) {
            status.text = "No formulas to refresh in $targetSheet"
            Toast.makeText(this, "No formulas in $targetSheet", Toast.LENGTH_SHORT).show()
            return
        }
        val prefix = "$targetSheet|"
        formulaDisplayCache.keys.removeAll { it.startsWith(prefix) }
        val spillPrefix = "$targetSheet!"
        formulaSpillCache.keys.filter { it.startsWith(spillPrefix) }.forEach { formulaSpillCache.remove(it) }
        formulaCells.keys.forEach { address -> cellViews[address]?.text = "…" }
        Log.i("NiceExcel-Formula", "NATIVE_FORMULA_MANUAL_REFRESH sheet=$targetSheet formulas=${formulaCells.size}")
        status.text = "Refreshing formulas in $targetSheet…"
        scheduleFormulaRecalculation()
    }

    private fun scheduleFormulaRecalculation(changedCells: Set<String>? = null) {
        val jobId = formulaRecalcJobId.incrementAndGet()
        val revision = workbookRevision.get()
        val activeSheet = sheetName
        val allSheetsSnapshot = sheets.mapValues { (_, cells) -> cells.toMap() }
        val stylesSnapshot = styles.mapValues { (_, map) -> map.toMap() }
        val allFormulas = allSheetsSnapshot.flatMap { (name, cells) ->
            cells.filterValues { it.trimStart().startsWith("=") }.map { (address, raw) -> Triple(name, address, raw) }
        }
        if (allFormulas.isEmpty()) return
        // Always recalculate the complete workbook snapshot after a committed edit.
        // Dependency-only invalidation can miss INDIRECT/OFFSET, named ranges, dynamic
        // references, and cross-sheet chains; those stale results were showing as FAIL
        // in formula-status/check columns after users edited an otherwise unrelated cell.
        // HyperFormula maintains its dependency graph, so requesting all formula cells
        // does not rebuild the engine when the sheet structure is unchanged.
        val formulas = allFormulas
        Log.i(
            "NiceExcel-Formula",
            "HYPERFORMULA_RECALC_SCOPE changedCells=${changedCells?.size ?: -1} formulas=${formulas.size} mode=FULL_WORKBOOK"
        )
        if (formulas.isEmpty()) return

        try {
            backgroundExecutor.execute {
                val results = linkedMapOf<String, Pair<String, String>>()
                val hyperFormulaCalculation = runCatching {
                    HyperFormulaServiceClient.recalculateSnapshot(
                        this@MainActivity, allSheetsSnapshot, formulas
                    )
                }.onFailure { failure ->
                    Log.e("NiceExcel-Formula", "HYPERFORMULA_RUNTIME_FAILURE: no alternate formula engine will be used", failure)
                }.getOrNull()

                fun canonicalFormulaResultMap(source: Map<String, String>): Map<String, String> {
                    val normalized = linkedMapOf<String, String>()
                    source.forEach { (rawKey, value) ->
                        val separator = rawKey.lastIndexOf('!')
                        val key = if (separator > 0 && separator < rawKey.lastIndex) {
                            rawKey.substring(0, separator + 1) +
                                rawKey.substring(separator + 1).uppercase(Locale.US)
                        } else rawKey
                        if (normalized.put(key, value) != null) {
                            Log.w("NiceExcel-Formula", "HYPERFORMULA_DUPLICATE_NORMALIZED_KEY raw=$rawKey normalized=$key")
                        }
                    }
                    return normalized
                }

                val rawResults = hyperFormulaCalculation?.formulaResults.orEmpty()
                val spillResults = canonicalFormulaResultMap(hyperFormulaCalculation?.spillResults.orEmpty())
                val formulaResults = canonicalFormulaResultMap(rawResults)
                val requestedKeys = formulas.map { (name, address, _) -> "$name!${address.uppercase(Locale.US)}" }
                val missingKeys = requestedKeys.filterNot { formulaResults.containsKey(it) }
                Log.i(
                    "NiceExcel-Formula",
                    "HYPERFORMULA_ONLY_RESULT requested=${requestedKeys.size}, returned=${formulaResults.size}, missing=${missingKeys.size}, errors=${requestedKeys.count { formulaResults[it]?.startsWith("#") == true }}"
                )
                if (missingKeys.isNotEmpty()) {
                    Log.e("NiceExcel-Formula", "HYPERFORMULA_ONLY_MISSING cells=${missingKeys.take(40).joinToString(",")}")
                }

                formulas.forEach { (formulaSheet, address, raw) ->
                    if (jobId != formulaRecalcJobId.get() || isFinishing || isDestroyed) return@forEach
                    val st = stylesSnapshot[formulaSheet]?.get(address)
                    val cacheKey = "$formulaSheet|$address|$raw|${st?.numberFormat ?: "General"}"
                    val formulaKey = "$formulaSheet!${address.uppercase(Locale.US)}"
                    val hyperFormulaValue = formulaResults[formulaKey]
                    if (hyperFormulaValue == null) {
                        // A missing engine response is not an Excel formula error.
                        // Keep the last successful cached value (if any) instead of
                        // replacing it with a synthetic #ENGINE! result that can make
                        // workbook status/check columns report a false failure.
                        Log.w(
                            "NiceExcel-Formula",
                            "HYPERFORMULA_RESULT_MISSING sheet=$formulaSheet cell=$address formula=${raw.take(180)} retainingLastKnownValue=true"
                        )
                        return@forEach
                    }
                    val number = hyperFormulaValue.toDoubleOrNull()
                    val rendered = if (number != null) {
                        formatNumber(number, st?.numberFormat ?: "General", hyperFormulaValue)
                    } else {
                        // Genuine HyperFormula values, including Excel errors such as
                        // #DIV/0! and #VALUE!, must pass through unchanged.
                        hyperFormulaValue
                    }
                    Log.i(
                        "NiceExcel-Formula",
                        "FORMULA_VALUE sheet=$formulaSheet cell=$address source=HYPERFORMULA formula=${raw.take(180)} result=${rendered.take(180)}"
                    )
                    results["$formulaSheet!$address"] = cacheKey to rendered
                }

                mainHandler.post {
                    if (isFinishing || isDestroyed) return@post
                    if (jobId != formulaRecalcJobId.get() || revision != workbookRevision.get()) {
                        Log.i(
                            "NiceExcel-Formula",
                            "HYPERFORMULA_STALE_RESULT_IGNORED: job=$jobId currentJob=${formulaRecalcJobId.get()}, revision=$revision currentRevision=${workbookRevision.get()}, sheet=$activeSheet"
                        )
                        return@post
                    }
                    results.forEach { (sheetAddress, result) ->
                        val splitAt = sheetAddress.lastIndexOf('!')
                        if (splitAt <= 0) return@forEach
                        val formulaSheet = sheetAddress.substring(0, splitAt)
                        val address = sheetAddress.substring(splitAt + 1)
                        formulaDisplayCache[result.first] = result.second
                        if (formulaSheet == sheetName) cellViews[address]?.text = result.second
                    }
                    if (hyperFormulaCalculation != null) {
                        // Replace spill cache only after a successful engine response.
                        // A runtime failure must not erase previously calculated FILTER cells.
                        val oldSpillKeys = formulaSpillCache.keys.toList()
                        formulaSpillCache.clear()
                        formulaSpillCache.putAll(spillResults)
                        (oldSpillKeys + formulaSpillCache.keys).toSet().forEach { spillKey ->
                            val splitAt = spillKey.lastIndexOf('!')
                            if (splitAt <= 0) return@forEach
                            val spillSheet = spillKey.substring(0, splitAt)
                            val spillAddress = spillKey.substring(splitAt + 1)
                            if (spillSheet == sheetName && data[spillAddress].isNullOrEmpty()) {
                                cellViews[spillAddress]?.text = formulaSpillCache[spillKey].orEmpty()
                            }
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            // A later edit or sheet render can retry; never calculate with a second engine.
        }
    }

    private fun clearFormulaSpillCache() {
        val oldKeys = formulaSpillCache.keys.toList()
        formulaSpillCache.clear()
        oldKeys.forEach { spillKey ->
            val splitAt = spillKey.lastIndexOf('!')
            if (splitAt <= 0) return@forEach
            val spillSheet = spillKey.substring(0, splitAt)
            val spillAddress = spillKey.substring(splitAt + 1)
            if (spillSheet == sheetName && data[spillAddress].isNullOrEmpty()) {
                cellViews[spillAddress]?.text = ""
            }
        }
    }

    private fun validateCellWrites(writes: Map<String, String>): String? {
        for ((address, value) in writes) {
            val error = dataValidationRulesBySheet[sheetName].orEmpty().filter { address in parseCellRange(it.range) }.firstNotNullOfOrNull { it.validateValue(value) }
            if (error != null) return "$address: $error"
        }
        return null
    }

    private fun putCell(address:String,value:String): Boolean {
        val validationError = validateCellWrites(mapOf(address to value))
        if (validationError != null) {
            status.text = "$address: $validationError"
            Toast.makeText(this, "$address: $validationError", Toast.LENGTH_LONG).show()
            return false
        }
        cachedExplicitLineCountsByRow = null
        clearFormulaSpillCache()
        workbookRevision.incrementAndGet()
        // Do not clear the whole formula cache here. The edit handler immediately
        // schedules dependency-based recalculation, which invalidates only the
        // edited formula and its transitive dependents. Keeping other entries avoids
        // flashing unrelated formula cells to the pending placeholder (…)
        // and avoids needless memory/CPU work on large workbooks.
        undoHistory.getOrPut(sheetName) { mutableListOf() }.add(data.toMap())
        redoHistory.getOrPut(sheetName) { mutableListOf() }.clear()
        if (value.isEmpty()) data.remove(address) else data[address]=value
        return true
    }

    /** Fill a destination range by detecting a numeric/text series or copying formulas with relative references. */
    private fun autoFillDialog() {
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        val source = EditText(this).apply {
            hint = "Pattern/source range, e.g. A1:A2"
            setSingleLine(true)
            setText(selectedRangeLabel ?: selected)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val destination = EditText(this).apply {
            hint = "Fill range, e.g. A1:A20"
            setSingleLine(true)
            setText(selectedRangeLabel ?: selected)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        panel.addView(TextView(this).apply { text = "Source range contains the pattern or formula. Fill range is the complete area to fill; source cells are kept unchanged." })
        panel.addView(source)
        panel.addView(destination)
        AlertDialog.Builder(this)
            .setTitle("AI Auto Fill")
            .setView(panel)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Fill") { _, _ ->
                val sourceLabel = source.text.toString().trim().uppercase(Locale.ROOT)
                val targetLabel = destination.text.toString().trim().uppercase(Locale.ROOT)
                val sourceCells = parseCellRange(sourceLabel)
                val targetCells = parseCellRange(targetLabel)
                if (sourceCells.isEmpty() || targetCells.isEmpty()) {
                    Toast.makeText(this, "Enter valid ranges within the current sheet", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val sourceParts = sourceLabel.split(":")
                if (sourceParts.size != 2 && sourceCells.size > 1) {
                    Toast.makeText(this, "Use a source range such as A1:A2 or A1:B1", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val sourceSet = sourceCells.toSet()
                if (!sourceSet.all { it in targetCells }) {
                    Toast.makeText(this, "Fill range must include the source range", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val sourceValues = sourceCells.map { data[it].orEmpty() }
                if (sourceValues.isEmpty() || sourceValues.all { it.isBlank() }) {
                    Toast.makeText(this, "Source range has no values or formulas", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val srcFirst = cellPosition(sourceCells.first())
                val srcLast = cellPosition(sourceCells.last())
                val targetPositions = targetCells.mapNotNull { address -> cellPosition(address)?.let { it to address } }
                val vertical = srcFirst != null && srcLast != null && srcFirst.second == srcLast.second && srcFirst.first <= srcLast.first
                val horizontal = srcFirst != null && srcLast != null && srcFirst.first == srcLast.first && srcFirst.second <= srcLast.second
                if (sourceCells.size > 1 && !vertical && !horizontal) {
                    Toast.makeText(this, "Source pattern must be one row or one column", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val orderedTargets = if (vertical) targetPositions.sortedBy { it.first.first } else if (horizontal) targetPositions.sortedBy { it.first.second } else targetPositions.sortedWith(compareBy({ it.first.first }, { it.first.second }))
                val seedNumeric = sourceValues.map { it.toDoubleOrNull() }
                val numericSeries = sourceValues.size >= 2 && seedNumeric.all { it != null } && (vertical || horizontal)
                val numericStep = if (numericSeries) seedNumeric.last()!! - seedNumeric[seedNumeric.lastIndex - 1]!! else 0.0
                val trailingNumber = Regex("^(.*?)(-?\\d+(?:\\.\\d+)?)$")
                val textMatches = sourceValues.map { trailingNumber.matchEntire(it) }
                val textSeries = sourceValues.size >= 2 && textMatches.all { it != null } && (vertical || horizontal) &&
                    textMatches.map { it!!.groupValues[1] }.distinct().size == 1
                val textStep = if (textSeries) (textMatches.last()!!.groupValues[2].toDoubleOrNull() ?: 0.0) - (textMatches[textMatches.lastIndex - 1]!!.groupValues[2].toDoubleOrNull() ?: 0.0) else 0.0
                val plannedWrites = linkedMapOf<String, String>()
                val lastSeedAddress = sourceCells.last()
                val lastSeedPos = cellPosition(lastSeedAddress)
                val lastSeedValue = sourceValues.last()
                undoHistory.getOrPut(sheetName) { mutableListOf() }.add(data.toMap())
                redoHistory.getOrPut(sheetName) { mutableListOf() }.clear()
                orderedTargets.forEachIndexed { index, pair ->
                    val (pos, address) = pair
                    if (address in sourceSet) return@forEachIndexed
                    val value = when {
                        lastSeedValue.trimStart().startsWith("=") && lastSeedPos != null -> translateFormula(lastSeedValue, lastSeedPos, pos)
                        numericSeries && lastSeedPos != null -> {
                            val distance = if (vertical) pos.first - lastSeedPos.first else pos.second - lastSeedPos.second
                            if (distance <= 0) data[address].orEmpty() else formatAutoFillNumber((seedNumeric.last()!! + numericStep * distance))
                        }
                        textSeries && lastSeedPos != null -> {
                            val distance = if (vertical) pos.first - lastSeedPos.first else pos.second - lastSeedPos.second
                            if (distance <= 0) data[address].orEmpty() else textMatches.last()!!.groupValues[1] + formatAutoFillNumber((textMatches.last()!!.groupValues[2].toDoubleOrNull() ?: 0.0) + textStep * distance)
                        }
                        else -> {
                            // Repeat a single value, or repeat the seed pattern when no trend can be inferred.
                            val seedIndex = if (vertical) (pos.first - srcFirst!!.first).coerceAtLeast(0) % sourceValues.size
                                else if (horizontal) (pos.second - srcFirst!!.second).coerceAtLeast(0) % sourceValues.size
                                else index % sourceValues.size
                            val seedAddress = sourceCells[seedIndex]
                            val seedPos = cellPosition(seedAddress)
                            val valueAtSeed = sourceValues[seedIndex]
                            if (valueAtSeed.trimStart().startsWith("=") && seedPos != null) translateFormula(valueAtSeed, seedPos, pos) else valueAtSeed
                        }
                    }
                    if (value.isNotEmpty()) plannedWrites[address] = value
                }
                val validationError = validateCellWrites(plannedWrites)
                if (validationError != null) {
                    status.text = "Auto Fill rejected • $validationError"
                    Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                undoHistory.getOrPut(sheetName) { mutableListOf() }.add(data.toMap())
                redoHistory.getOrPut(sheetName) { mutableListOf() }.clear()
                plannedWrites.forEach { (address, value) -> data[address] = value }
                val filled = plannedWrites.size
                workbookRevision.incrementAndGet()
                formulaDisplayCache.clear()
                render()
                scheduleFormulaRecalculation()
                status.text = "AI Auto Fill completed: $filled cell(s) filled in $targetLabel"
            }.showProfessional()
    }

    private fun cellPosition(address: String): Pair<Int, Int>? {
        val match = Regex("^([A-Z]+)([0-9]+)$").matchEntire(address.uppercase(Locale.ROOT)) ?: return null
        val row = match.groupValues[2].toIntOrNull()?.minus(1) ?: return null
        val col = columnIndex(match.groupValues[1])
        return if (row >= 0 && col in 0 until colLimit) row to col else null
    }

    private fun translateFormula(formulaText: String, from: Pair<Int, Int>, to: Pair<Int, Int>): String {
        val rowDelta = to.first - from.first
        val colDelta = to.second - from.second
        val reference = Regex("(?<![A-Za-z0-9_.])(?:(\\$?)([A-Za-z]{1,3})(\\$?)([0-9]+))")
        return reference.replace(formulaText) { match ->
            val colAbsolute = match.groupValues[1] == "\$"
            val colName = match.groupValues[2].uppercase(Locale.ROOT)
            val rowAbsolute = match.groupValues[3] == "\$"
            val row = match.groupValues[4].toIntOrNull() ?: return@replace match.value
            val newCol = if (colAbsolute) columnIndex(colName) else columnIndex(colName) + colDelta
            val newRow = if (rowAbsolute) row - 1 else row - 1 + rowDelta
            if (newCol !in 0 until colLimit || newRow < 0) match.value
            else (if (colAbsolute) "\$" else "") + colNameFromIndex(newCol) + (if (rowAbsolute) "\$" else "") + (newRow + 1)
        }
    }

    private fun colNameFromIndex(index: Int): String {
        var n = index + 1
        val out = StringBuilder()
        while (n > 0) { val rem = (n - 1) % 26; out.append(('A'.code + rem).toChar()); n = (n - 1) / 26 }
        return out.reverse().toString()
    }

    private fun formatAutoFillNumber(value: Double): String =
        if (value.isFinite() && value == kotlin.math.floor(value)) value.toLong().toString() else value.toString()

    private fun insertSymbolMenu() {
        val symbols = arrayOf(
            "©", "®", "™", "°", "±", "×", "÷", "≠", "≤", "≥", "≈", "∞",
            "π", "√", "∑", "∆", "µ", "Ω", "α", "β", "γ", "δ", "λ", "θ",
            "€", "£", "¥", "₹", "$", "¢", "₩", "₽",
            "←", "↑", "→", "↓", "↔", "⇒", "⇐", "✓", "✔", "✕", "★", "☆",
            "•", "…", "—", "–", "§", "¶", "†", "‡", "‰", "℃", "℉"
        )
        AlertDialog.Builder(this).setTitle("Insert symbol into $sheetName!$selected")
            .setItems(symbols) { _, which ->
                val symbol = symbols[which]
                val updated = data[selected].orEmpty() + symbol
                putCell(selected, updated)
                formula.setText(updated)
                refreshEditedCellColumn(selected)
                scheduleFormulaRecalculation(setOf("$sheetName!$selected"))
                status.text = "Inserted symbol $symbol into $sheetName!$selected"
            }
            .setNegativeButton("Cancel", null)
            .showProfessional()
    }

    private fun formulaPickerMenu() {
        val formulas = arrayOf("SUM", "AVERAGE", "COUNT", "COUNTA", "MAX", "MIN", "MEDIAN", "PRODUCT", "IF", "IFERROR", "IFNA", "AND", "OR", "ROUND", "ROUNDUP", "ROUNDDOWN", "ABS", "SQRT", "POWER", "SUMIF", "SUMIFS", "COUNTIF", "COUNTIFS", "AVERAGEIF", "AVERAGEIFS", "MINIFS", "MAXIFS", "CONCAT", "CONCATENATE", "XLOOKUP", "VLOOKUP", "HLOOKUP", "LOOKUP", "INDEX", "MATCH", "CHOOSE", "OFFSET", "INDIRECT", "LEFT", "RIGHT", "MID", "LEN", "TRIM", "UPPER", "LOWER", "PROPER", "TODAY", "NOW", "DATE", "YEAR", "MONTH", "DAY")
        AlertDialog.Builder(this).setTitle("Choose formula")
            .setItems(formulas) { _, which ->
                formula.setText("=" + formulas[which] + "(")
                formula.setSelection(formula.text.length)
                formula.requestFocus()
                status.text = "Formula inserted: ${formulas[which]}"
            }.showProfessional()
    }
    private fun applyFormula() {
        val editedAddress = selected
        putCell(editedAddress, formula.text.toString())
        // Formula-bar edits use the same dependency-only path as inline cell edits.
        // Avoid render(), because a full render schedules a workbook-wide calculation.
        refreshEditedCellColumn(editedAddress)
        scheduleFormulaRecalculation(setOf("$sheetName!$editedAddress"))
        status.text = "Updated $sheetName!$editedAddress"
        (getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager)
            .hideSoftInputFromWindow(formula.windowToken, 0)
    }
    private fun undo() {
        val stack = undoHistory.getOrPut(sheetName) { mutableListOf() }
        if (stack.isEmpty()) { status.text = "Nothing to undo"; return }
        redoHistory.getOrPut(sheetName) { mutableListOf() }.add(data.toMap())
        val previous = stack.removeAt(stack.lastIndex)
        data.clear(); data.putAll(previous)
        formulaDisplayCache.clear()
        render(); formula.setText(data[selected].orEmpty()); scheduleFormulaRecalculation(); status.text = "Undo complete"
    }
    private fun redo() {
        val stack = redoHistory.getOrPut(sheetName) { mutableListOf() }
        if (stack.isEmpty()) { status.text = "Nothing to redo"; return }
        undoHistory.getOrPut(sheetName) { mutableListOf() }.add(data.toMap())
        val next = stack.removeAt(stack.lastIndex)
        data.clear(); data.putAll(next)
        formulaDisplayCache.clear()
        render(); formula.setText(data[selected].orEmpty()); scheduleFormulaRecalculation(); status.text = "Redo complete"
    }
    private fun findReplaceMenu() {
        val panel=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(20),dp(8),dp(20),0) }
        val find=EditText(this).apply { hint="Find text"; setSingleLine(true) }
        val replace=EditText(this).apply { hint="Replace with"; setSingleLine(true) }
        panel.addView(find); panel.addView(replace)
        AlertDialog.Builder(this).setTitle("Find and replace in $sheetName").setView(panel)
            .setPositiveButton("Replace all") { _,_ ->
                val q=find.text.toString()
                if(q.isNotEmpty()) {
                    val plannedWrites = data.toMap().mapNotNull { (address, value) ->
                        if (value.contains(q, true)) address to value.replace(q, replace.text.toString(), ignoreCase = true) else null
                    }.toMap()
                    val validationError = validateCellWrites(plannedWrites)
                    if (validationError != null) {
                        status.text = "Replace All rejected • $validationError"
                        Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                        return@setPositiveButton
                    }
                    var changed=0
                    if (plannedWrites.isNotEmpty()) {
                        undoHistory.getOrPut(sheetName) { mutableListOf() }.add(data.toMap())
                        redoHistory.getOrPut(sheetName) { mutableListOf() }.clear()
                    }
                    plannedWrites.forEach { (address, value) -> data[address] = value; changed++ }
                    if (changed > 0) {
                        formulaDisplayCache.clear()
                        render()
                        scheduleFormulaRecalculation()
                    } else render()
                    formula.setText(data[selected].orEmpty()); status.text="Replaced in $changed cell(s)"
                } else status.text="Enter text to find"
            }.setNeutralButton("Find next") { _,_ ->
                val q=find.text.toString()
                val match=data.entries.firstOrNull { (a,v) -> a>selected && v.contains(q,true) }
                    ?: data.entries.firstOrNull { (_,v) -> v.contains(q,true) }
                if(match!=null) { select(match.key); status.text="Found ${match.key}" } else status.text="No match found"
            }.setNegativeButton("Cancel",null).showProfessional()
    }
    private fun addSheet() {
        val started = SystemClock.elapsedRealtime()
        var n=sheets.size+1; var name="Sheet$n"
        while(sheets.containsKey(name)) { n++; name="Sheet$n" }
        // Formula cache keys include the sheet name, so adding a blank sheet must not
        // invalidate formula results cached for every existing sheet.
        sheets[name]=mutableMapOf()
        styles[name]=mutableMapOf()
        mergedRangesBySheet.remove(name)
        wrappedRowsBySheet[name]=mutableSetOf()
        columnWidthsBySheet[name] = List(colLimit) { c -> autoFitWidth(colName(c).length) }
        sheetName=name; selected="A1"
        lastColumnWidths = columnWidthsBySheet[name]!!
        val fast = refreshSheetInPlaceFast()
        if (!fast) render()
        cellName.text=selected; formula.setText("")
        status.text = "Added $name"
        Log.d("NiceExcelPerf", "addSheet totalMs=${SystemClock.elapsedRealtime() - started} fastPath=$fast")
    }
    private fun sheetOptionsMenu() {
        val options = arrayOf("+ Sheet", "Rename current sheet", "Delete current sheet")
        AlertDialog.Builder(this)
            .setTitle("Sheet options • $sheetName")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> addSheet()
                    1 -> renameSheet(sheetName)
                    2 -> deleteCurrentSheet()
                }
            }
            .setNegativeButton("Cancel", null)
            .showProfessional()
    }

    private fun deleteCurrentSheet() {
        if (sheets.size <= 1) {
            status.text = "At least one sheet must remain"
            return
        }
        val deleting = sheetName
        AlertDialog.Builder(this)
            .setTitle("Delete sheet?")
            .setMessage("Delete '$deleting' and its cell data? This cannot be undone.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                val started = SystemClock.elapsedRealtime()
                sheets.remove(deleting)
                styles.remove(deleting)
                mergedRangesBySheet.remove(deleting)
                wrappedRowsBySheet.remove(deleting)
                columnWidthsBySheet.remove(deleting)
                // Remove only the deleted sheet's cached formula results; keep other sheets warm.
                val cachePrefix = "$deleting|"
                formulaDisplayCache.keys.removeAll { it.startsWith(cachePrefix) }
                sheetName = sheets.keys.first()
                selected = "A1"
                cellName.text = selected
                formula.setText(data[selected].orEmpty())
                val fast = refreshSheetInPlaceFast()
                if (!fast) render()
                status.text = "Deleted sheet: $deleting"
                Log.d("NiceExcelPerf", "deleteSheet totalMs=${SystemClock.elapsedRealtime() - started} fastPath=$fast")
            }
            .showProfessional()
    }

    private fun renameSheet(old:String) {
        val input=EditText(this).apply { setText(old) }
        AlertDialog.Builder(this).setTitle("Rename worksheet").setView(input)
            .setPositiveButton("Rename") { _,_ ->
                val name=input.text.toString().trim()
                if(name.isNotEmpty() && !sheets.containsKey(name)) {
                    val rebuilt=linkedMapOf<String,MutableMap<String,String>>()
                    sheets.forEach { (k,v) -> rebuilt[if(k==old) name else k]=v }
                    formulaDisplayCache.clear()
                    val oldMerges = mergedRangesBySheet.remove(old)
                    if (oldMerges != null) mergedRangesBySheet[name] = oldMerges
                    sheets.clear(); sheets.putAll(rebuilt); if(sheetName==old) sheetName=name; renderTabs()
                }
            }.setNegativeButton("Cancel",null).showProfessional()
    }
    private fun formulaHelp() {
        AlertDialog.Builder(this).setTitle("Formula examples")
            .setMessage("Arithmetic: =A1+B1, =B2*C2\nRanges: =SUM(A1:A10)\nFunctions: SUM, AVERAGE, MIN, MAX, COUNT, COUNTA, COUNTIF, COUNTBLANK, SUMIF, IF, AND, OR, PRODUCT, ABS, SQRT, INT, ROUND, ROUNDUP, ROUNDDOWN, MOD, POWER, CEILING, FLOOR")
            .setPositiveButton("OK",null).showProfessional()
    }
    private fun rangeToolsMenu() {
        val input = EditText(this).apply {
            setSingleLine(true)
            hint = "Example: A1:C5, B:B, or 2:8"
            setText(selected)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(4))
            addView(TextView(this@MainActivity).apply {
                text = "Choose cells, rows, or columns. Examples: A1:C5, B:B, 2:8. Next opens text/fill colour and formatting options."
                textSize = 13f
                setTextColor(Color.DKGRAY)
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle("Apply tools to range")
            .setView(panel)
            .setPositiveButton("Next") { _, _ ->
                val range = parseCellRange(input.text.toString())
                if (range.isEmpty()) {
                    status.text = "Invalid range. Try A1:C5, B:B, or 2:8"
                    Toast.makeText(this, "Invalid range", Toast.LENGTH_SHORT).show()
                } else {
                    showRangeActions(input.text.toString().trim().uppercase(Locale.ROOT), range)
                }
            }
            .setNegativeButton("Cancel", null)
            .showProfessional()
    }

    private fun mergeCellsDialog(vertical: Boolean) {
        val input = EditText(this).apply {
            hint = if (vertical) "Example: A1:A3" else "Example: A1:C1"
            setSingleLine(true)
            setText(selectedRangeLabel ?: selected)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
            addView(TextView(this@MainActivity).apply {
                text = if (vertical) "Enter one column range. All cells must contain the same non-empty value." else "Enter one row range. All cells must contain the same non-empty value."
                textSize = 12f
            })
            addView(input)
        }
        AlertDialog.Builder(this)
            .setTitle(if (vertical) "Merge Top to Bottom" else "Merge Left to Right")
            .setView(wrap)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Merge") { _, _ ->
                val range = input.text.toString().trim().uppercase(Locale.ROOT).replace("\$", "")
                val cells = parseCellRange(range)
                val parts = range.split(":")
                val endpoints = if (parts.size == 2) parts else listOf(range, range)
                val m1 = Regex("^([A-Z]+)([0-9]+)$").matchEntire(endpoints[0])
                val m2 = Regex("^([A-Z]+)([0-9]+)$").matchEntire(endpoints[1])
                if (cells.size < 2 || m1 == null || m2 == null) {
                    Toast.makeText(this, "Enter a valid range such as A1:A3 or A1:C1", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val c1 = columnIndex(m1.groupValues[1]); val c2 = columnIndex(m2.groupValues[1])
                val r1 = m1.groupValues[2].toIntOrNull() ?: 0; val r2 = m2.groupValues[2].toIntOrNull() ?: 0
                val shapeOkay = if (vertical) c1 == c2 && r1 < r2 else r1 == r2 && c1 < c2
                if (!shapeOkay) {
                    Toast.makeText(this, if (vertical) "Use a vertical range like A1:A3" else "Use a horizontal range like A1:C1", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val rawValues = cells.map { data[it].orEmpty() }
                if (rawValues.first().isBlank() || rawValues.any { it != rawValues.first() }) {
                    Toast.makeText(this, "Merge cancelled: every adjacent cell must have the same non-empty value", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                val targetRange = "${endpoints[0]}:${endpoints[1]}"
                val existing = mergedRangesBySheet.getOrPut(sheetName) { mutableListOf() }
                val overlaps = existing.any { old ->
                    val oldCells = parseCellRange(old)
                    oldCells.any { it in cells }
                }
                if (overlaps) {
                    Toast.makeText(this, "Range overlaps an existing merge. Unmerge it first.", Toast.LENGTH_LONG).show()
                    return@setPositiveButton
                }
                existing.add(targetRange)
                // Keep a clean in-memory backup of identical values/styles so Unmerge can
                // restore the cells. XLSX writers may omit subordinate values for OOXML compatibility.
                cells.drop(1).forEach { address ->
                    data.remove(address)
                    sheetStyles.remove(address)
                }
                selected = endpoints[0]
                selectedRangeLabel = targetRange
                selectedRangeCells = cells
                cellName.text = selected
                formula.setText(data[selected].orEmpty())
                render()
                status.text = "Merged $targetRange"
            }.showProfessional()
    }

    private fun unmergeCellsDialog() {
        val input = EditText(this).apply {
            hint = "Example: A1:A3"
            setSingleLine(true)
            setText(selectedRangeLabel ?: selected)
            setSelection(text.length)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        AlertDialog.Builder(this).setTitle("Unmerge range")
            .setMessage("Enter the exact merged range to unmerge.")
            .setView(input)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Unmerge") { _, _ ->
                val range = input.text.toString().trim().uppercase(Locale.ROOT).replace("$", "")
                val removed = mergedRangesBySheet[sheetName]?.remove(range) == true
                if (removed) {
                    val parts = range.split(":")
                    val cells = parseCellRange(range)
                    val anchorAddress = parts.firstOrNull().orEmpty()
                    val anchorValue = data[anchorAddress].orEmpty()
                    val anchorStyle = sheetStyles[anchorAddress]?.copy()
                    // Excel stores only the anchor value in a merged range. Recreate the
                    // identical values on unmerge, matching this app's merge validation rule.
                    if (anchorValue.isNotEmpty()) cells.drop(1).forEach { address ->
                        data[address] = anchorValue
                        if (anchorStyle != null) sheetStyles[address] = anchorStyle.copy()
                    }
                    selectedRangeCells = emptyList(); selectedRangeLabel = null
                    render(); status.text = "Unmerged $range"
                } else {
                    Toast.makeText(this, "Exact merged range not found", Toast.LENGTH_LONG).show()
                }
            }.showProfessional()
    }

    private fun applyMergedCellPresentation() {
        if (cellViews.isEmpty()) return
        // Reset transforms first. Never change layout width/height: each cell lives inside
        // a fixed row/column LinearLayout, and resizing it shifts the grid geometry.
        cellViews.forEach { (address, view) ->
            mergedOriginalTextSizes.putIfAbsent(view, view.textSize)
            view.visibility = android.view.View.VISIBLE
            view.scaleX = 1f
            view.scaleY = 1f
            view.pivotX = 0f
            view.pivotY = 0f
            view.translationX = 0f
            view.translationY = 0f
            view.translationZ = 0f
            view.setTextScaleX(1f)
            val originalTextSize = mergedOriginalTextSizes[view] ?: view.textSize
            view.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, originalTextSize)
        }
        for (i in 0 until grid.childCount) {
            (grid.getChildAt(i) as? LinearLayout)?.translationZ = 0f
        }
        mergedRangesBySheet[sheetName].orEmpty().forEach { range ->
            val parts = range.split(":")
            if (parts.size != 2) return@forEach
            val start = Regex("^([A-Z]+)([0-9]+)$").matchEntire(parts[0]) ?: return@forEach
            val end = Regex("^([A-Z]+)([0-9]+)$").matchEntire(parts[1]) ?: return@forEach
            val c1 = columnIndex(start.groupValues[1]); val c2 = columnIndex(end.groupValues[1])
            val r1 = start.groupValues[2].toIntOrNull() ?: return@forEach
            val r2 = end.groupValues[2].toIntOrNull() ?: return@forEach
            if (c1 !in 0 until colLimit || c2 !in 0 until colLimit || r1 !in 1..rowCount || r2 !in 1..rowCount || c1 > c2 || r1 > r2) return@forEach
            val horizontal = r1 == r2 && c2 > c1
            val vertical = c1 == c2 && r2 > r1
            if (!horizontal && !vertical) return@forEach
            val anchor = cellViews[parts[0]] ?: return@forEach
            val baseWidth = dp(lastColumnWidths.getOrElse(c1) { 39 }).coerceAtLeast(1)
            val baseHeight = dp(rowHeightPx(r1)).coerceAtLeast(1)
            val mergedWidth = if (horizontal) (c1..c2).sumOf { dp(lastColumnWidths.getOrElse(it) { 39 }) } else baseWidth
            val mergedHeight = if (vertical) (r1..r2).sumOf { dp(rowHeightPx(it)) } else baseHeight
            val scaleX = mergedWidth.toFloat() / baseWidth
            val scaleY = mergedHeight.toFloat() / baseHeight
            anchor.pivotX = 0f
            anchor.pivotY = 0f
            anchor.scaleX = scaleX
            anchor.scaleY = scaleY
            // Counter-scale the glyphs so the merged cell grows but its text remains normal-sized.
            anchor.setTextScaleX(1f / scaleX.coerceAtLeast(0.01f))
            val originalTextSize = mergedOriginalTextSizes[anchor] ?: anchor.textSize
            anchor.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, originalTextSize / scaleY.coerceAtLeast(0.01f))
            anchor.translationZ = dp(8).toFloat()
            anchor.bringToFront()
            if (horizontal) {
                for (c in c1 + 1..c2) cellViews["${colName(c)}$r1"]?.visibility = android.view.View.INVISIBLE
            } else {
                val rowView = if (r1 == 1) frozenFirstRow else
                    (0 until grid.childCount).asSequence().mapNotNull { grid.getChildAt(it) as? LinearLayout }
                        .firstOrNull { (it.tag as? Int) == r1 }
                rowView?.translationZ = dp(8).toFloat()
                for (r in r1 + 1..r2) cellViews["${colName(c1)}$r"]?.visibility = android.view.View.INVISIBLE
            }
        }
    }

    private fun parseCellRange(raw: String): List<String> {
        val text = raw.trim().uppercase(Locale.ROOT).replace("$", "")
        if (text.isEmpty()) return emptyList()
        val cellPattern = Regex("^([A-Z]+)([0-9]+)$")
        val columnPattern = Regex("^([A-Z]+):([A-Z]+)$")
        val rowPattern = Regex("^([0-9]+):([0-9]+)$")
        val parts = text.split(":")
        if (parts.size == 1) {
            val m = cellPattern.matchEntire(text) ?: return emptyList()
            val col = columnIndex(m.groupValues[1])
            val row = m.groupValues[2].toIntOrNull() ?: return emptyList()
            return if (col in 0 until colLimit && row in 1..rowCount) listOf("${colName(col)}$row") else emptyList()
        }
        if (parts.size != 2) return emptyList()
        val cm = columnPattern.matchEntire(text)
        if (cm != null) {
            val c1 = columnIndex(cm.groupValues[1]); val c2 = columnIndex(cm.groupValues[2])
            if (c1 !in 0 until colLimit || c2 !in 0 until colLimit || c1 > c2) return emptyList()
            return buildList { for (r in 1..rowCount) for (c in c1..c2) add("${colName(c)}$r") }
        }
        val rm = rowPattern.matchEntire(text)
        if (rm != null) {
            val r1 = rm.groupValues[1].toIntOrNull() ?: return emptyList()
            val r2 = rm.groupValues[2].toIntOrNull() ?: return emptyList()
            if (r1 !in 1..rowCount || r2 !in 1..rowCount || r1 > r2) return emptyList()
            return buildList { for (r in r1..r2) for (c in 0 until colLimit) add("${colName(c)}$r") }
        }
        val a = cellPattern.matchEntire(parts[0]) ?: return emptyList()
        val b = cellPattern.matchEntire(parts[1]) ?: return emptyList()
        val c1 = columnIndex(a.groupValues[1]); val c2 = columnIndex(b.groupValues[1])
        val r1 = a.groupValues[2].toIntOrNull() ?: return emptyList()
        val r2 = b.groupValues[2].toIntOrNull() ?: return emptyList()
        if (c1 !in 0 until colLimit || c2 !in 0 until colLimit || r1 !in 1..rowCount || r2 !in 1..rowCount || c1 > c2 || r1 > r2) return emptyList()
        return buildList { for (r in r1..r2) for (c in c1..c2) add("${colName(c)}$r") }
    }

    private fun showRangeActions(
        rangeLabel: String,
        cells: List<String>,
        pendingStyles: MutableMap<String, CellStyle> = cells.associateWith { styleFor(it).copy() }.toMutableMap()
    ) {
        val actions = arrayOf(
            "Text color", "Cell fill color", "Text alignment", "Bold on/off",
            "Italic on/off", "Underline on/off", "Font size", "Number format",
            "Cell borders on/off", "Clear formatting", "Clear cell contents now"
        )
        AlertDialog.Builder(this)
            .setTitle("Range $rangeLabel · ${cells.size} cells")
            .setItems(actions) { _, which ->
                fun continueEditing(message: String) {
                    status.text = "$message · Pending changes for $rangeLabel (tap Apply to commit)"
                    showRangeActions(rangeLabel, cells, pendingStyles)
                }
                when (which) {
                    0 -> chooseColor("Text color for $rangeLabel") { color ->
                        cells.forEach { pendingStyles.getValue(it).textColor = color }
                        continueEditing("Text color selected")
                    }
                    1 -> chooseColor("Cell fill for $rangeLabel") { color ->
                        cells.forEach { pendingStyles.getValue(it).fillColor = color }
                        continueEditing("Cell fill selected")
                    }
                    2 -> {
                        val options = arrayOf("Left", "Center", "Right")
                        AlertDialog.Builder(this).setTitle("Alignment for $rangeLabel").setItems(options) { _, index ->
                            val gravity = when (index) { 1 -> Gravity.CENTER; 2 -> Gravity.CENTER_VERTICAL or Gravity.END; else -> Gravity.CENTER_VERTICAL or Gravity.START }
                            cells.forEach { pendingStyles.getValue(it).alignment = gravity }
                            continueEditing("Alignment selected")
                        }.setNegativeButton("Cancel", null).showProfessional()
                    }
                    3 -> { cells.forEach { val st = pendingStyles.getValue(it); st.bold = !st.bold }; continueEditing("Bold toggled") }
                    4 -> { cells.forEach { val st = pendingStyles.getValue(it); st.italic = !st.italic }; continueEditing("Italic toggled") }
                    5 -> { cells.forEach { val st = pendingStyles.getValue(it); st.underline = !st.underline }; continueEditing("Underline toggled") }
                    6 -> {
                        val input = EditText(this).apply {
                            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                            setText(pendingStyles[cells.first()]?.fontSize?.toInt()?.toString() ?: "13")
                            hint = "8–32"
                        }
                        AlertDialog.Builder(this).setTitle("Font size for $rangeLabel").setView(input)
                            .setPositiveButton("Set") { _, _ ->
                                val size = input.text.toString().toFloatOrNull()?.coerceIn(8f, 32f)
                                if (size != null) {
                                    cells.forEach { pendingStyles.getValue(it).fontSize = size }
                                    continueEditing("Font size selected")
                                } else {
                                    Toast.makeText(this, "Enter a font size from 8 to 32", Toast.LENGTH_SHORT).show()
                                    showRangeActions(rangeLabel, cells, pendingStyles)
                                }
                            }.setNegativeButton("Cancel") { _, _ -> showRangeActions(rangeLabel, cells, pendingStyles) }.showProfessional()
                    }
                    7 -> {
                        val opts = arrayOf("General", "Number (2 decimals)", "Percentage", "Currency", "Date (text display)")
                        AlertDialog.Builder(this).setTitle("Number format for $rangeLabel").setItems(opts) { _, index ->
                            cells.forEach { pendingStyles.getValue(it).numberFormat = opts[index] }
                            continueEditing("Number format selected")
                        }.setNegativeButton("Cancel") { _, _ -> showRangeActions(rangeLabel, cells, pendingStyles) }.showProfessional()
                    }
                    8 -> { cells.forEach { val st = pendingStyles.getValue(it); st.border = !st.border }; continueEditing("Borders toggled") }
                    9 -> { cells.forEach { pendingStyles[it] = CellStyle() }; continueEditing("Clear formatting selected") }
                    10 -> {
                        // Content clearing is intentionally immediate; only format changes are staged.
                        cells.forEach { data.remove(it) }
                        formulaDisplayCache.clear()
                        if (selected in cells) formula.setText("")
                        refreshStyledCells(cells)
                        status.text = "Contents cleared for $rangeLabel"
                    }
                }
            }
            .setPositiveButton("Apply") { _, _ ->
                cells.forEach { address ->
                    val staged = pendingStyles[address]
                    if (staged != null && staged == CellStyle()) sheetStyles.remove(address)
                    else if (staged != null) sheetStyles[address] = staged.copy()
                }
                refreshStyledCells(cells)
                status.text = "Applied all formatting changes to $rangeLabel"
                Toast.makeText(this, "Formatting applied to $rangeLabel", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .showProfessional()
    }

    private fun formattingMenu() {
        val rangeCells = selectedRangeCells.toList()
        val targetLabel = selectedRangeLabel ?: selected
        val options = arrayOf(
            "Bold on/off", "Italic on/off", "Underline on/off", "Font size", "Text color", "Cell fill color",
            "Alignment", "Number format", "Cell borders", "Clear formatting", "Clear cell", "Find / replace"
        )
        AlertDialog.Builder(this).setTitle("Format $targetLabel").setItems(options) { _, which ->
            val targets = if (rangeCells.isNotEmpty()) rangeCells else listOf(selected)
            fun refresh(message: String) { refreshStyledCells(targets); status.text = "$message: $targetLabel" }
            when (which) {
                0 -> { targets.forEach { styleFor(it).bold = !styleFor(it).bold }; refresh("Bold updated") }
                1 -> { targets.forEach { styleFor(it).italic = !styleFor(it).italic }; refresh("Italic updated") }
                2 -> { targets.forEach { styleFor(it).underline = !styleFor(it).underline }; refresh("Underline updated") }
                3 -> if (rangeCells.isNotEmpty()) chooseRangeFontSize(targetLabel, targets) else chooseFontSize()
                4 -> chooseColor("Text color for $targetLabel") { color -> targets.forEach { styleFor(it).textColor = color }; refresh("Text color applied") }
                5 -> chooseColor("Cell fill color for $targetLabel") { color -> targets.forEach { styleFor(it).fillColor = color }; refresh("Cell fill applied") }
                6 -> chooseAlignmentForTargets(targets, targetLabel)
                7 -> if (rangeCells.isNotEmpty()) chooseRangeNumberFormat(targetLabel, targets) else chooseNumberFormat()
                8 -> { targets.forEach { styleFor(it).border = !styleFor(it).border }; refresh("Borders updated") }
                9 -> { targets.forEach { sheetStyles.remove(it) }; refresh("Formatting cleared") }
                10 -> { if (rangeCells.isNotEmpty()) { targets.forEach { data.remove(it) }; formulaDisplayCache.clear(); formula.setText(""); refresh("Contents cleared") } else { putCell(selected, ""); formula.setText(""); render(); status.text = "Cell cleared: $selected" } }
                11 -> findReplaceMenu()
            }
        }.showProfessional()
    }

    private fun chooseAlignmentForTargets(targets: List<String>, label: String) {
        val opts = arrayOf("Left", "Center", "Right")
        AlertDialog.Builder(this).setTitle("Alignment for $label").setItems(opts) { _, index ->
            val alignment = when (index) { 1 -> Gravity.CENTER; 2 -> Gravity.CENTER_VERTICAL or Gravity.END; else -> Gravity.CENTER_VERTICAL or Gravity.START }
            targets.forEach { styleFor(it).alignment = alignment }
            refreshStyledCells(targets); status.text = "Alignment applied to $label"
        }.showProfessional()
    }

    private fun chooseRangeFontSize(label: String, targets: List<String>) {
        val currentSize = targets.firstOrNull()?.let { styleFor(it).fontSize } ?: 13f
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setText(currentSize.toInt().toString())
            hint = "8–32"
        }
        AlertDialog.Builder(this).setTitle("Font size for $label").setView(input)
            .setPositiveButton("Apply") { _, _ ->
                val size = input.text.toString().toFloatOrNull()
                if (size == null) {
                    Toast.makeText(this, "Enter a font size from 8 to 32", Toast.LENGTH_SHORT).show()
                } else {
                    targets.forEach { styleFor(it).fontSize = size.coerceIn(8f, 32f) }
                    refreshStyledCells(targets)
                    status.text = "Font size applied to $label"
                }
            }
            .setNegativeButton("Cancel", null).showProfessional()
    }

    private fun chooseRangeNumberFormat(label: String, targets: List<String>) {
        val opts = arrayOf("General", "Number (2 decimals)", "Percentage", "Currency", "Date (text display)")
        AlertDialog.Builder(this).setTitle("Number format for $label").setItems(opts) { _, index ->
            targets.forEach { styleFor(it).numberFormat = opts[index] }
            refreshStyledCells(targets)
            status.text = "Number format applied to $label: ${opts[index]}"
        }.setNegativeButton("Cancel", null).showProfessional()
    }

    private fun chooseFontSize() {
        val input = EditText(this).apply { inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL; setText(styleFor(selected).fontSize.toInt().toString()); hint = "8–32" }
        AlertDialog.Builder(this).setTitle("Font size").setView(input)
            .setPositiveButton("Apply") { _, _ -> input.text.toString().toFloatOrNull()?.let { styleFor(selected).fontSize = it.coerceIn(8f, 32f) }; refreshStyledCells(listOf(selected)) }
            .setNegativeButton("Cancel", null).showProfessional()
    }

    private fun chooseColor(title: String, apply: (Int) -> Unit) {
        val names = arrayOf(
            "Deep • Blue", "Deep • Orange", "Deep • Gray", "Deep • Gold", "Deep • Sky Blue",
            "Deep • Green", "Deep • Navy", "Deep • Brown", "Deep • Charcoal", "Deep • Mustard",
            "Light • Blue", "Light • Orange", "Light • Gray", "Light • Gold", "Light • Sky Blue",
            "Light • Green", "Light • Periwinkle", "Light • Peach", "Light • Silver", "Light • Yellow"
        )
        val colors = intArrayOf(
            0xFF4472C4.toInt(), 0xFFED7D31.toInt(), 0xFFA5A5A5.toInt(), 0xFFFFC000.toInt(), 0xFF5B9BD5.toInt(),
            0xFF70AD47.toInt(), 0xFF264478.toInt(), 0xFF9E480E.toInt(), 0xFF636363.toInt(), 0xFF997300.toInt(),
            0xFFD9E2F3.toInt(), 0xFFFCE4D6.toInt(), 0xFFEDEDED.toInt(), 0xFFFFF2CC.toInt(), 0xFFDDEBF7.toInt(),
            0xFFE2F0D9.toInt(), 0xFFB4C7E7.toInt(), 0xFFF4B183.toInt(), 0xFFD9D9D9.toInt(), 0xFFFFE699.toInt()
        )
        AlertDialog.Builder(this).setTitle(title).setItems(names) { _, which -> apply(colors[which]); status.text = "$title applied" }.showProfessional()
    }

    private fun chooseAlignment() {
        val opts = arrayOf("Left", "Center", "Right")
        AlertDialog.Builder(this).setTitle("Text alignment").setItems(opts) { _, alignmentIndex ->
            val alignment = when (alignmentIndex) {
                1 -> Gravity.CENTER
                2 -> Gravity.CENTER_VERTICAL or Gravity.END
                else -> Gravity.CENTER_VERTICAL or Gravity.START
            }
            AlertDialog.Builder(this)
                .setTitle("Apply alignment to")
                .setItems(arrayOf("Selected cell only", "Entire column")) { _, scope ->
                    val targets = if (scope == 0) {
                        listOf(selected).also { styleFor(selected).alignment = alignment }
                    } else {
                        val col = Regex("^([A-Z]+)").find(selected)?.groupValues?.get(1) ?: "A"
                        (1..rowCount).map { "$col$it" }.also { addresses -> addresses.forEach { styleFor(it).alignment = alignment } }
                    }
                    refreshStyledCells(targets)
                    status.text = if (scope == 0) "Alignment applied to $selected" else "Alignment applied to column ${Regex("^([A-Z]+)").find(selected)?.groupValues?.get(1) ?: "A"}"
                }.showProfessional()
        }.showProfessional()
    }

    private fun chooseNumberFormat() {
        val opts = arrayOf("General", "Number (2 decimals)", "Percentage", "Currency", "Date (text display)")
        AlertDialog.Builder(this).setTitle("Number format").setItems(opts) { _, i ->
            styleFor(selected).numberFormat = opts[i]
            refreshStyledCells(listOf(selected)); status.text = "Number format set: ${opts[i]}"
        }.showProfessional()
    }

    private fun tableMenu() {
        val rangeInput = EditText(this).apply {
            hint = "Enter range, e.g. A1:D20"
            setSingleLine(true)
            setText(selectedRangeLabel?.takeIf { it.contains(":") } ?: run {
                val used = usedRange()
                "A1:${colName(used.second)}${used.first}"
            })
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(8))
            addView(TextView(this@MainActivity).apply {
                text = "Select the exact table range. Formatting applies to every cell in both the selected rows and columns."
                textSize = 13f
                setTextColor(themedCellTextColor(Color.rgb(24,32,39)))
                setPadding(0, 0, 0, dp(8))
            })
            addView(rangeInput, LinearLayout.LayoutParams(-1, -2))
        }
        val actions = listOf(
            "Format first row as heading",
            "Apply table style to full range",
            "Apply THICK borders to full range",
            "Remove table styling from range",
            "Clear first-row heading"
        )
        lateinit var dialog: android.app.AlertDialog
        actions.forEachIndexed { index, label ->
            val button = TextView(this).apply {
                text = label
                textSize = 15f
                setTextColor(themedCellTextColor(Color.rgb(24,32,39)))
                setPadding(dp(12), dp(13), dp(12), dp(13))
                isClickable = true
                isFocusable = true
                background = roundedToolbarBackground(themedSurface(Color.WHITE), themedColor(Color.rgb(204,218,209)), 8)
                setOnClickListener {
                    val range = rangeInput.text.toString().trim().uppercase(Locale.ROOT)
                    val cells = parseCellRange(range)
                    if (cells.isEmpty()) {
                        status.text = "Invalid range. Example: A1:D20"
                        rangeInput.error = "Use a valid range such as A1:D20"
                    } else {
                        dialog.dismiss()
                        applyTableRangeAction(index, cells, range)
                    }
                }
            }
            panel.addView(button, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(5) })
        }
        dialog = android.app.AlertDialog.Builder(this)
            .setTitle("Table and borders")
            .setView(panel)
            .setNegativeButton("Cancel", null)
            .create()
        dialog.show()
    }

    private fun applyTableRangeAction(action: Int, cells: List<String>, range: String) {
        val affected = linkedSetOf<String>()
        val rows = cells.mapNotNull { Regex("[0-9]+").find(it)?.value?.toIntOrNull() }.distinct().sorted()
        val columns = cells.mapNotNull { Regex("^[A-Z]+").find(it)?.value }.distinct().sortedBy { columnIndex(it) }
        if (rows.isEmpty() || columns.isEmpty()) { status.text = "Invalid table range"; return }
        val headerRow = rows.first()
        when (action) {
            0 -> {
                tableHeaderRow = headerRow
                columns.forEachIndexed { index, col ->
                    val address = "${col}$headerRow"; affected.add(address)
                    styleFor(address).apply {
                        bold = true; fillColor = dayPalettes[dayPaletteIndex.coerceIn(dayPalettes.indices)].primary
                        textColor = themedColor(Color.WHITE); border = true
                    }
                }
                status.text = "Header applied to ${columns.first()}${headerRow}:${columns.last()}${headerRow}"
            }
            1 -> {
                cells.forEach { address ->
                    affected.add(address)
                    val row = Regex("[0-9]+").find(address)?.value?.toIntOrNull() ?: headerRow
                    val col = Regex("^[A-Z]+").find(address)?.value ?: columns.first()
                    val st = styleFor(address)
                    st.border = true
                    if (row == headerRow) {
                        st.bold = true; st.fillColor = dayPalettes[dayPaletteIndex.coerceIn(dayPalettes.indices)].primary; st.textColor = themedColor(Color.WHITE)
                    } else {
                        st.fillColor = if (darkMode) Color.rgb(18,26,43) else if ((columnIndex(col) + row) % 2 == 0) 0xFFE8F5E9.toInt() else themedSurface(Color.WHITE)
                    }
                }
                tableHeaderRow = headerRow
                status.text = "Table style applied to $range"
            }
            2 -> {
                cells.forEach { address ->
                    affected.add(address)
                    styleFor(address).apply { border = true; thickBorder = true }
                }
                status.text = "Thick row and column borders applied to $range"
            }
            3 -> {
                cells.forEach { address ->
                    affected.add(address)
                    sheetStyles[address]?.let { st ->
                        st.border = false; st.thickBorder = false; st.bold = false
                        st.fillColor = themedSurface(Color.WHITE)
                        st.textColor = themedCellTextColor(Color.rgb(24, 32, 39))
                        if (st == CellStyle()) sheetStyles.remove(address)
                    }
                }
                if (tableHeaderRow?.let { it in rows } == true) tableHeaderRow = null
                status.text = "Table styling removed from $range"
            }
            4 -> {
                columns.forEach { col ->
                    val address = "${col}$headerRow"; affected.add(address)
                    sheetStyles[address]?.let { st ->
                        st.bold = false; st.fillColor = themedSurface(Color.WHITE)
                        st.textColor = themedCellTextColor(Color.rgb(24, 32, 39))
                        st.border = false; st.thickBorder = false
                        if (st == CellStyle()) sheetStyles.remove(address)
                    }
                }
                if (tableHeaderRow == headerRow) tableHeaderRow = null
                status.text = "Heading cleared for $range"
            }
        }
        workbookRevision.incrementAndGet()
        refreshStyledCells(affected)
    }

    /** Returns the last used row and column (zero-based column), including formula cells. */
    private fun usedRange(): Pair<Int, Int> {
        var foundUsedCell = false
        var lastRow = 1
        var lastCol = 0
        val addressPattern = Regex("([A-Z]+)([0-9]+)", RegexOption.IGNORE_CASE)
        data.forEach { (address, value) ->
            if (value.isBlank()) return@forEach
            val match = addressPattern.matchEntire(address) ?: return@forEach
            foundUsedCell = true
            lastCol = max(lastCol, columnIndex(match.groupValues[1].uppercase(Locale.ROOT)))
            lastRow = max(lastRow, match.groupValues[2].toIntOrNull() ?: 1)
        }
        if (!foundUsedCell) {
            val match = addressPattern.matchEntire(selected)
            val row = match?.groupValues?.get(2)?.toIntOrNull() ?: 1
            val col = match?.groupValues?.get(1)?.uppercase(Locale.ROOT)?.let { columnIndex(it) } ?: 0
            return max(1, row) to col.coerceIn(0, colLimit - 1)
        }
        return lastRow.coerceAtLeast(1) to lastCol.coerceIn(0, colLimit - 1)
    }

    private fun columnIndex(column: String): Int {
        var result = 0
        column.forEach { result = result * 26 + (it.uppercaseChar() - 'A' + 1) }
        return (result - 1).coerceAtLeast(0)
    }

    private fun conditionalFormattingMenu() {
        val rangeInput = EditText(this).apply {
            hint = "Range e.g. A1:D20"
            setSingleLine(true)
            setText(selectedRangeLabel ?: selected)
        }
        val options = arrayOf("Greater than", "Less than", "Equal to", "Text contains", "Duplicate values", "Blank cells")
        AlertDialog.Builder(this).setTitle("Conditional Formatting")
            .setView(rangeInput)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Next") { _, _ ->
                val rawRange = rangeInput.text.toString().trim().uppercase(Locale.ROOT)
                val range = if (Regex("^[A-Z]{1,3}[0-9]+$").matches(rawRange)) "$rawRange:$rawRange" else rawRange
                val cells = parseCellRange(range)
                if (cells.isEmpty()) {
                    status.text = "Enter a valid range such as A1:D20"
                    return@setPositiveButton
                }
                AlertDialog.Builder(this).setTitle("Choose conditional rule")
                    .setItems(options) { _, which ->
                        if (which >= 4) {
                            val rule = ConditionalFormatRule(
                                type = if (which == 4) "duplicateValues" else "blanks",
                                range = range
                            )
                            applyConditionalRule(rule, cells)
                        } else {
                            val valueInput = EditText(this).apply {
                                hint = if (which == 3) "Text to find" else "Number"
                                setSingleLine(true)
                            }
                            AlertDialog.Builder(this).setTitle(options[which])
                                .setView(valueInput)
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Apply") { _, _ ->
                                    val value = valueInput.text.toString().trim()
                                    if (value.isEmpty()) {
                                        status.text = "Enter a value"
                                        return@setPositiveButton
                                    }
                                    val type = if (which == 3) "textContains" else "cellValue"
                                    val op = when (which) {
                                        0 -> "greaterThan"
                                        1 -> "lessThan"
                                        else -> "equal"
                                    }
                                    applyConditionalRule(
                                        ConditionalFormatRule(type = type, range = range, operator = op, value = value, text = value),
                                        cells
                                    )
                                }.showProfessional()
                        }
                    }
                    .setNegativeButton("Cancel", null)
                    .showProfessional()
            }
            .showProfessional()
    }

    private fun applyConditionalRule(rule: ConditionalFormatRule, cells: List<String>) {
        val error = ConditionalFormatting.validate(rule)
        if (error != null) {
            status.text = error
            return
        }
        val normalized = rule.copy(id = rule.id.ifBlank { "cf-" + System.currentTimeMillis() }, range = rule.range.uppercase(Locale.ROOT), fillColor = rule.fillColor ?: "#FFF2CC", fontColor = rule.fontColor ?: "#7F6000")
        val rules = conditionalFormattingRulesBySheet.getOrPut(sheetName) { mutableListOf() }
        rules.removeAll { it.range.equals(normalized.range, true) && it.type == normalized.type && it.operator == normalized.operator }
        rules.add(normalized)
        val changed = cells.count { conditionalRuleMatches(normalized, it) }
        render()
        status.text = "Conditional formatting rule saved • $changed matching cell(s)"
    }

    private fun dataValidationMenu() {
        val rangeInput = EditText(this).apply {
            hint = "Range e.g. A1:A20"
            setSingleLine(true)
            setText(selectedRangeLabel ?: selected)
        }
        val choices = arrayOf("Whole numbers", "Decimal numbers", "Text only", "Allowed list")
        AlertDialog.Builder(this).setTitle("Data Validation")
            .setView(rangeInput)
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Next") { _, _ ->
                val range = rangeInput.text.toString().trim().uppercase(Locale.ROOT).replace("$", "")
                val cells = parseCellRange(range)
                if (cells.isEmpty()) {
                    status.text = "Enter a valid range"
                    return@setPositiveButton
                }
                val parts = range.split(":")
                val normalizedRange = if (parts.size == 1) "$range:$range" else range
                AlertDialog.Builder(this).setTitle("Choose validation type")
                    .setItems(choices) { _, which ->
                        fun installRule(type: DataValidationRule.Type, allowed: List<String> = emptyList()) {
                            val rule = DataValidationRule(sheetName, normalizedRange, type, allowed)
                            val definitionError = rule.validateDefinition()
                            if (definitionError != null) {
                                status.text = definitionError
                                Toast.makeText(this, definitionError, Toast.LENGTH_LONG).show()
                                return
                            }
                            val invalid = cells.filter { address -> rule.validateValue(data[address].orEmpty()) != null }
                            if (invalid.isNotEmpty()) {
                                status.text = "Existing invalid cells: ${invalid.take(6).joinToString()}"
                                Toast.makeText(this, status.text, Toast.LENGTH_LONG).show()
                                return
                            }
                            val rules = dataValidationRulesBySheet.getOrPut(sheetName) { mutableListOf() }
                            rules.removeAll { it.range.equals(normalizedRange, true) }
                            rules.add(rule)
                            status.text = "Validation rule saved for $sheetName!$normalizedRange"
                        }
                        if (which == 3) {
                            val allowedInput = EditText(this).apply { hint = "Allowed values separated by commas"; setSingleLine(true) }
                            AlertDialog.Builder(this).setTitle("Allowed values").setView(allowedInput)
                                .setNegativeButton("Cancel", null)
                                .setPositiveButton("Save rule") { _, _ ->
                                    val allowed = allowedInput.text.toString().split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()
                                    installRule(DataValidationRule.Type.LIST, allowed)
                                }.showProfessional()
                        } else {
                            val type = when (which) { 0 -> DataValidationRule.Type.WHOLE; 1 -> DataValidationRule.Type.DECIMAL; else -> DataValidationRule.Type.TEXT }
                            installRule(type)
                        }
                    }
                    .setNegativeButton("Cancel", null).showProfessional()
            }
            .showProfessional()
    }

    private fun dataCleaningMenu() {
        val rangeInput = EditText(this).apply { hint = "Range e.g. A1:D50"; setSingleLine(true); setText(selectedRangeLabel ?: selected) }
        val choices = arrayOf("Trim spaces", "Remove duplicate rows", "Clear blank rows")
        AlertDialog.Builder(this).setTitle("Data Cleaning").setView(rangeInput).setItems(choices) { _, which ->
            val cells = parseCellRange(rangeInput.text.toString())
            if (cells.isEmpty()) { status.text = "Enter a valid range"; return@setItems }
            val rows = cells.mapNotNull { Regex("[0-9]+").find(it)?.value?.toIntOrNull() }.distinct().sorted()
            val columns = cells.mapNotNull { Regex("^[A-Z]+").find(it)?.value }.distinct().sortedBy { columnIndex(it) }
            when (which) {
                0 -> {
                    val plannedWrites = cells.mapNotNull { a -> val old = data[a].orEmpty(); if (old != old.trim()) a to old.trim() else null }.toMap()
                    val validationError = validateCellWrites(plannedWrites)
                    if (validationError != null) { status.text = "Trim rejected • $validationError"; Toast.makeText(this, status.text, Toast.LENGTH_LONG).show(); return@setItems }
                    if (plannedWrites.isNotEmpty()) { undoHistory.getOrPut(sheetName) { mutableListOf() }.add(data.toMap()); redoHistory.getOrPut(sheetName) { mutableListOf() }.clear() }
                    plannedWrites.forEach { (a, v) -> data[a] = v }
                    workbookRevision.incrementAndGet(); render(); status.text = "Trimmed " + plannedWrites.size + " cell(s)" }
                1 -> {
                    if (rows.size < 2) { status.text = "Select a header and data rows"; return@setItems }
                    val seen = mutableSetOf<String>(); var removed = 0
                    rows.drop(1).forEach { row -> val key = columns.joinToString("\u001F") { col -> data[col + row].orEmpty().trim().lowercase(Locale.ROOT) }; if (key.isNotBlank() && !seen.add(key)) { columns.forEach { data.remove(it + row) }; removed++ } }
                    workbookRevision.incrementAndGet(); render(); status.text = "Removed " + removed + " duplicate row(s)"
                }
                else -> { var removed = 0; rows.drop(1).forEach { row -> val rowCells = columns.map { it + row }; if (rowCells.all { data[it].orEmpty().isBlank() }) { rowCells.forEach { data.remove(it) }; removed++ } }; workbookRevision.incrementAndGet(); render(); status.text = "Cleared " + removed + " blank row(s)" }
            }
        }.setNegativeButton("Cancel", null).showProfessional()
    }

    private fun clearAdvancedFilters() {
        filterColumn = null
        filterText = null
        filterCriteria.clear()
        filterFillColor = null
        for (i in 0 until grid.childCount) {
            val rowView = grid.getChildAt(i) as? LinearLayout ?: continue
            rowView.visibility = android.view.View.VISIBLE
        }
        refreshFilterVisibility()
        status.text = "Advanced filters cleared"
    }

    private fun filterByCellColour() {
        val fill = sheetStyles[selected]?.fillColor ?: run { status.text = "Select a filled cell first"; return }
        filterFillColor = fill
        refreshFilterVisibility()
    }

    private fun formulaDependenciesMenu() {
        val formulaText = data[selected].orEmpty()
        if (!formulaText.trimStart().startsWith("=")) {
            status.text = "Select a cell containing a formula first"
            Toast.makeText(this, "Select a formula cell first", Toast.LENGTH_SHORT).show()
            return
        }
        val snapshot = sheets.mapValues { (_, cells) -> cells.toMap() }
        val dependencies = formulaDependencies(sheetName, formulaText, snapshot)
        val lines = dependencies.sorted().map { reference ->
            val split = reference.indexOf('!')
            val targetSheet = if (split >= 0) reference.substring(0, split) else sheetName
            val address = if (split >= 0) reference.substring(split + 1) else reference
            "$reference  =  ${snapshot[targetSheet]?.get(address).orEmpty()}"
        }
        AlertDialog.Builder(this)
            .setTitle("Formula dependencies • $sheetName!$selected")
            .setMessage(if (lines.isEmpty()) "No direct cell references were found in this formula." else lines.joinToString("\\n"))
            .setPositiveButton("OK", null)
            .showProfessional()
        status.text = "Formula dependencies: ${dependencies.size} cell(s)"
    }

    private fun pivotSummaryMenu(dashboard: Boolean) {
        val rangeInput = EditText(this).apply { hint = "Data range e.g. A1:D100"; setSingleLine(true); setText(selectedRangeLabel ?: selected) }
        AlertDialog.Builder(this).setTitle(if (dashboard) "Dashboard Builder" else "Pivot Summary").setView(rangeInput)
            .setMessage("Groups the first column and counts its values, then creates a new summary sheet.")
            .setNegativeButton("Cancel", null).setPositiveButton("Create") { _, _ ->
                val cells = parseCellRange(rangeInput.text.toString())
                if (cells.isEmpty()) { status.text = "Enter a valid data range"; return@setPositiveButton }
                val rows = cells.mapNotNull { Regex("[0-9]+").find(it)?.value?.toIntOrNull() }.distinct().sorted()
                val columns = cells.mapNotNull { Regex("^[A-Z]+").find(it)?.value }.distinct().sortedBy { columnIndex(it) }
                if (rows.size < 2 || columns.isEmpty()) { status.text = "Range needs a header and data rows"; return@setPositiveButton }
                val first = columns.first(); val title = data[first + rows.first()].orEmpty().ifBlank { "Category" }
                val counts = linkedMapOf<String, Int>()
                rows.drop(1).forEach { row -> val value = data[first + row].orEmpty().ifBlank { "(Blank)" }; counts[value] = (counts[value] ?: 0) + 1 }
                addSheet()
                data["A1"] = (if (dashboard) "Dashboard • " else "Pivot Summary • ") + title
                data["A2"] = "Category"; data["B2"] = "Count"
                counts.entries.sortedByDescending { it.value }.forEachIndexed { index, entry -> data["A" + (index + 3)] = entry.key; data["B" + (index + 3)] = entry.value.toString() }
                styleFor("A1").apply { bold = true; fillColor = 0xFF155E3B.toInt(); textColor = Color.WHITE }
                listOf("A2", "B2").forEach { a -> styleFor(a).apply { bold = true; fillColor = 0xFF1B7652.toInt(); textColor = Color.WHITE; border = true } }
                workbookRevision.incrementAndGet(); render(); status.text = (if (dashboard) "Dashboard" else "Pivot summary") + " created on " + sheetName
            }.showProfessional()
    }
    private fun filterMenu() {
        val selectedColumn = Regex("^([A-Z]+)[0-9]+$").matchEntire(selected)
            ?.groupValues?.get(1)?.uppercase(Locale.ROOT) ?: "A"
        val columnInput = EditText(this).apply {
            hint = "Column letter (A, D, AA, AB...)"
            setSingleLine(true); setText(selectedColumn)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        }
        val queryInput = EditText(this).apply {
            hint = "Contains text (blank removes this column filter)"
            setSingleLine(true)
            setText(filterCriteria[columnInput.text.toString().uppercase(Locale.ROOT)] ?: filterText.orEmpty())
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(4))
            addView(TextView(this@MainActivity).apply {
                text = "Add or update a filter for any column. Existing filters on other columns remain active."
                textSize = 13f
            })
            addView(columnInput, LinearLayout.LayoutParams(-1, -2))
            addView(queryInput, LinearLayout.LayoutParams(-1, -2))
        }
        AlertDialog.Builder(this).setTitle("Filter rows")
            .setView(panel)
            .setPositiveButton("Apply") { _, _ ->
                val rawCol = columnInput.text.toString().trim().uppercase(Locale.ROOT)
                val q = queryInput.text.toString().trim()
                if (!Regex("^[A-Z]{1,3}$").matches(rawCol) || columnIndex(rawCol) !in 0 until colLimit) {
                    status.text = "Invalid column. Available: A to ${colNameFromIndex(colLimit - 1)}."
                    return@setPositiveButton
                }
                val col = colNameFromIndex(columnIndex(rawCol))
                if (q.isEmpty()) filterCriteria.remove(col) else filterCriteria[col] = q
                filterColumn = filterCriteria.keys.lastOrNull()
                filterText = filterColumn?.let { filterCriteria[it] }
                refreshFilterVisibility()
            }
            .setNeutralButton("Clear this column") { _, _ ->
                val rawCol = columnInput.text.toString().trim().uppercase(Locale.ROOT)
                if (Regex("^[A-Z]{1,3}$").matches(rawCol)) filterCriteria.remove(colNameFromIndex(columnIndex(rawCol)))
                filterColumn = filterCriteria.keys.lastOrNull()
                filterText = filterColumn?.let { filterCriteria[it] }
                refreshFilterVisibility()
            }
            .setNegativeButton("Cancel", null)
            .showProfessional()
    }

    private fun sortColumn(descending: Boolean = false) {
        val col = selected.takeWhile { it.isLetter() }
        val sortColumnIndex = columnIndex(col)
        val headerRow = tableHeaderRow ?: 1
        val jobId = sortJobId.incrementAndGet()
        // A sort changes row-to-value mapping; any in-flight filter snapshot must be discarded.
        filterJobId.incrementAndGet()
        val capturedSheet = sheetName
        val capturedRowCount = rowCount
        val capturedRevision = workbookRevision.get()
        // Snapshot values and styles together on main. A row containing only formatting
        // is still a real row for sort/cleanup purposes and must not leave stale styles behind.
        val allRowsSnapshot = (headerRow + 1..capturedRowCount).map { row ->
            row to (0 until colLimit).map { c -> data["${colName(c)}$row"].orEmpty() }
        }
        val styleSnapshot = allRowsSnapshot.associate { (oldRow, _) ->
            oldRow to (0 until colLimit).mapNotNull { c ->
                sheetStyles["${colName(c)}$oldRow"]?.let { c to it.copy() }
            }.toMap()
        }
        val rowSnapshot = allRowsSnapshot.filter { (row, values) ->
            values.any { it.isNotEmpty() } || styleSnapshot[row].orEmpty().isNotEmpty()
        }
        status.text = "Sorting rows in background…"
        try {
            backgroundExecutor.execute {
                try {
                    val rowComparator = compareBy<Pair<Int, List<String>>> { it.second.all { value -> value.isEmpty() } }
                        .thenBy {
                            val value = it.second.getOrNull(sortColumnIndex).orEmpty()
                            value.toDoubleOrNull()?.let { number -> String.format(Locale.US, "%030.8f", number) }
                                ?: value.lowercase(Locale.US)
                        }
                    val sorted = if (descending) rowSnapshot.sortedWith(rowComparator).let { ordered ->
                        val populated = ordered.filterNot { pair -> pair.second.all { it.isEmpty() } }.reversed()
                        val blanks = ordered.filter { pair -> pair.second.all { it.isEmpty() } }
                        populated + blanks
                    } else rowSnapshot.sortedWith(rowComparator)
                    mainHandler.post {
                        if (isFinishing || isDestroyed || jobId != sortJobId.get() ||
                            sheetName != capturedSheet || rowCount != capturedRowCount ||
                            workbookRevision.get() != capturedRevision ||
                            (tableHeaderRow ?: 1) != headerRow) {
                            if (!isFinishing && !isDestroyed && jobId == sortJobId.get() && sheetName == capturedSheet) {
                                status.text = "Sort cancelled: workbook changed. Please retry."
                            }
                            return@post
                        }

                        // Optimistic concurrency check: if any source row changed while sorting,
                        // discard the result instead of overwriting newer edits/styles.
                        val valuesStillMatch = allRowsSnapshot.all { (row, values) ->
                            values.indices.all { c -> data["${colName(c)}$row"].orEmpty() == values[c] }
                        }
                        val stylesStillMatch = styleSnapshot.all { (row, snapshot) ->
                            (0 until colLimit).all { c -> sheetStyles["${colName(c)}$row"] == snapshot[c] }
                        }
                        if (!valuesStillMatch || !stylesStillMatch) {
                            status.text = "Sort cancelled: cells changed during sorting. Please retry."
                            return@post
                        }

                        // Sorting changes row-to-value mapping. Invalidate filter jobs that may
                        // have started while this sort was being calculated, before committing.
                        filterJobId.incrementAndGet()
                        // Commit as one main-thread operation only after every stale-result guard passes.
                        // Clear the entire sortable region, not just non-empty rows. This
                        // removes stale formatting from blank rows and prevents ghost styles.
                        for (oldRow in (headerRow + 1)..capturedRowCount) {
                            for (c in 0 until colLimit) {
                                val address = "${colName(c)}$oldRow"
                                data.remove(address)
                                sheetStyles.remove(address)
                            }
                        }
                        sorted.forEachIndexed { index, pair ->
                            val newRow = headerRow + 1 + index
                            pair.second.forEachIndexed { c, value ->
                                if (value.isNotEmpty()) data["${colName(c)}$newRow"] = value
                            }
                            styleSnapshot[pair.first].orEmpty().forEach { (c, style) ->
                                sheetStyles["${colName(c)}$newRow"] = style.copy()
                            }
                        }
                        formulaDisplayCache.clear()
                        render()
                        status.text = "Sorted complete rows by $col; related row data kept together"
                    }
                } catch (error: Exception) {
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed && jobId == sortJobId.get() && sheetName == capturedSheet) {
                            status.text = "Sort failed safely: ${error.message ?: "please retry"}"
                        }
                    }
                }
            }
        } catch (_: RejectedExecutionException) {
            if (!isFinishing && !isDestroyed) status.text = "Sort cancelled; please retry"
        }
    }

    override fun onDestroy() {
        // Invalidate pending UI callbacks and stop background work when this Activity is gone.
        inlineEditGeneration++
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            backInvokedCallback?.let { callback ->
                onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
            }
        }
        backInvokedCallback = null
        filterJobId.incrementAndGet()
        sortJobId.incrementAndGet()
        formulaRecalcJobId.incrementAndGet()
        backgroundExecutor.shutdownNow()
        super.onDestroy()
    }
    /**
     * Grid rendering must not evaluate formulas synchronously on Android's UI thread.
     * Formula values are populated by scheduleFormulaRecalculation(); until then a
     * lightweight placeholder is shown. Literal values remain immediately visible.
     */
    private fun displayForGrid(address: String): String {
        val raw = data[address]
        if (raw.isNullOrEmpty()) {
            formulaSpillCache["$sheetName!$address"]?.let { return it }
        }
        if (raw == null) return ""
        val st = sheetStyles[address]
        if (!raw.trimStart().startsWith("=")) {
            val number = raw.toDoubleOrNull()
            return if (number != null && st != null) formatNumber(number, st.numberFormat, raw) else raw
        }
        val cacheKey = "$sheetName|$address|$raw|${st?.numberFormat ?: "General"}"
        return formulaDisplayCache[cacheKey] ?: "…"
    }

    private fun display(address:String):String {
        val raw = data[address] ?: return ""
        val st = sheetStyles[address]
        if (!raw.startsWith("=")) {
            val number = raw.toDoubleOrNull()
            return if (number != null && st != null) formatNumber(number, st.numberFormat, raw) else raw
        }
        val cacheKey = "$sheetName|$address|$raw|${st?.numberFormat ?: "General"}"
        // Formula cells are evaluated only by HyperFormula's isolated runtime.
        // HyperFormula is the only formula calculation engine; never evaluate formulas on the UI thread.
        return formulaDisplayCache[cacheKey] ?: "…"
    }
    private fun formatNumber(value: Double, format: String, fallback: String): String = when (format) {
        "Number (2 decimals)" -> String.format(Locale.US, "%.2f", value)
        "Percentage" -> String.format(Locale.US, "%.2f%%", value * 100.0)
        "Currency" -> String.format(Locale.US, "$%.2f", value)
        "Date (text display)" -> runCatching {
            LocalDate.of(1899, 12, 30).plusDays(kotlin.math.floor(value).toLong()).toString()
        }.getOrDefault(fallback)
        else -> if (value % 1.0 == 0.0) value.toLong().toString() else String.format(Locale.US, "%.4f", value)
    }

    private fun colName(index:Int):String {
        var n=index+1; var out=""
        while(n>0) { val r=(n-1)%26; out=('A'.code+r).toChar()+out; n=(n-1)/26 }
        return out
    }
    private fun dp(n:Int)=(n*resources.displayMetrics.density).toInt()

    /** Reset the three synchronized worksheet strips after loading a new workbook.
     * The selected address is reset to A1, so retaining an old horizontal offset can
     * show Q:Z while the name box says A1/C1 and looks like phantom extra columns.
     */
    private fun resetWorksheetHorizontalScroll() {
        if (!::headerHorizontal.isInitialized || !::frozenRowHorizontal.isInitialized || !::bodyHorizontal.isInitialized) return
        headerHorizontal.post {
            headerHorizontal.scrollTo(0, 0)
            frozenRowHorizontal.scrollTo(0, 0)
            bodyHorizontal.scrollTo(0, 0)
        }
    }

    private fun openMenu() {
        AlertDialog.Builder(this).setTitle("Open workbook")
            .setItems(arrayOf("Excel workbook (.xlsx)", "CSV file (.csv)")) { _, which ->
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    // CSV providers may label files as text/csv, application/csv or octet-stream.
                    type = if (which == 0) "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" else "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, if (which == 0) arrayOf("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet", "application/octet-stream", "application/zip") else arrayOf("text/csv", "text/comma-separated-values", "application/csv", "text/plain", "application/octet-stream"))
                }
                startActivityForResult(i, if (which == 0) 14 else 12)
            }.setNegativeButton("Cancel", null).showProfessional()
    }
    private fun saveMenu() {
        AlertDialog.Builder(this).setTitle("Save workbook")
            .setItems(arrayOf("Excel workbook (.xlsx)", "CSV file (.csv)")) { _, which ->
                val xlsx = which == 0
                if (!xlsx) pendingCsv = buildCsvContent()
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = if (xlsx) "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet" else "text/csv"
                    putExtra(Intent.EXTRA_TITLE, if (xlsx) "NiceExcel.xlsx" else "$sheetName.csv")
                }
                startActivityForResult(i, if (xlsx) 13 else 11)
            }.setNegativeButton("Cancel", null).showProfessional()
    }
    /**
     * Save a stable workbook snapshot off the UI thread. The OOXML writer preserves
     * formula expressions; calculated display values are maintained by the native formula evaluator.
     */
    private fun saveXlsxWithCalc(uri: android.net.Uri) {
        val sheetSnapshot = sheets.mapValues { (_, cells) -> cells.toMap() }
        val styleSnapshot = styles.mapValues { (_, cellStyles) ->
            cellStyles.mapValues { (_, style) -> style.copy() }
        }
        val mergeSnapshot = mergedRangesBySheet.mapValues { (_, ranges) -> ranges.toList() }
        val metadataSnapshot = workbookMetadataForSave()

        try {
            backgroundExecutor.execute {
                val sourceFile = java.io.File.createTempFile("niceexcel-save-", ".xlsx", cacheDir)
                try {
                    java.io.FileOutputStream(sourceFile).use { output ->
                        XlsxCodec.write(output, sheetSnapshot, styleSnapshot, metadataSnapshot, mergeSnapshot)
                    }
                    val destination = contentResolver.openOutputStream(uri)
                        ?: error("Could not open the selected save destination")
                    destination.use { output ->
                        sourceFile.inputStream().use { input -> input.copyTo(output) }
                    }
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            status.text = "Excel workbook saved • formulas preserved"
                        }
                    }
                } catch (error: Exception) {
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) {
                            status.text = "Save failed: ${error.message ?: "unknown error"}"
                        }
                    }
                } finally {
                    sourceFile.delete()
                }
            }
        } catch (error: RejectedExecutionException) {
            status.text = "Save unavailable: background worker is closing"
        }
    }

    private fun buildCsvContent(): String {
        // Snapshot the active worksheet before the Android save picker opens.
        return (1..rowCount).joinToString("\r\n") { r ->
            (0 until colLimit).joinToString(",") { col ->
                val raw = data["${colName(col)}$r"].orEmpty()
                val escaped = raw.replace("\"", "\"\"")
                if (raw.contains(",") || raw.contains("\"") || raw.contains("\n") || raw.contains("\r")) "\"$escaped\"" else escaped
            }
        }
    }

    private fun saveCsv() {
        pendingCsv = buildCsvContent()
        val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/csv"
            putExtra(Intent.EXTRA_TITLE, "${sheetName}.csv")
        }
        startActivityForResult(i, 11)
    }
    private fun savePdf() {
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "application/pdf"
            putExtra(Intent.EXTRA_TITLE, "NiceExcel.pdf")
        }
        startActivityForResult(intent, 15)
    }

    /** Export every worksheet as paginated A4 landscape PDF using Android PdfDocument. */
    private fun savePdfToUri(uri: android.net.Uri) {
        val sheetSnapshot = sheets.mapValues { (_, cells) -> cells.toMap() }
        val styleSnapshot = styles.mapValues { (_, cellStyles) -> cellStyles.mapValues { (_, style) -> style.copy() } }
        status.text = "Preparing PDF…"
        try {
            backgroundExecutor.execute {
                try {
                    val formulas = sheetSnapshot.flatMap { (name, cells) ->
                        cells.filterValues { it.trimStart().startsWith("=") }
                            .map { (address, raw) -> Triple(name, address, raw) }
                    }
                    val formulaResults = HyperFormulaServiceClient.recalculateSnapshot(this@MainActivity, sheetSnapshot, formulas)
                    val displaySheets = sheetSnapshot.mapValues { (name, cells) ->
                        cells.toMutableMap().apply {
                            cells.forEach { (address, raw) ->
                                val calculated = if (raw.trimStart().startsWith("=")) {
                                    formulaResults.formulaResults["$name!$address"] ?: raw
                                } else raw
                                val numberFormat = styleSnapshot[name]?.get(address)?.numberFormat ?: "General"
                                val numericValue = calculated.toDoubleOrNull()
                                this[address] = if (numericValue != null && numberFormat != "General") {
                                    formatNumber(numericValue, numberFormat, calculated)
                                } else calculated
                            }
                        }
                    }
                    val destination = contentResolver.openOutputStream(uri)
                        ?: error("Could not open the selected PDF save destination")
                    destination.use { output -> NativePdfExporter.write(output, displaySheets, styleSnapshot) }
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) status.text = "PDF exported • ${displaySheets.size} worksheet(s)"
                    }
                } catch (error: Exception) {
                    mainHandler.post {
                        if (!isFinishing && !isDestroyed) status.text = "PDF export failed: ${error.message ?: "unknown error"}"
                    }
                }
            }
        } catch (error: RejectedExecutionException) {
            status.text = "PDF export unavailable: background worker is closing"
        }
    }

    @Deprecated("Deprecated")
    override fun onActivityResult(requestCode:Int,resultCode:Int,intent:Intent?) {
        super.onActivityResult(requestCode,resultCode,intent)
        if(resultCode!=RESULT_OK||intent?.data==null) return
        try {
            if(requestCode==11) {
                val destination = contentResolver.openOutputStream(intent.data!!, "wt")
                    ?: error("Could not open the selected CSV save destination")
                destination.use { output ->
                    // UTF-8 BOM helps Excel display non-English text correctly.
                    output.write(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()))
                    output.write(pendingCsv.toByteArray(Charsets.UTF_8))
                    output.flush()
                }
                status.text = "CSV saved • $sheetName.csv"
            } else if(requestCode==13) {
                saveXlsxWithCalc(intent.data!!)
            } else if(requestCode==15) {
                savePdfToUri(intent.data!!)
            } else if(requestCode==12) {
                val csvText = contentResolver.openInputStream(intent.data!!)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    ?: error("Could not read the selected CSV file")
                // CSV is a separate document, not another sheet inside the previously open
                // Excel workbook. Replace the old workbook state so stale Excel tabs/data
                // cannot remain visible after importing a CSV.
                val parsedRows = parseCsvDocument(csvText.removePrefix("\uFEFF"))
                val displayName = contentResolver.query(intent.data!!, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && cursor.moveToFirst()) cursor.getString(nameIndex) else null
                } ?: "Imported.csv"
                val importedSheetName = displayName.substringBeforeLast('.', displayName)
                    .ifBlank { "Imported" }.take(31)
                sheets.clear()
                styles.clear()
                dataValidationRulesBySheet.clear()
                reportingMetadata = null
                mergedRangesBySheet.clear()
                undoHistory.clear()
                redoHistory.clear()
                formulaDisplayCache.clear()
                clearFormulaSpillCache()
                columnWidthsBySheet.clear()
                wrappedRowsBySheet.clear()
                sheetName = importedSheetName
                selected = "A1"
                val importedCells = mutableMapOf<String, String>()
                parsedRows.take(10000).forEachIndexed { r, values ->
                    values.take(colLimit).forEachIndexed { c, value ->
                        if (value.isNotEmpty()) importedCells["${colName(c)}${r + 1}"] = value
                    }
                }
                sheets[sheetName] = importedCells
                styles[sheetName] = mutableMapOf()
                rowCount = max(50, parsedRows.size.coerceAtMost(10000))
                cachedExplicitLineCountsByRow = null
                selectedRangeCells = emptyList()
                selectedRangeLabel = null
                filterColumn = null
                filterText = null
                filterCriteria.clear()
                tableHeaderRow = null
                render()
                cellName.text = selected
                formula.setText(data[selected].orEmpty())
                resetWorksheetHorizontalScroll()
                status.text = "CSV opened • $displayName"
            } else if(requestCode==14) {
                val loaded = contentResolver.openInputStream(intent.data!!)?.use { XlsxCodec.read(it) } ?: error("Could not open workbook")
                sheets.clear(); sheets.putAll(loaded.sheets)
                styles.clear(); styles.putAll(loaded.styles)
                mergedRangesBySheet.clear()
                loaded.mergedRanges.forEach { (name, ranges) -> mergedRangesBySheet[name] = ranges.toMutableList() }
                formulaDisplayCache.clear()
                restoreWorkbookMetadata(loaded.reportingMetadata)
                val lastCellRow = sheets.values.flatMap { it.keys }.mapNotNull { Regex("[A-Z]+([0-9]+)").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull() ?: 50
                val lastMergeRow = mergedRangesBySheet.values.flatten().flatMap { it.split(":") }.mapNotNull { Regex("[A-Z]+([0-9]+)").matchEntire(it)?.groupValues?.get(1)?.toIntOrNull() }.maxOrNull() ?: 50
                rowCount = max(50, max(lastCellRow, lastMergeRow))
                loaded.sheets.keys.forEach { styles.getOrPut(it) { mutableMapOf() } }
                if (sheets.isEmpty()) { sheets["Sheet1"] = mutableMapOf(); styles["Sheet1"] = mutableMapOf() }
                sheetName = sheets.keys.first(); selected = "A1"; render(); cellName.text=selected; formula.setText(data[selected].orEmpty()); resetWorksheetHorizontalScroll()
                status.text="Excel workbook opened • ${sheets.size} sheet(s)"
            }
        } catch(e:Exception) { status.text="File error: ${e.message ?: "unknown"}" }
    }
    /** Parse a complete CSV document, including quoted commas and embedded newlines. */
    private fun parseCsvDocument(source: String): List<List<String>> {
        val rows = mutableListOf<List<String>>()
        var row = mutableListOf<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < source.length) {
            val ch = source[i]
            when {
                ch == '"' && quoted && i + 1 < source.length && source[i + 1] == '"' -> {
                    cell.append('"'); i++
                }
                ch == '"' -> quoted = !quoted
                (ch == ',' || ch == '\n' || ch == '\r') && !quoted -> {
                    row.add(cell.toString()); cell.setLength(0)
                    if (ch == ',') {
                        // Continue the current row.
                    } else {
                        if (ch == '\r' && i + 1 < source.length && source[i + 1] == '\n') i++
                        rows.add(row); row = mutableListOf()
                    }
                }
                else -> cell.append(ch)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty() || source.isEmpty() || (!source.endsWith("\\n") && !source.endsWith("\\r"))) {
            row.add(cell.toString())
            rows.add(row)
        }
        return rows
    }

    private fun parseCsv(line:String):List<String> {
        val out=mutableListOf<String>(); val cur=StringBuilder(); var quoted=false; var i=0
        while(i<line.length) {
            val ch=line[i]
            if(ch=='"') { if(quoted&&i+1<line.length&&line[i+1]=='"') { cur.append('"'); i++ } else quoted=!quoted }
            else if(ch==','&&!quoted) { out.add(cur.toString()); cur.setLength(0) } else cur.append(ch)
            i++
        }
        out.add(cur.toString()); return out
    }
}
