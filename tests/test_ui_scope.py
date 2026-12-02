import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / ".agentic-kit" / "tools"))
from aek_evidence import has_ui_change


class UiScopeTest(unittest.TestCase):
    def test_architecture_note(self):
        self.assertFalse(has_ui_change(["docs/architecture.html"]))

    def test_ui_alongside_documentation(self):
        for path in ["app/src/main/assets/page.html", "docs/site/index.html",
                     "ui/theme.css", "src/components/Menu.js"]:
            with self.subTest(path=path):
                self.assertTrue(has_ui_change(["docs/architecture.html", path]))


if __name__ == "__main__":
    unittest.main()
