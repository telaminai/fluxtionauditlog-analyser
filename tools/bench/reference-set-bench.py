#!/usr/bin/env python3
"""D-AX1c: every URL in the agreed reference set must still resolve.

This checks the agreed reference URLs and, with --shipped, documentation URLs in all runtime resources and installable skills. Two recorded gate blind spots meet exactly here:
`mkdocs build --strict` cannot check external links, and SpecLinksResolveTest only walks docs/specs.
Without this, the cascade mechanism fails silently and every generated project keeps claiming to point
at guidance that no longer exists — which is worse than not pointing at all, because it still reads as
authoritative.

Deliberately NOT a unit test: a network fetch in `mvn test` makes the build flake on someone else's
outage. Run it before publishing a bundle, and in the preflight before an experiment round.

    tools/bench/reference-set-bench.py             # agreed entries (what bundles may ship)
    tools/bench/reference-set-bench.py --all       # also proposed and excluded, for review
    tools/bench/reference-set-bench.py --shipped   # every shipped documentation pointer, real pages and anchors
"""

import argparse
import json
import pathlib
import sys
import re
from html.parser import HTMLParser
from urllib.parse import urlsplit, unquote
import urllib.error
import urllib.request

REPO = pathlib.Path(__file__).resolve().parent.parent.parent
SET_FILE = REPO / "src" / "main" / "resources" / "reference-set.json"
TIMEOUT = 30
MAX_BODY = 2 * 1024 * 1024
AGENT = "fluxtion-auditlog-analyser reference-set-bench"


class PageFacts(HTMLParser):
    def __init__(self):
        super().__init__()
        self.ids = set()
        self.title = ""
        self.in_title = False
        self.refresh = False

    def handle_starttag(self, tag, attrs):
        attrs = dict(attrs)
        if attrs.get("id"): self.ids.add(attrs["id"])
        if tag == "a" and attrs.get("name"): self.ids.add(attrs["name"])
        if tag == "title": self.in_title = True
        if tag == "meta" and attrs.get("http-equiv", "").lower() == "refresh": self.refresh = True

    def handle_endtag(self, tag):
        if tag == "title": self.in_title = False

    def handle_data(self, data):
        if self.in_title: self.title += data


def page_problem(body, url):
    if not body.strip(): return "empty response"
    if len(body) > MAX_BODY: return "response exceeds the bounded documentation check"
    text = body.decode("utf-8", errors="replace")
    facts = PageFacts()
    facts.feed(text)
    if facts.refresh or re.search(r"\bpage\s+moved\b", facts.title, re.I):
        return "moved-page stub: point directly at the destination"
    fragment = unquote(urlsplit(url).fragment)
    if fragment and fragment not in facts.ids:
        return "missing section anchor: " + fragment
    return None


def shipped_documentation_urls(repo):
    """Every documentation URL in runtime resources and installable authoring skills.

    Archived experiments are evidence, not shipped instructions. Binary download URLs,
    action endpoints and user-supplied/example hosts are outside this documentation gate.
    """
    resources = json.loads((repo / "src/main/resources/reference-set.json").read_text())["resources"]
    hosts = {urlsplit(r["url"]).hostname for r in resources}
    framework = urlsplit(next(r["url"] for r in resources if r["id"] == "framework-canon"))
    owner = framework.path.strip("/").split("/")[0]
    hosts.add(owner + ".github.io")
    found = set()
    for root in (repo / "src/main/resources", repo / "docs/skills"):
        for path in root.rglob("*"):
            if not path.is_file(): continue
            try: text = path.read_text(encoding="utf-8")
            except UnicodeError: continue
            for url in re.findall(r'https://[^\s<>"\)\]`\\]+', text):
                url = url.rstrip(".,;")
                parsed = urlsplit(url)
                raw_host = parsed.hostname == framework.hostname
                raw_doc = raw_host and parsed.path.startswith("/" + owner + "/") and "/docs/" in parsed.path
                if parsed.hostname not in hosts or (raw_host and not raw_doc): continue
                suffix = pathlib.PurePosixPath(parsed.path.rstrip("/")).suffix.lower()
                if suffix not in {"", ".md", ".txt", ".html"}: continue
                # A raw-content directory is a URL prefix for constructing skill file URLs,
                # not a fetchable document (docs/skills/README describes it that way).
                if raw_doc and suffix not in {".md", ".txt", ".html"}: continue
                found.add(url)
    return sorted(found)


def check(url):
    """@return (ok, detail). A HEAD is not enough — some hosts answer HEAD differently from GET."""
    request = urllib.request.Request(url, method="GET", headers={"User-Agent": AGENT})
    try:
        with urllib.request.urlopen(request, timeout=TIMEOUT) as response:
            body = response.read(MAX_BODY + 1)
            if response.status != 200:
                return False, f"HTTP {response.status}"
            problem = page_problem(body, url)
            if problem: return False, problem
            return True, f"HTTP 200, {len(body)} bytes, real page"
    except urllib.error.HTTPError as e:
        return False, f"HTTP {e.code}"
    except (urllib.error.URLError, OSError) as e:
        return False, f"unreachable: {e}"


def main():
    parser = argparse.ArgumentParser(description=__doc__,
                                     formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--all", action="store_true",
                        help="check proposed and excluded entries too (they are not shippable either way)")
    parser.add_argument("--shipped", action="store_true", help="check documentation URLs in all shipped resources and skills")
    parser.add_argument("--output", type=pathlib.Path, help="write the exact URL results as JSON")
    args = parser.parse_args()

    data = json.loads(SET_FILE.read_text())
    resources = data["resources"]
    wanted = resources if args.all else [r for r in resources if r["status"] == "agreed"]

    if args.shipped:
        wanted = [{"id": str(i), "url": url, "status": "agreed"}
                  for i, url in enumerate(shipped_documentation_urls(REPO))]
    results = []
    if not wanted:
        print("no AGREED resources in the reference set.")
        print("The set is still awaiting sign-off (D-AX1c), so there is nothing a bundle may ship yet.")
        print("Re-run with --all to check the proposed entries.")
        return 0

    failures = []
    for resource in wanted:
        ok, detail = check(resource["url"])
        results.append({"url": resource["url"], "ok": ok, "detail": detail})
        print(f"{'PASS' if ok else 'FAIL'}  {resource['id']:<16} {resource['url']}  {detail}")
        if not ok and resource["status"] != "excluded":
            failures.append(resource["id"])

    if args.output:
        args.output.write_text(json.dumps(results, indent=2) + "\n")
    print()
    if failures:
        print(f"{len(failures)} of {len(wanted)} unreachable: {', '.join(failures)}")
        print("A generated project that references a dead URL reads as authoritative and teaches nothing.")
        return 1
    print(f"all {len(wanted)} resolve.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
