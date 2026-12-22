#!/usr/bin/env bash
set -e
echo "============================================================"
echo " BROTE: LOS MÉDANOS - Instalador Automático Plugin IP (APK)"
echo "============================================================"
DEST="android/app/src/main/java/com/losmedanos/brote2d"
if [ ! -d "android" ]; then
  npx cap add android
fi
mkdir -p "$DEST"
cp -f android_plugin/WifiLobbyPlugin.java "$DEST/WifiLobbyPlugin.java"
cp -f android_plugin/MainActivity.java "$DEST/MainActivity.java"
cp -f android_plugin/AndroidManifest_completo.xml android/app/src/main/AndroidManifest.xml
npx cap sync android
echo "[OK] Listo! Compila el APK en Android Studio."
