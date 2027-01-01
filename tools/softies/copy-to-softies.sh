#!/usr/bin/env bash
# Copies the installer and APK in downloads/ (on main) into the softies showcase repo:
#   windows/Nearbox-Setup-<version>.exe and android/Nearbox-<version>.apk
# Older Nearbox builds in those two folders are replaced. Files of other apps are never touched.
# Run by the publish-softies job in .github/workflows/build.yml, from the repo root.
#
# Needs SOFTIES_TOKEN (a GitHub token that can write to the softies repo). Without it, the script
# prints a notice and stops. SOFTIES_URL can point at another git URL (used for local tests).
set -euo pipefail

SOFTIES_REPO="${SOFTIES_REPO:-vipinkmz1997/softies}"

if [ -z "${SOFTIES_URL:-}" ]; then
  if [ -z "${SOFTIES_TOKEN:-}" ]; then
    echo "::notice::SOFTIES_TOKEN isn't set, so the builds weren't copied to $SOFTIES_REPO. See docs/softies-upload.md."
    exit 0
  fi
  SOFTIES_URL="https://x-access-token:${SOFTIES_TOKEN}@github.com/${SOFTIES_REPO}.git"
fi

SRC="$(pwd)/downloads"
VERSION=$(jq -r .version "$SRC/latest.json")
EXE=$(jq -r .windows "$SRC/latest.json")
APK=$(jq -r .android "$SRC/latest.json")
EXE_SHA=$(jq -r .windows_sha256 "$SRC/latest.json")
APK_SHA=$(jq -r .android_sha256 "$SRC/latest.json")

# Only copy files whose names and checksums match what downloads/latest.json says.
case "$EXE" in Nearbox-Setup-*.exe) ;; *) echo "Unexpected installer name: $EXE"; exit 1 ;; esac
case "$APK" in Nearbox-*.apk) ;; *) echo "Unexpected APK name: $APK"; exit 1 ;; esac
echo "$EXE_SHA  $SRC/$EXE" | sha256sum -c -
echo "$APK_SHA  $SRC/$APK" | sha256sum -c -

WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT
# Start from softies' main. A brand-new empty repo has no main yet, so clone it as it is.
if ! git ls-remote "$SOFTIES_URL" >"$WORK/refs" 2>/dev/null; then
  echo "::error::Couldn't open $SOFTIES_REPO. SOFTIES_TOKEN may have expired or lost access. See docs/softies-upload.md."
  exit 1
fi
if grep -q 'refs/heads/main$' "$WORK/refs"; then
  git clone -q --depth 1 --branch main "$SOFTIES_URL" "$WORK/softies"
elif [ ! -s "$WORK/refs" ]; then
  git clone -q "$SOFTIES_URL" "$WORK/softies" 2>/dev/null
else
  echo "::error::$SOFTIES_REPO has no main branch."; exit 1
fi
cd "$WORK/softies"
git config user.name "vipinkmz1997"
git config user.email "369550488+vipinkmz1997@users.noreply.github.com"

apply_builds() {
  mkdir -p windows android
  # Remove older Nearbox builds only (Nearbox-Setup-<digits...>.exe, Nearbox-<digits...>.apk).
  find windows -maxdepth 1 -type f -name 'Nearbox-Setup-[0-9]*.exe' ! -name "$EXE" -exec git rm -q -- {} +
  find android -maxdepth 1 -type f -name 'Nearbox-[0-9]*.apk' ! -name "$APK" -exec git rm -q -- {} +
  cp "$SRC/$EXE" "windows/$EXE"
  cp "$SRC/$APK" "android/$APK"
  git add "windows/$EXE" "android/$APK"
}

apply_builds
if git diff --cached --quiet; then
  echo "softies already has Nearbox $VERSION; nothing to do."
  exit 0
fi
git commit -qm "Update Nearbox to $VERSION"

# Other apps push to softies too, so retry on top of their newest commit if main moved.
for attempt in 1 2 3 4 5; do
  if git push -q origin HEAD:main; then
    echo "Copied Nearbox $VERSION to $SOFTIES_REPO."
    exit 0
  fi
  echo "Push refused (attempt $attempt); trying again on top of the newest softies main."
  sleep $((attempt * 3))
  git fetch -q --depth 1 origin +refs/heads/main:refs/remotes/origin/main
  git reset -q --hard origin/main
  apply_builds
  git diff --cached --quiet && { echo "softies already has Nearbox $VERSION."; exit 0; }
  git commit -qm "Update Nearbox to $VERSION"
done
echo "::error::Couldn't push to $SOFTIES_REPO after 5 tries."
exit 1
