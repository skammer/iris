#!/usr/bin/env python3

from __future__ import annotations

import re
import subprocess
from pathlib import Path, PurePosixPath

from check_no_sqlite_history import read_batch_object, reachable_objects


PRIVATE_PATTERNS = (
    (rb"/(?:Users|home)/(?!example\b|me\b|user\b)[a-zA-Z0-9_.-]+(?:/|\b)", "private home directory"),
)
FORBIDDEN_MARKERS = (
    (b".svc.cluster.local", "private cluster hostname"),
    (b"default-secret-change-in-production", "predictable signing secret"),
    (b"admin-secret-key", "example API secret"),
    (b"jwt-secret-key", "example JWT secret"),
    (b"postgres:password", "embedded database password"),
    (b"POSTGRES_PASSWORD=password", "database password"),
    (b"GF_SECURITY_ADMIN_PASSWORD=admin", "Grafana password"),
)
EXCLUDED_PATHS = {
    PurePosixPath("scripts/check-public-tree.sh"),
    PurePosixPath("scripts/check_public_history.py"),
}


def main() -> int:
    private_commit = subprocess.check_output(
        ["git", "rev-list", "--all", "--max-count=1", "--",
         ".private/", ".claude/", ".codex/", "AGENTS.md", "TODO.md", ":(top,glob)*_TODO.md"],
        text=True,
    ).strip()
    if private_commit:
        print(f"local-only files in git history: {private_commit}")
        return 1

    object_ids, object_paths = reachable_objects()
    markers = list(FORBIDDEN_MARKERS)
    local = Path(".private/forbidden-markers")
    if local.is_file():
        markers.extend((line, "local private marker") for line in local.read_bytes().splitlines() if line)
    patterns = [(re.compile(expr), description) for expr, description in PRIVATE_PATTERNS]
    findings: set[tuple[str, str, str]] = set()
    batch = subprocess.Popen(
        ["git", "cat-file", "--batch"],
        stdin=subprocess.PIPE,
        stdout=subprocess.PIPE,
    )

    try:
        for object_id in object_ids:
            object_type, content = read_batch_object(batch, object_id)
            if object_type == "commit":
                content = content.partition(b"\n\n")[2]
                object_paths[object_id] = ["<commit message>"]
            elif object_type != "blob":
                continue

            paths = [
                path
                for path in object_paths.get(object_id, [])
                if PurePosixPath(path) not in EXCLUDED_PATHS
            ]
            if not paths:
                continue

            for pattern, description in patterns:
                if pattern.search(content):
                    findings.update((object_id, path, description) for path in paths)
            for marker, description in markers:
                if marker in content:
                    findings.update((object_id, path, description) for path in paths)
    finally:
        if batch.stdin is not None:
            batch.stdin.close()
        batch.wait()

    if batch.returncode != 0:
        raise RuntimeError(f"git cat-file failed with exit code {batch.returncode}")

    if findings:
        for object_id, path, description in sorted(findings):
            print(f"{description} in git history: {object_id} {path}")
        return 1

    print("public-release metadata history check passed")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
