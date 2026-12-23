"""Exercise the actual screenshot script without requiring an emulator."""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest


SCRIPT = Path(__file__).with_name("capture_comparison_screenshots.sh")


class ScreenshotGroupsTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        adb = self.root / "adb"
        adb.write_text("""#!/bin/sh
echo "$*" >> "$ADB_LOG"
case "$*" in
    "shell am instrument "*) echo "OK (1 test)" ;;
    "exec-out "*) echo "$*" ;;
esac
""")
        adb.chmod(0o755)

    def capture(self, *args):
        name = args[0] if args else "default"
        dest = self.root / name
        log = self.root / f"{name}.log"
        env = dict(os.environ, PATH=f"{self.root}:{os.environ['PATH']}", ADB_LOG=str(log))
        subprocess.run(["bash", SCRIPT, dest, *args], check=True, env=env, capture_output=True)
        files = {str(p.relative_to(dest)): p.read_bytes() for p in dest.rglob("*") if p.is_file()}
        return files, log.read_text().splitlines()

    def test_split_keeps_all_outputs_and_display_setup(self):
        full, _ = self.capture()
        layouts, layout_commands = self.capture("layouts")
        split = {}
        for group, prefixes in (("light", ("light-360dp-en/",)),
                                ("dark", ("dark-412dp-zh/",)),
                                ("large-text", ("portrait-font-200/", "landscape-font-200/"))):
            files, _ = self.capture(group)
            self.assertTrue(files)
            self.assertTrue(all(path.startswith(prefixes) for path in files))
            self.assertFalse(split.keys() & files.keys())
            split.update(files)
        self.assertEqual(layouts, split)
        motion, commands = self.capture("motion")
        self.assertFalse(layouts.keys() & motion.keys())
        self.assertEqual(full, {**layouts, **motion})
        for label in ("light-360dp-en", "dark-412dp-zh", "portrait-font-200", "landscape-font-200"):
            for name in ("home", "radio-dialog", "radio-page", "list-menu", "long-menu", "custom",
                         "dynamic", "frost", "enhance", "gaussian", "edges", "ink", "recognition", "cleanup",
                         "radio-page-end", "engine-switch", "cleanup-switch",
                         "cleanup-toggled", "backend", "diagnostics"):
                self.assertIn(f"{label}/settings/{name}.png", layouts)
        for label in ("light-360dp-en", "dark-412dp-zh"):
            with self.subTest(label=label):
                for name in ("home-selection.png", "detail-selection.png", "save-menu.png", "share-menu.png",
                             "off.png", "frame-empty.png", "frame-rotated.png", "off-options.png", "on.png", "keyboard.png", "input.png", "manual.png", "closed.png", "purpose.png", "marked.png", "test.png", "test.pdf"):
                    self.assertIn(f"{label}/id-card/s38-{name}", layouts)
                self.assertIn(f"{label}/id-card-l4/s38-no-ai-saved-l4.png", layouts)
                for route in ("settings-single", "settings-batch"):
                    for shot in ("entry", "engine", "returned"):
                        self.assertIn(f"{label}/{route}/{shot}.png", layouts)
                for name in ("s11-handwriting.png", "s13-more.png", "reuse/editor-reuse.csv",
                             "reuse/editor-reuse-nanos.txt"):
                    self.assertIn(f"{label}/{name}", layouts)
        for label in ("light-360dp-en", "dark-412dp-zh", "portrait-font-200"):
            for screen in ("s30-calibration", "s30-instructions"):
                self.assertIn(f"{label}/calibration/{screen}.png", layouts)
            for screen in ("s30-settings-entry", "s30-margins", "s30-recovered", "s30-settings-return", "s30-small-paper"):
                self.assertIn(f"{label}/calibration-margins/{screen}.png", layouts)
            for screen in ("s10-print", "s10-position", "s10-custom"):
                self.assertIn(f"{label}/print/{screen}.png", layouts)
        reuse_test = "EditorLocalAiAndTouchUpTest#editorPreviewRoundTrips"
        self.assertEqual(sum(reuse_test in cmd for cmd in layout_commands), 2)
        self.assertFalse(any(reuse_test in cmd for cmd in commands))
        self.assertIn("portrait-font-200/share/s37-share.png", layouts)
        self.assertIn("landscape-font-200/workspace/s05-workspace.png", layouts)
        for stage in ("before", "same", "far"):
            for extension in ("png", "txt"):
                self.assertIn(f"p1c2-grid-return/p1c2-{stage}.{extension}", motion)
        for stage in ("same", "nearby", "far"):
            self.assertIn(f"p1c2-grid-return/p1c2-first-{stage}.txt", motion)
        for case in range(3):
            for stage in ("before", "same", "nearby"):
                for extension in ("png", "txt"):
                    self.assertIn(f"p1c2-grid-gap/p1c2-gap-{case}-{stage}.{extension}", motion)
            for stage in ("same", "nearby"):
                self.assertIn(f"p1c2-grid-gap/p1c2-first-gap-{case}-{stage}.txt", motion)
        self.assertIn("p1c2-grid-room/p1c2-first-delayed.txt", motion)
        self.assertIn("p1c2-grid-room/p1c2-active-scroll.txt", motion)
        self.assertIn("p1c2-grid-empty/p1c2-empty-room.txt", motion)
        self.assertIn("w7-crop/w7-crop-pss.csv", motion)
        self.assertIn("w8-brush/w8-compare-brush-ready.png", motion)
        first_test = next(i for i, cmd in enumerate(commands) if cmd.startswith("shell am instrument"))
        self.assertIn("shell wm size 720x1560", commands[:first_test])
        self.assertIn("shell cmd uimode night no", commands[:first_test])
        self.assertIn("shell cmd locale set-app-locales com.kitsunescan --user 0 --locales en-US",
                      commands[:first_test])
        self.assertNotIn("shell settings put system font_scale 2.0", commands)

    def test_bad_group_fails_before_adb(self):
        with self.assertRaises(subprocess.CalledProcessError):
            self.capture("unknown")
        self.assertFalse((self.root / "unknown.log").exists())
