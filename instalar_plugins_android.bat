@echo off
echo ============================================================
echo  BROTE: LOS MEDANOS - Instalador Automatico Plugin IP (APK)
echo ============================================================
set DEST=android\app\src\main\java\com\losmedanos\brote2d
if not exist "android" (
  echo [!] Creando proyecto Android con Capacitor...
  call npx cap add android
)
if not exist "%DEST%" mkdir "%DEST%"
copy /Y "android_plugin\WifiLobbyPlugin.java" "%DEST%\WifiLobbyPlugin.java"
copy /Y "android_plugin\MainActivity.java" "%DEST%\MainActivity.java"
copy /Y "android_plugin\AndroidManifest_completo.xml" "android\app\src\main\AndroidManifest.xml"
echo [*] Sincronizando Capacitor...
call npx cap sync android
echo.
echo [OK] Listo! Compila el APK en Android Studio (Build ^> Build APK).
pause
