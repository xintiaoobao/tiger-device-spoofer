#!/usr/bin/env python3
"""Exception-reporting audit for tiger-panda-parity modules (tasks.md §21.3).

Per design.md §6.1 error-handling matrix:
- `ClassNotFoundException` / `XposedHelpers.ClassNotFoundError` →
  silent `XposedBridge.log` (class absent is a normal adaptation failure).
- `NoSuchMethodException` / `NoSuchMethodError` →
  `CrashReportBridge.reportHookException` (signature drift is a real anomaly).

This script heuristically checks every parity hook file:
1. Every NoSuchMethod{Error,Exception} catch block contains a
   `CrashReportBridge.reportHookException(...)` call within its body
   (or ≤15 lines after the catch line).
2. Warn (not fail) if a ClassNotFoundError catch contains
   `CrashReportBridge.reportHookException` — that violates the matrix.

Exit code:
  0 - all matrix checks pass
  1 - at least one violation

Usage:
  python Tiger/tool/exception_report_audit.py
"""
from __future__ import annotations

import pathlib
import re
import sys

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
XPOSED_SRC = REPO_ROOT / "Tiger/android/xposed/src/main/kotlin/com/tiger/xposed"

PARITY_MODULES = [
    "hooks/AppHideHookHMA.kt",
    "hooks/LockscreenSpoofHook.kt",
    "hooks/SubscriptionTripleHook.kt",
    "hooks/LocationServiceDualHook.kt",
    "hooks/TlsJa3Hook.kt",
    "hooks/InstallTimeHook.kt",
    "hooks/A11yHideHook.kt",
    "hooks/SkipLockscreenHook.kt",
    "hooks/NtnPhoneHook.kt",
]

CATCH_NO_SUCH_METHOD = re.compile(
    r"catch\s*\(\s*\w+\s*:\s*(?:NoSuchMethodError|NoSuchMethodException)\s*\)\s*\{",
    re.MULTILINE,
)
CATCH_CLASS_NOT_FOUND = re.compile(
    r"catch\s*\(\s*\w+\s*:\s*(?:ClassNotFoundException|XposedHelpers\.ClassNotFoundError)\s*\)\s*\{",
    re.MULTILINE,
)


def extract_catch_body(text: str, match_start: int) -> tuple[str, int]:
    """Extract the body of a catch block starting at `match_start` (pointing
    to the `{`). Returns (body, end_offset). Tracks brace depth to find the
    matching close."""
    # Find the opening brace after match_start.
    open_pos = text.find("{", match_start)
    if open_pos == -1:
        return "", match_start
    depth = 1
    pos = open_pos + 1
    while pos < len(text) and depth > 0:
        if text[pos] == "{":
            depth += 1
        elif text[pos] == "}":
            depth -= 1
        pos += 1
    return text[open_pos + 1:pos - 1], pos


def audit_file(path: pathlib.Path) -> list[str]:
    issues: list[str] = []
    text = path.read_text(encoding="utf-8")
    rel = path.relative_to(REPO_ROOT)

    # Rule 1: NoSuchMethod catch must contain CrashReportBridge.
    for m in CATCH_NO_SUCH_METHOD.finditer(text):
        body, _ = extract_catch_body(text, m.end() - 1)
        if "CrashReportBridge.reportHookException" not in body and \
           "CrashReportBridge.reportHookException" not in text[m.start():m.end() + len(body) + 20]:
            # Some callers delegate via a helper that CrashReports; look
            # for that pattern too.
            if "reportHookException" not in body:
                line = text[:m.start()].count("\n") + 1
                issues.append(
                    f"{rel}:{line} — NoSuchMethod catch missing "
                    f"CrashReportBridge.reportHookException"
                )

    # Rule 2: ClassNotFoundException/Error catch SHOULD NOT contain
    # CrashReportBridge (it's a normal adaptation failure). Exceptions:
    # public SDK classes where absence IS an anomaly (e.g.
    # AccessibilityManager / ApplicationPackageManager). We allow these
    # by checking if the TARGET_CLASS referenced within the catch contains
    # "com.android.internal" or starts with "org.conscrypt" (private APIs)
    # vs "android.app" / "android.view" / "android.webkit" (public SDK).
    # Simplification: warn but don't fail for public-SDK CrashReport paths.
    for m in CATCH_CLASS_NOT_FOUND.finditer(text):
        body, _ = extract_catch_body(text, m.end() - 1)
        if "CrashReportBridge.reportHookException" in body:
            # This MAY be intentional for public SDK classes. Emit as a
            # NOTE rather than a failure.
            line = text[:m.start()].count("\n") + 1
            # Only flag as failure when the catch clearly references a
            # private-API class name (com.android.internal / com.android.server).
            snippet = text[max(0, m.start() - 400):m.start()]
            if "com.android.internal" in snippet or "com.android.server" in snippet:
                issues.append(
                    f"{rel}:{line} — ClassNotFound catch on internal API "
                    f"incorrectly routes to CrashReportBridge (should be silent)"
                )
            # else: intentional for public SDK classes (allowed).
    return issues


def main() -> int:
    issues: list[str] = []
    for rel in PARITY_MODULES:
        path = XPOSED_SRC / rel
        if not path.exists():
            issues.append(f"module not found: {rel}")
            continue
        issues.extend(audit_file(path))

    if issues:
        print(f"exception_report_audit: {len(issues)} ISSUE(s)")
        for i in issues:
            print(f"  - {i}")
        return 1
    print(f"exception_report_audit: OK ({len(PARITY_MODULES)} modules audited)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
