from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
NATIVE = ROOT / "app" / "src" / "main" / "java" / "com" / "meraj" / "niceexcel" / "MainActivity.kt"
MANIFEST = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"
SERVICE = ROOT / "app" / "src" / "main" / "java" / "com" / "meraj" / "niceexcel" / "HyperFormulaEngineService.java"
CLIENT = ROOT / "app" / "src" / "main" / "java" / "com" / "meraj" / "niceexcel" / "HyperFormulaServiceClient.kt"
RUNTIME = ROOT / "app" / "src" / "main" / "assets" / "hyperformula_runtime.html"


def test_advanced_ribbon_is_native_and_has_no_web_excel_screen():
    native = NATIVE.read_text(encoding="utf-8")
    manifest = MANIFEST.read_text(encoding="utf-8")
    assert '"Advanced"' in native
    for label in [
        "Conditional Formatting…", "Data Validation…", "Data Cleaning…",
        "Filter by Cell Colour", "Pivot Summary…", "Dashboard Builder…",
    ]:
        assert label in native
    for handler in [
        "conditionalFormattingMenu()", "dataValidationMenu()", "dataCleaningMenu()",
        "filterByCellColour()", "pivotSummaryMenu(false)", "pivotSummaryMenu(true)",
    ]:
        assert handler in native
    assert "FlaskActivity" not in native + manifest
    assert "niceexcel_index.html" not in native + manifest


def test_hyperformula_is_offline_and_only_runs_as_hidden_calculation_runtime():
    manifest = MANIFEST.read_text(encoding="utf-8")
    service = SERVICE.read_text(encoding="utf-8")
    client = CLIENT.read_text(encoding="utf-8")
    runtime = RUNTIME.read_text(encoding="utf-8")
    assert 'android:name=".HyperFormulaEngineService"' in manifest
    assert "android:exported=\"false\"" in manifest
    assert "new WebView(getApplicationContext())" in service
    assert 'webView.loadUrl("file:///android_asset/hyperformula_runtime.html")' in service
    assert "HyperFormulaServiceClient.recalculateSnapshot" in NATIVE.read_text(encoding="utf-8")
    assert "window.HyperFormula.buildFromSheets" in runtime
    assert "niceexcel_index.html" not in service + client + runtime


def test_native_table_tools_accept_custom_ranges_and_apply_borders():
    native = NATIVE.read_text(encoding="utf-8")
    assert 'hint = "Enter range, e.g. A1:D20"' in native
    assert "applyTableRangeAction(index, cells, range)" in native
    assert "thickBorder = true" in native


def test_native_filters_support_multiple_columns():
    native = NATIVE.read_text(encoding="utf-8")
    assert "private val filterCriteria = linkedMapOf<String, String>()" in native
    assert "criteria.all { (column, query) ->" in native
    assert "filterCriteria.remove(col)" in native


def test_native_black_theme_keeps_cell_and_editor_text_readable():
    native = NATIVE.read_text(encoding="utf-8")
    assert "if (luminance < 145) Color.rgb(235,241,250) else color" in native
    assert "setTextColor(themedCellTextColor(Color.rgb(24,32,39)))" in native
    assert 'putBoolean("dark_mode", darkMode)' in native
    assert 'window.statusBarColor = if (darkMode) Color.BLACK' in native


def test_native_formula_recalculation_uses_original_hyperformula_only():
    native = NATIVE.read_text(encoding="utf-8")
    assert "HyperFormulaServiceClient.recalculateSnapshot" in native
    assert "PoiFormulaBridge.evaluateAll(allSheetsSnapshot)" not in native
    assert "HYPERFORMULA_RUNTIME_FAILURE: no alternate formula engine will be used" in native
