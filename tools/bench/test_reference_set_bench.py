"""Offline controls for the opt-in public documentation link check."""
import importlib.util
from pathlib import Path
import unittest
import tempfile
import json
from unittest.mock import patch

spec = importlib.util.spec_from_file_location("reference_set_bench", Path(__file__).with_name("reference-set-bench.py"))
bench = importlib.util.module_from_spec(spec)
spec.loader.exec_module(bench)

class Response:
    status = 200
    def __init__(self, body): self.body = body
    def __enter__(self): return self
    def __exit__(self, *args): pass
    def read(self, size): return self.body[:size]

class ReferencePageTest(unittest.TestCase):
    def check_body(self, body, url="https://telaminai.github.io/fluxtion/build/nodes/"):
        with patch.object(bench.urllib.request, "urlopen", return_value=Response(body)):
            return bench.check(url)

    def test_http_200_moved_page_is_not_documentation(self):
        ok, reason = self.check_body(b'<html><head><title>Page moved - Fluxtion</title></head><body><p>This page has moved.</p></body></html>')
        self.assertFalse(ok, "a 200 moved stub must fail the release check")

    def test_meta_refresh_is_not_a_real_page(self):
        ok, _ = self.check_body(b'<html><head><meta HTTP-EQUIV="refresh" content="0;url=/new/"></head><body>Continue</body></html>')
        self.assertFalse(ok, "browser-only redirection is not a fetched guide")

    def test_missing_anchor_fails(self):
        ok, _ = self.check_body(b'<html><h1 id="nodes">Nodes</h1><p>Read this guide</p></html>',
                                "https://telaminai.github.io/fluxtion/build/nodes/#old-anchor")
        self.assertFalse(ok, "an existing page does not make a missing section usable")

    def test_real_page_and_anchor_pass(self):
        ok, _ = self.check_body(b'<html><h1 id="nodes">Nodes</h1><p>A node moved in this example.</p></html>',
                                "https://telaminai.github.io/fluxtion/build/nodes/#nodes")
        self.assertTrue(ok)

    def test_plain_text_guide_passes(self):
        self.assertTrue(self.check_body(b'Fluxtion authoring guide\nRead the rules first.')[0])

class ShippedUrlsTest(unittest.TestCase):
    def test_all_resources_and_skills_are_checked_but_archives_and_prefixes_are_not_pages(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            for folder in ["src/main/resources", "docs/skills", "docs/handoff"]:
                (root/folder).mkdir(parents=True)
            (root/"src/main/resources/reference-set.json").write_text(json.dumps({"resources":[
                {"id":"framework-canon","url":"https://raw.githubusercontent.com/telaminai/fluxtion/main/docs/claude.txt"}]}))
            (root/"src/main/resources/guide.md").write_text("https://telaminai.github.io/fluxtion/build/nodes/#nodes")
            (root/"docs/skills/README.md").write_text("https://raw.githubusercontent.com/telaminai/fluxtion/main/docs/claude.txt\nhttps://raw.githubusercontent.com/telaminai/fluxtionauditlog-analyser/main/docs/skills")
            (root/"docs/handoff/old.md").write_text("https://telaminai.github.io/fluxtion/home/quickstart/")
            self.assertEqual([
                "https://raw.githubusercontent.com/telaminai/fluxtion/main/docs/claude.txt",
                "https://telaminai.github.io/fluxtion/build/nodes/#nodes"], bench.shipped_documentation_urls(root))

if __name__ == '__main__': unittest.main()
