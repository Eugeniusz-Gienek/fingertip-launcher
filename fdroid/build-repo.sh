#!/usr/bin/env bash
# Builds the F-Droid repository from the APKs in fdroid/repo/ and copies its
# public part into the folder given as the first argument (the Pages site).
#
# Two apps live in it: the launcher and the Fingertip Actions plugin. Each has
# its base metadata in fdroid/apps/<appid>.yml and its texts, screenshots and
# changelogs in a fastlane folder (the launcher's at the top, the plugin's in actions/).
#
# Needs fdroidserver, apksigner and keytool, and two environment variables:
# FDROID_REPO_KEYSTORE (the PKCS12 keystore, base64, key alias "repokey")
# and FDROID_REPO_PASSWORD.
set -euo pipefail

site=$(realpath -m "$1")
cd "$(dirname "$0")"

declare -A fastlane=(
  [io.github.eugeniusz_gienek.fingertip]=../fastlane/metadata/android
  [io.github.eugeniusz_gienek.fingertip.actions]=../actions/fastlane/metadata/android
)

if [ -z "${FDROID_REPO_KEYSTORE:-}" ] || [ -z "${FDROID_REPO_PASSWORD:-}" ]; then
  echo "FDROID_REPO_KEYSTORE and FDROID_REPO_PASSWORD have to be set" >&2
  exit 1
fi
if ! ls repo/*.apk >/dev/null 2>&1; then
  echo "No APKs in fdroid/repo/" >&2
  exit 1
fi

trap 'rm -f keystore.p12' EXIT
(umask 077 && echo "$FDROID_REPO_KEYSTORE" | base64 -d > keystore.p12)
chmod 600 config.yml

rm -rf metadata
mkdir -p metadata
for appid in "${!fastlane[@]}"; do
  # Base metadata plus one Builds entry per APK of this app and its newest version.
  # Without them F-Droid doesn't show the changelogs as "What's new".
  python3 - "$appid" > app-versions.yml <<'PY'
import glob, sys
from fdroidserver import common
appid = sys.argv[1]
ids = [common.get_apk_id(f) for f in glob.glob("repo/*.apk")]
ids = sorted((i for i in ids if i[0] == appid), key=lambda i: int(i[1]))
if not ids:
    sys.exit(f"No APK of {appid} in fdroid/repo/")
print("Builds:")
for _, code, name in ids:
    print(f"  - versionName: '{name}'\n    versionCode: {code}\n    commit: v{name}")
_, code, name = ids[-1]
print(f"CurrentVersion: '{name}'\nCurrentVersionCode: {code}")
PY
  cat "apps/$appid.yml" app-versions.yml > "metadata/$appid.yml"
  rm app-versions.yml
  mkdir -p "metadata/$appid"
  cp -r "${fastlane[$appid]}/." "metadata/$appid/"
done
cp ../fastlane/metadata/android/en-US/images/icon.png icon.png

fdroid update --pretty

# What F-Droid shows as the repository's fingerprint: SHA-256 of the certificate
fingerprint=$(keytool -exportcert -alias repokey -keystore keystore.p12 -storetype PKCS12 \
  -storepass:env FDROID_REPO_PASSWORD | sha256sum | cut -d' ' -f1 | tr a-f A-F)

rm -rf "$site"
mkdir -p "$site/fdroid"
cp -r repo "$site/fdroid/repo"
rm -rf "$site/fdroid/repo/status"
touch "$site/.nojekyll"
cat > "$site/index.html" <<HTML
<!DOCTYPE html>
<html>
<head>
<meta charset="utf-8">
<meta http-equiv="refresh" content="0; url=fdroid/repo/">
<title>Fingertip Launcher</title>
</head>
<body><a href="fdroid/repo/">Fingertip Launcher F-Droid repository</a></body>
</html>
HTML

chmod -R a+rX "$site"

echo "Repository fingerprint: $fingerprint"
if [ -n "${GITHUB_OUTPUT:-}" ]; then
  echo "fingerprint=$fingerprint" >> "$GITHUB_OUTPUT"
fi
