#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"

exec python3 - "$REPO_ROOT" <<'PY'
import os
import re
import sys
from pathlib import Path

repo_root = Path(sys.argv[1]).resolve()
errors: list[str] = []

MAX_AGENTS_BYTES = 6000
AGENTS_FILES = [
    "AGENTS.md",
    "core-common/AGENTS.md",
    "core-eink/AGENTS.md",
    "reader/AGENTS.md",
    "reader/backends/AGENTS.md",
    "podcasts/AGENTS.md",
    "camera/AGENTS.md",
    "kompakt-utilities/AGENTS.md",
    "music/AGENTS.md",
]
README_FILES = [
    "README.md",
    "reader/README.md",
    "podcasts/README.md",
    "camera/README.md",
    "kompakt-utilities/README.md",
    "music/README.md",
]
TOKEN_CHECK_DOCS = [
    "README.md",
    "reader/README.md",
    "podcasts/README.md",
    "camera/README.md",
    "AGENTS.md",
    "core-common/AGENTS.md",
    "core-eink/AGENTS.md",
    "reader/AGENTS.md",
    "reader/backends/AGENTS.md",
    "podcasts/AGENTS.md",
    "camera/AGENTS.md",
    "kompakt-utilities/AGENTS.md",
    "kompakt-utilities/README.md",
]


def strip_fenced_code_blocks(text: str) -> str:
    out_lines: list[str] = []
    in_fence = False
    fence_marker = ""
    for line in text.splitlines():
        stripped = line.lstrip()
        if not in_fence:
            m = re.match(r"^(`{3,}|~{3,})", stripped)
            if m:
                in_fence = True
                fence_marker = m.group(1)[0]
                fence_len = len(m.group(1))
                continue
            out_lines.append(line)
        else:
            if re.match(rf"^{re.escape(fence_marker)}{{{fence_len},}}\s*$", stripped):
                in_fence = False
                fence_marker = ""
    return "\n".join(out_lines)


def parse_frontmatter(text: str) -> tuple[bool, str]:
    lines = text.splitlines()
    if not lines or lines[0].strip() != "---":
        return False, ""
    for idx in range(1, len(lines)):
        if lines[idx].strip() == "---":
            return True, "\n".join(lines[1:idx])
    return False, ""


# 1. Byte & Frontmatter Rules for AGENTS.md
for rel in AGENTS_FILES:
    path = repo_root / rel
    if not path.is_file():
        errors.append(f"[missing-agents] Missing required file: {rel}")
        continue
    raw = path.read_bytes()
    size = len(raw)
    if size > MAX_AGENTS_BYTES:
        errors.append(f"[agents-size] {rel} is {size} bytes (limit: {MAX_AGENTS_BYTES} bytes)")
    text = raw.decode("utf-8", errors="replace")
    if text.lstrip("\ufeff").startswith("---"):
        errors.append(f"[agents-frontmatter] {rel} must not start with YAML '---' frontmatter")

# 2. Frontmatter Rules for .agents/skills/*/SKILL.md
skill_files = sorted((repo_root / ".agents" / "skills").glob("*/SKILL.md"))
for skill_path in skill_files:
    rel = skill_path.relative_to(repo_root)
    text = skill_path.read_text(encoding="utf-8", errors="replace")
    has_fm, fm_body = parse_frontmatter(text)
    if not has_fm:
        errors.append(f"[skill-frontmatter] {rel} is missing valid '---' YAML frontmatter")
        continue
    if not re.search(r"(?m)^name:\s*\S+", fm_body):
        errors.append(f"[skill-frontmatter] {rel} frontmatter is missing 'name:'")
    if not re.search(r"(?m)^description:\s*\S+", fm_body):
        errors.append(f"[skill-frontmatter] {rel} frontmatter is missing 'description:'")

# 3. Domain-Directory Parity (core-common, core-eink, reader, reader/backends, podcasts, and camera)
module_dir_targets = [
    ("core-common/AGENTS.md", repo_root / "core-common" / "src" / "main" / "kotlin", "com/epod/common"),
    ("core-eink/AGENTS.md", repo_root / "core-eink" / "src" / "main" / "kotlin", "com/epod/eink"),
    ("reader/AGENTS.md", repo_root / "reader" / "app" / "src" / "main" / "kotlin", "com/epod/reader"),
    ("reader/backends/AGENTS.md", repo_root / "reader" / "backends" / "src" / "main" / "kotlin", "com/epod/reader/backends"),
    ("podcasts/AGENTS.md", repo_root / "podcasts" / "app" / "src" / "main" / "kotlin", "com/epod/podcasts"),
    ("camera/AGENTS.md", repo_root / "camera" / "app" / "src" / "main" / "kotlin", "com/epod/camera"),
]


def has_domain_dir_token(text: str, rel_dir: str, base_pkg_slash: str) -> bool:
    base_pkg_dot = base_pkg_slash.replace("/", ".")
    if "/" in rel_dir:
        slash_pat = (
            rf"(?:(?<![A-Za-z0-9_./-])|{re.escape(base_pkg_slash)}/)"
            rf"{re.escape(rel_dir)}"
            rf"(?:/(?![A-Za-z0-9_./-])|(?![A-Za-z0-9_./-]))"
        )
        if re.search(slash_pat, text):
            return True
        dot_form = rel_dir.replace("/", ".")
        dot_pat = (
            rf"(?:(?<![A-Za-z0-9_./-])|{re.escape(base_pkg_dot)}\.)"
            rf"{re.escape(dot_form)}"
            rf"(?![A-Za-z0-9_./-])"
        )
        return re.search(dot_pat, text) is not None

    # Single-segment package directory (e.g. `data/`, `api/`, `ui/`): require explicit path/code/package form
    # so ordinary prose words ("data", "camera", "model") do not mask missing directory entries.
    single_patterns = [
        rf"(?:(?<![A-Za-z0-9_./-])|{re.escape(base_pkg_slash)}/){re.escape(rel_dir)}/(?![A-Za-z0-9_./-])",
        rf"`{re.escape(rel_dir)}/?`",
        rf"{re.escape(base_pkg_dot)}\.{re.escape(rel_dir)}(?![A-Za-z0-9_./-])",
        rf"{re.escape(base_pkg_slash)}/{re.escape(rel_dir)}(?:/(?![A-Za-z0-9_./-])|(?![A-Za-z0-9_./-]))",
    ]
    return any(re.search(pat, text) for pat in single_patterns)


