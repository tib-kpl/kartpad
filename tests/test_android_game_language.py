"""The game language: the app picks it, the runtime answers the game's SCGetLanguage."""
import re
import unittest
import xml.etree.ElementTree as ET
from pathlib import Path

REPO = Path(__file__).resolve().parent.parent
KOTLIN = REPO / "android/app/src/main/java/dev/kartpad/android"
RES = REPO / "android/app/src/main/res"


class GameLanguageContract(unittest.TestCase):
    def test_header_maps_the_five_pal_languages_with_english_fallback(self):
        header = (REPO / "runtime/include/kartpad/system/wii_language.h").read_text(encoding="utf-8")
        for code, value in (("en", 1), ("de", 2), ("fr", 3), ("es", 4), ("it", 5)):
            self.assertIn('{"%s", %d}' % (code, value), header)
        self.assertIn("kDefaultWiiLanguage = 1", header)
        self.assertIn('"KARTPAD_LANGUAGE"', header)

    def test_app_sets_the_variable_before_the_runtime_starts(self):
        setting = (KOTLIN / "KartPadGameLanguage.kt").read_text(encoding="utf-8")
        self.assertIn('"KARTPAD_LANGUAGE"', setting)
        self.assertIn("Os.setenv(ENVIRONMENT, effective(context), true)", setting)
        for code in ("en", "de", "fr", "es", "it"):
            self.assertIn('"%s"' % code, setting)
        activity = (KOTLIN / "KartPadActivity.kt").read_text(encoding="utf-8")
        self.assertIn("KartPadGameLanguage.configureLaunch(this)", activity)
        launcher = (KOTLIN / "KartPadLaunchActivity.kt").read_text(encoding="utf-8")
        self.assertIn("KartPadGameLanguage.show(", launcher)

    def test_runtime_answers_scgetlanguage_from_the_setting(self):
        source = REPO / "vendor/runtimes/android/runtime/src/hle/sc.cpp"
        if not source.exists():
            self.skipTest("the Android runtime submodule is not checked out")
        text = source.read_text(encoding="utf-8")
        self.assertIn("PPC_NATIVE_OVERRIDE(801B1D0C, SCGetLanguage_HLE", text)
        self.assertIn("WiiLanguageFromEnvironment()", text)

    def test_game_language_texts_exist_in_english_and_french(self):
        names = {}
        for folder in ("values", "values-fr"):
            root = ET.parse(RES / folder / "strings_game_language.xml").getroot()
            names[folder] = {e.get("name") for e in root}
        self.assertEqual(names["values"], names["values-fr"])
        self.assertIn("game_language_title", names["values"])


if __name__ == "__main__":
    unittest.main()
