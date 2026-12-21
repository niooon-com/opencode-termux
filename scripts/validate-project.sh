#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

echo "1. Checking bash script syntax..."
for f in app/src/main/assets/bootstrap/*.sh scripts/*.sh; do
  bash -n "$f"
  echo "   OK: $f"
done

echo "2. Checking XML well-formedness..."
python3 - <<'PY'
import glob, xml.etree.ElementTree as ET
xml_files = sorted(
    glob.glob("app/src/main/AndroidManifest.xml") +
    glob.glob("app/src/main/res/**/*.xml", recursive=True)
)
if not xml_files:
    raise SystemExit("No XML files found!")
for path in xml_files:
    ET.parse(path)
    print(f"   OK: {path}")
PY

echo "3. Checking package name & security invariants..."
grep -q 'applicationId = "com.niooon.opencode"' app/build.gradle.kts
grep -q 'namespace = "com.niooon.opencode"' app/build.gradle.kts
grep -q 'android:usesCleartextTraffic="false"' app/src/main/AndroidManifest.xml
grep -q 'allowFileAccess = false' app/src/main/java/com/niooon/opencode/MainActivity.kt
grep -q 'allowContentAccess = false' app/src/main/java/com/niooon/opencode/MainActivity.kt
grep -q 'MIXED_CONTENT_NEVER_ALLOW' app/src/main/java/com/niooon/opencode/MainActivity.kt
! grep -rnE '(ghp_[A-Za-z0-9_]{20,}|github_pat_[A-Za-z0-9_]{20,}|sk-[A-Za-z0-9]{20,}|AIza[0-9A-Za-z_-]{20,})' app/ scripts/ ci-templates/
echo "   OK: package ID com.niooon.opencode & security checks passed"

echo "4. Checking Kotlin source count & brace balance..."
python3 - <<'PY'
import glob
kt_files = sorted(glob.glob("app/src/main/java/com/niooon/opencode/*.kt"))
if len(kt_files) < 7:
    raise SystemExit(f"Expected >= 7 Kotlin files, found {len(kt_files)}")
for path in kt_files:
    text = open(path, encoding="utf-8").read()
    # Quick structural check outside string literals (approximate sanity guard)
    if text.count("{") != text.count("}"):
        raise SystemExit(f"Unbalanced braces in {path}: {text.count('{')} vs {text.count('}')}")
    print(f"   OK: {path}")
PY

echo "All static validations passed."
