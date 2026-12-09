#!/bin/bash
# Publica una versión nueva: las apps instaladas la bajan e instalan solas.
# Antes: subir versionCode (y versionName) en app/build.gradle.kts.
# Necesita la clave permanente en ~/.android-keys/traductorpantalla.properties y acceso SSH a GitHub.
# La versión va a la rama "actualizaciones" (solo version.json + el APK; se reescribe cada vez
# para que el repositorio no crezca con cada APK).
set -euo pipefail
cd "$(dirname "$0")/.."
REPO=git@github.com:ledesmamatiasarispe/app-traduccion-android.git
CODE=$(grep -oP 'versionCode = \K[0-9]+' app/build.gradle.kts)
NAME=$(grep -oP 'versionName = "\K[^"]+' app/build.gradle.kts)
[ -f "$HOME/.android-keys/traductorpantalla.properties" ] || { echo "Falta la clave permanente"; exit 1; }
export JAVA_HOME="${JAVA_HOME:-/opt/android-studio/jbr}"
./gradlew assembleRelease -q
APK=app/build/outputs/apk/release/app-release.apk
cp "$APK" "$HOME/Escritorio/TraductorPantalla.apk"
[ -d "$HOME/descargas-tailscale" ] && cp "$APK" "$HOME/descargas-tailscale/TraductorPantalla.apk"

TMP=$(mktemp -d)
trap 'rm -rf "$TMP"' EXIT
cp "$APK" "$TMP/TraductorPantalla.apk"
printf '{"versionCode": %s, "versionName": "%s", "apk": "TraductorPantalla.apk"}\n' "$CODE" "$NAME" > "$TMP/version.json"
git -C "$TMP" init -q -b actualizaciones
git -C "$TMP" add .
git -C "$TMP" -c user.name="$(git config user.name)" -c user.email="$(git config user.email)" commit -q -m "Versión $NAME" ${EXTRA_MSG:+-m "$EXTRA_MSG"}
git -C "$TMP" push -q -f "$REPO" actualizaciones
echo "Publicada la versión $NAME (código $CODE)"
