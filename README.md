# Carrom Aim (Kotlin, Android)

## Build the APK
1. Install Android Studio (Koala or newer) and open this folder.
2. Wait for Gradle sync (needs internet the first time).
3. Build > Build Bundle(s) / APK(s) > Build APK(s).
4. Installable file: app/build/outputs/apk/debug/app-debug.apk
   Copy it to your phone and install (allow "install unknown apps").

Command line (if you have the Android SDK + JDK 17): `gradle assembleDebug`

## Tuning
All sizes and colour thresholds live in app/src/main/java/com/example/carromaim/Config.kt.