for agents_rel, kt_root, base_pkg in module_dir_targets:
    agents_path = repo_root / agents_rel
    if not agents_path.is_file():
        continue
    pkg_root = kt_root / base_pkg
    if not pkg_root.is_dir():
        continue
    agents_text = agents_path.read_text(encoding="utf-8", errors="replace")
    kt_dirs = sorted(
        {
            kt_file.parent.relative_to(pkg_root).as_posix()
            for kt_file in pkg_root.rglob("*.kt")
            if kt_file.parent != pkg_root
        }
    )
    for rel_dir in kt_dirs:
        if not has_domain_dir_token(agents_text, rel_dir, base_pkg):
            errors.append(
                f"[unmapped-dir] {pkg_root.relative_to(repo_root)}/{rel_dir} "
                f"({rel_dir} / {rel_dir.replace('/', '.')}) is not documented in {agents_rel}"
            )

# 4. Backticked <Name>.kt / <name>.sh token existence check
all_repo_files: list[Path] = []
all_basenames: set[str] = set()
for root_dir, dirnames, filenames in os.walk(repo_root):
    dirnames[:] = [
        d for d in dirnames if d not in {".git", "build", ".gradle", "node_modules", ".idea"}
    ]
    rpath = Path(root_dir)
    for fn in filenames:
        if fn.endswith((".kt", ".sh")):
            fpath = rpath / fn
            all_repo_files.append(fpath.relative_to(repo_root))
            all_basenames.add(fn)

inline_code_re = re.compile(r"`([^`\n]+)`")
file_token_re = re.compile(r"([A-Za-z0-9_./*-]+\.(?:kt|sh))\b")

for rel in TOKEN_CHECK_DOCS:
    doc_path = repo_root / rel
    if not doc_path.is_file():
        continue
    text = strip_fenced_code_blocks(doc_path.read_text(encoding="utf-8", errors="replace"))
    for code_span in inline_code_re.findall(text):
        # Skip spans containing template placeholders or wildcards
        if "<" in code_span or ">" in code_span or "*" in code_span or "{" in code_span:
            continue
        for match in file_token_re.finditer(code_span):
            token = match.group(1).lstrip("./")
            if not token or "*" in token:
                continue
            if "/" in token:
                if not (repo_root / token).is_file():
                    # Also allow suffix match (e.g. scripts/check-docs.sh or reader/scripts/...)
                    if not any(str(p).endswith(token) for p in all_repo_files):
                        errors.append(
                            f"[stale-doc-token] {rel} references `{match.group(1)}` which does not exist in repo"
                        )
            else:
                if token not in all_basenames:
                    errors.append(
                        f"[stale-doc-token] {rel} references `{match.group(1)}` which does not exist in repo"
                    )

# 5. Relative Markdown Links across README.md, AGENTS.md, and .agents/skills/*/SKILL.md
link_docs: list[Path] = []
for rel in AGENTS_FILES + README_FILES:
    p = repo_root / rel
    if p.is_file():
        link_docs.append(p)
link_docs.extend(skill_files)

rel_link_re = re.compile(r"!?\[[^\]]*\]\((\.\.?/[^)\s]+)\)")
for doc_path in link_docs:
    rel_doc = doc_path.relative_to(repo_root)
    text = strip_fenced_code_blocks(doc_path.read_text(encoding="utf-8", errors="replace"))
    for target in rel_link_re.findall(text):
        target_no_anchor = target.split("#", 1)[0]
        if not target_no_anchor:
            continue
        resolved = (doc_path.parent / target_no_anchor).resolve()
        if not resolved.exists():
            errors.append(
                f"[broken-link] {rel_doc} has broken relative link ({target}) -> {resolved}"
            )

# 6. Settings layout invariant check (zero horizontal EInkDivider in *SettingsScreen*.kt;
# EInkSettingsScaffold.kt owns the two intentional 1.dp group dividers)
def strip_kotlin_comments(src: str) -> str:
    src = re.sub(r"/\*.*?\*/", "", src, flags=re.DOTALL)
    src = re.sub(r"//[^\n]*", "", src)
    return src


for root_dir, dirnames, filenames in os.walk(repo_root):
    dirnames[:] = [
        d for d in dirnames if d not in {".git", "build", ".gradle", "node_modules", ".idea"}
    ]
    rpath = Path(root_dir)
    for fn in filenames:
        if fn.endswith(".kt") and "SettingsScreen" in fn:
            fpath = rpath / fn
            stripped = strip_kotlin_comments(fpath.read_text(encoding="utf-8", errors="replace"))
            if re.search(r"\bEInkDivider\b", stripped):
                errors.append(
                    f"[settings-divider] {fpath.relative_to(repo_root)} must not render horizontal EInkDivider (group dividers live in EInkSettingsScaffold.kt)"
                )

if errors:
    for err in errors:
        print(err, file=sys.stderr)
    sys.exit(1)

print("OK: documentation and AGENTS.md verified.")
PY
