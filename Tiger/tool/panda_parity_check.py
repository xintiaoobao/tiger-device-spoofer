#!/usr/bin/env python3
"""Tiger-Panda-Parity audit tool (tasks.md §21.1).

Scans Tiger's Xposed module for evidence that every Req 1-10 parity
module is present, properly wired into Main.handleLoadPackage, and is
following the mandatory registration conventions.

Exit code:
  0 - all checks pass
  1 - at least one required module is missing or unwired

Usage:
  python Tiger/tool/panda_parity_check.py
"""
from __future__ import annotations

import pathlib
import re
import sys

REPO_ROOT = pathlib.Path(__file__).resolve().parents[2]
XPOSED_SRC = REPO_ROOT / "Tiger/android/xposed/src/main/kotlin/com/tiger/xposed"
MAIN_KT = XPOSED_SRC / "Main.kt"

# Required parity modules and the Req numbers they satisfy.
REQUIRED_MODULES: list[tuple[str, str, str]] = [
    ("AppHideHookHMA", "Req 1", "hooks/AppHideHookHMA.kt"),
    ("LockscreenSpoofHook", "Req 2", "hooks/LockscreenSpoofHook.kt"),
    ("SubscriptionTripleHook", "Req 3", "hooks/SubscriptionTripleHook.kt"),
    ("LocationServiceDualHook", "Req 4", "hooks/LocationServiceDualHook.kt"),
    ("TlsJa3Hook", "Req 5", "hooks/TlsJa3Hook.kt"),
    ("InstallTimeHook", "Req 7", "hooks/InstallTimeHook.kt"),
    ("A11yHideHook", "Req 8", "hooks/A11yHideHook.kt"),
    ("SkipLockscreenHook", "Req 9", "hooks/SkipLockscreenHook.kt"),
    ("NtnPhoneHook", "Req 10", "hooks/NtnPhoneHook.kt"),
]


def check_module_files() -> list[str]:
    failures: list[str] = []
    for name, req, rel in REQUIRED_MODULES:
        path = XPOSED_SRC / rel
        if not path.exists():
            failures.append(f"[{req}] missing module file: {rel}")
    return failures


def check_main_wiring() -> list[str]:
    failures: list[str] = []
    if not MAIN_KT.exists():
        failures.append("Main.kt not found")
        return failures
    text = MAIN_KT.read_text(encoding="utf-8")
    for name, req, _ in REQUIRED_MODULES:
        if f"{name}.install(" not in text:
            failures.append(f"[{req}] {name}.install(...) not called from Main.kt")
    return failures


def check_scope_list() -> list[str]:
    """Req 2/3/4/8/10 need system-process scope entries."""
    failures: list[str] = []
    scope_path = XPOSED_SRC.parent.parent.parent / "assets/xposed_scope.list"
    if not scope_path.exists():
        # Fallback attempt
        scope_path = REPO_ROOT / "Tiger/android/xposed/src/main/assets/xposed_scope.list"
    if not scope_path.exists():
        failures.append(f"xposed_scope.list not found at {scope_path}")
        return failures
    scope = scope_path.read_text(encoding="utf-8").splitlines()
    required_scope = {"android", "com.android.systemui", "com.android.phone"}
    missing = required_scope - {s.strip() for s in scope}
    for m in missing:
        failures.append(f"xposed_scope.list missing entry: {m}")
    return failures


def main() -> int:
    failures: list[str] = []
    failures.extend(check_module_files())
    failures.extend(check_main_wiring())
    failures.extend(check_scope_list())

    if failures:
        print(f"panda_parity_check: {len(failures)} FAILURE(s)")
        for f in failures:
            print(f"  - {f}")
        return 1
    print(f"panda_parity_check: OK ({len(REQUIRED_MODULES)} modules present and wired)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
