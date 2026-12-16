from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
NATIVE = ROOT / "app" / "src" / "main" / "java" / "com" / "meraj" / "niceexcel" / "MainActivity.kt"


def test_native_clipboard_supports_tabular_range_paste():
    native = NATIVE.read_text(encoding="utf-8")
    assert "pasteRangeFromClipboard()" in native
    assert "ClipData" in native
    assert "split('\\n')" in native or "split(\\"\\n\\")" in native
    assert "split('\\t')" in native or "split(\\"\\t\\")" in native
