#!/usr/bin/env python3
"""Generate changelog text from git history for CI.

Two outputs are supported and can be combined:

  --output PATH         Write a standalone generated changelog artifact.
  --update-changelog    Replace the auto-managed Unreleased block in
                        CHANGELOG.md (between the generated-changelog markers).
  --tag TAG             Build the artifact for a tag (e.g. v1.1.4), using the
                        previous version tag as the commit range base.

The Unreleased block is deterministic for a given commit range: it has no run
id or timestamp, so repeated CI runs do not create empty changelog commits.
"""

from __future__ import annotations

import argparse
import os
import re
import subprocess
from datetime import datetime, timezone
from pathlib import Path

START = "<!-- generated-changelog:start -->"
END = "<!-- generated-changelog:end -->"
REPO = os.environ.get("GITHUB_REPOSITORY", "hafizhlf/lintas-vpn")


def version_from_gradle() -> str:
    for line in Path("gradle.properties").read_text(encoding="utf-8").splitlines():
        if line.startswith("lintasVersionName="):
            return line.split("=", 1)[1].strip()
    raise SystemExit("lintasVersionName missing from gradle.properties")


def git_output(*args: str) -> str:
    result = subprocess.run(
        ["git", *args],
        text=True,
        capture_output=True,
        check=True,
    )
    return result.stdout


def version_tags() -> list[str]:
    return [
        line.strip()
        for line in git_output(
            "tag", "--list", "v[0-9]*", "--sort=-v:refname"
        ).splitlines()
        if line.strip()
    ]


def commits_since(previous: str | None) -> list[str]:
    rev_range = f"{previous}..HEAD" if previous else "HEAD"
    raw = git_output(
        "log",
        "--no-merges",
        "--pretty=format:%h%x09%s",
        rev_range,
    )
    entries: list[str] = []
    for line in raw.splitlines():
        if "\t" not in line:
            continue
        sha, subject = line.split("\t", 1)
        subject = subject.strip()
        if not subject:
            continue
        if (
            "[skip ci]" in subject
            or subject.startswith("chore: update generated changelog")
            or re.match(r"^Release \d", subject)
        ):
            continue
        entries.append(f"- {subject} ({sha})")
    return entries


def artifact_text(tag: str | None) -> str:
    all_tags = version_tags()
    if tag:
        remaining = [candidate for candidate in all_tags if candidate != tag]
        previous = remaining[0] if remaining else None
        version = tag[1:] if tag.startswith("v") else tag
        heading = f"## {version} - {datetime.now(timezone.utc).strftime('%Y-%m-%d')}"
    else:
        previous = all_tags[0] if all_tags else None
        version = version_from_gradle()
        heading = f"## Unreleased ({version}) - {datetime.now(timezone.utc).strftime('%Y-%m-%d')}"

    entries = commits_since(previous)
    lines = ["# Generated changelog", "", heading, ""]
    if previous:
        lines.extend([f"Commits since `{previous}`:", ""])
    lines.extend(entries or ["_No unreleased changes._"])
    if previous:
        target = tag if tag else "HEAD"
        lines.extend(
            ["", f"Compare: https://github.com/{REPO}/compare/{previous}...{target}"]
        )
    return "\n".join(lines).rstrip() + "\n"


def unreleased_block() -> str:
    all_tags = version_tags()
    previous = all_tags[0] if all_tags else None
    entries = commits_since(previous)
    lines = [START, "## Unreleased", ""]
    lines.extend(entries or ["_No unreleased changes._"])
    lines.append(END)
    return "\n".join(lines)


def update_changelog(path: Path) -> bool:
    block = unreleased_block()
    text = path.read_text(encoding="utf-8")
    if START in text and END in text:
        start = text.index(START)
        end = text.index(END, start) + len(END)
        new_text = text[:start] + block + text[end:]
    else:
        heading = re.search(r"^# Changelog\r?\n", text, re.MULTILINE)
        if not heading:
            raise SystemExit("CHANGELOG.md has no '# Changelog' heading")
        prefix = text[: heading.end()]
        rest = text[heading.end() :].lstrip("\n")
        new_text = prefix + "\n" + block + "\n\n" + rest
    if new_text == text:
        return False
    path.write_text(new_text, encoding="utf-8")
    return True


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output", help="write the standalone generated changelog here")
    parser.add_argument(
        "--update-changelog",
        action="store_true",
        help="update the Unreleased block in CHANGELOG.md",
    )
    parser.add_argument("--tag", help="tag to describe (e.g. v1.1.4)")
    args = parser.parse_args()

    if not args.output and not args.update_changelog:
        parser.error("use --output and/or --update-changelog")

    if args.output:
        output = Path(args.output)
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(artifact_text(args.tag), encoding="utf-8")
        print(f"wrote {output}")

    if args.update_changelog:
        changed = update_changelog(Path("CHANGELOG.md"))
        print("updated CHANGELOG.md" if changed else "CHANGELOG.md unchanged")


if __name__ == "__main__":
    main()
