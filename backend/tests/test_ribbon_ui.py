from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
NATIVE = ROOT / "app" / "src" / "main" / "java" / "com" / "meraj" / "niceexcel" / "MainActivity.kt"
MANIFEST = ROOT / "app" / "src" / "main" / "AndroidManifest.xml"


def test_advanced_ribbon_is_native_and_has_no_web_entry():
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
    assert "HyperFormulaEngineService" not in manifest


def test_android_app_has_no_webview_or_web_runtime_components():
    tree = list((ROOT / "app" / "src" / "main").rglob("*"))
    source = "\n".join(
        item.read_text(encoding="utf-8", errors="ignore")
        for item in tree if item.is_file() and item.suffix in {".kt", ".java", ".xml", ".html"}
    )
    assert "android.webkit.WebView" not in source
    assert "WebView(" not in source
    assert "niceexcel_index.html" not in source
    assert "hyperformula_runtime.html" not in source
    assert "FlaskActivity" not in source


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


def test_native_formula_recalculation_uses_apache_poi_without_web_runtime():
    native = NATIVE.read_text(encoding="utf-8")
    assert "PoiFormulaBridge.evaluateAll(allSheetsSnapshot)" in native
    assert "HyperFormulaServiceClient" not in native
