#!/usr/bin/env python3
"""Open-source sanitization and engineering hygiene scanner for Waker Java."""

from __future__ import annotations

import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent

SKIP_DIRS = {
    ".git",
    "target",
    "node_modules",
    "dist",
    ".waker",
    ".idea",
}

SELF_FILES = {
    "scripts/check_sanitization.py",
    "scripts/check_sanitization.sh",
}

SECRET_PATTERNS = [
    ("Anthropic API Key", re.compile(r"sk-ant-[A-Za-z0-9_-]{10,}")),
    ("OpenAI Project Key", re.compile(r"sk-proj-[A-Za-z0-9_-]{10,}")),
    ("Generic sk-* Token", re.compile(r"\bsk-[A-Za-z0-9]{24,}\b")),
    ("GitHub PAT", re.compile(r"\b(?:ghp|gho|ghu|ghs)_[A-Za-z0-9]{20,}\b")),
    ("GitHub Fine-Grained PAT", re.compile(r"\bgithub_pat_[A-Za-z0-9_]{20,}\b")),
    ("AWS Access Key", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("Slack Bot Token", re.compile(r"\bxox[baprs]-[0-9A-Za-z-]{10,}\b")),
    ("Private Key Block", re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----")),
]

PRIVATE_IP_RE = re.compile(
    r"\b(?:10\.\d{1,3}\.\d{1,3}\.\d{1,3}|"
    r"172\.(?:1[6-9]|2\d|3[01])\.\d{1,3}\.\d{1,3}|"
    r"192\.168\.\d{1,3}\.\d{1,3})\b"
)

LOCAL_PATH_RE = re.compile(r"/home/[a-zA-Z0-9._-]+/|/Users/[a-zA-Z0-9._-]+/|C:\\\\Users\\\\")

BOM_EXTENSIONS = {".java", ".xml", ".yml", ".yaml", ".sql", ".ts", ".tsx", ".js", ".css", ".html", ".json", ".md", ".sh"}


def strip_java_comments_and_strings(source: str) -> str:
    """Strip Java line/block comments and string/char literals before checking for synchronized."""
    out: list[str] = []
    i = 0
    n = len(source)
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if ch == "/" and nxt == "/":
            i += 2
            while i < n and source[i] != "\n":
                i += 1
        elif ch == "/" and nxt == "*":
            i += 2
            while i + 1 < n and not (source[i] == "*" and source[i + 1] == "/"):
                if source[i] == "\n":
                    out.append("\n")
                i += 1
            i += 2
        elif ch == '"':
            i += 1
            while i < n:
                if source[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if source[i] == '"':
                    i += 1
                    break
                i += 1
            out.append(" ")
        elif ch == "'":
            i += 1
            while i < n:
                if source[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if source[i] == "'":
                    i += 1
                    break
                i += 1
            out.append(" ")
        else:
            out.append(ch)
            i += 1
    return "".join(out)


def is_test_ssrf_fixture(rel_path: str, line: str) -> bool:
    if "/src/test/" in rel_path:
        return True
    if rel_path.endswith("UrlSafetyValidator.java") and ("10.0.0.0/8" in line or "172.16.0.0/12" in line or "192.168.0.0/16" in line):
        return True
    return False


def is_test_path_fixture(rel_path: str) -> bool:
    return "/src/test/" in rel_path


def iter_candidate_files() -> list[pathlib.Path]:
    """Return tracked and non-ignored untracked files via git, falling back to filesystem walk."""
    git_dir = ROOT / ".git"
    if git_dir.exists():
        try:
            proc = subprocess.run(
                ["git", "ls-files", "-z", "--cached", "--others", "--exclude-standard"],
                cwd=ROOT,
                check=True,
                capture_output=True,
            )
            entries = [e.decode("utf-8") for e in proc.stdout.split(b"\x00") if e]
            return sorted(ROOT / rel for rel in entries if (ROOT / rel).is_file())
        except Exception:
            pass
    return sorted(p for p in ROOT.rglob("*") if p.is_file())


def main() -> int:
    violations: list[str] = []

    for path in iter_candidate_files():
        rel = path.relative_to(ROOT).as_posix()
        parts = set(path.relative_to(ROOT).parts[:-1])
        if parts & SKIP_DIRS:
            continue
        if rel in SELF_FILES:
            continue

        # 1. Forbid committed .env files (except .env.example)
        if path.name == ".env" or (path.name.startswith(".env.") and path.name != ".env.example"):
            violations.append(f"[ENV_FILE] Forbidden dotenv file in workspace: {rel}")

        raw_bytes = path.read_bytes()

        # 2. Forbid UTF-8 BOM
        if path.suffix.lower() in BOM_EXTENSIONS and raw_bytes.startswith(b"\xef\xbb\xbf"):
            violations.append(f"[UTF8_BOM] File starts with UTF-8 BOM: {rel}")

        try:
            text = raw_bytes.decode("utf-8")
        except UnicodeDecodeError:
            continue

        # 3. Scan line-by-line for secrets, private IPs, and developer local paths
        for line_no, line in enumerate(text.splitlines(), 1):
            for label, pat in SECRET_PATTERNS:
                if pat.search(line):
                    violations.append(f"[SECRET:{label}] {rel}:{line_no}: {line.strip()[:120]}")

            if PRIVATE_IP_RE.search(line) and not is_test_ssrf_fixture(rel, line):
                violations.append(f"[PRIVATE_IP] {rel}:{line_no}: {line.strip()[:120]}")

            if LOCAL_PATH_RE.search(line) and not is_test_path_fixture(rel):
                violations.append(f"[LOCAL_PATH] {rel}:{line_no}: {line.strip()[:120]}")

        # 4. Forbid synchronized keyword in main Java sources (virtual-thread pinning hazard)
        if rel.endswith(".java") and "/src/main/" in rel:
            stripped = strip_java_comments_and_strings(text)
            for line_no, line in enumerate(stripped.splitlines(), 1):
                if re.search(r"\bsynchronized\b", line):
                    violations.append(
                        f"[VIRTUAL_THREAD_SYNCHRONIZED] {rel}:{line_no}: Replace synchronized with ReentrantLock/Semaphore"
                    )

    if violations:
        print("Sanitization and engineering hygiene check FAILED:")
        for v in violations:
            print(f"  - {v}")
        return 1

    print("Sanitization and engineering hygiene check PASSED (0 secrets, 0 private IPs, 0 local paths, 0 BOMs, 0 synchronized).")
    return 0


if __name__ == "__main__":
    sys.exit(main())
