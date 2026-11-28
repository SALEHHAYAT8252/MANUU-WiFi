# MANUU WiFi AutoLogin (Offline Android App)

An offline Android application for Maulana Azad National Urdu University (MANUU) campus Wi-Fi (`http://10.140.0.100:1000`) that:

1. **Stores credentials 100% offline** on the user's device using `EncryptedSharedPreferences` (no external database or internet required).
2. **Handles room-to-room roaming automatically**: Watches Wi-Fi connectivity and link changes (`ConnectivityManager.NetworkCallback`). Whenever you connect or walk to another room/AP and FortiGate issues a new `http://10.140.0.100:1000/fgtauth?<magic>` token, the app binds to the Wi-Fi `Network`, dynamically parses the HTML login form, and logs in automatically.
3. **Prevents 3-hour logout automatically**: Captures `http://10.140.0.100:1000/keepalive?<magic>` after login and pings it periodically in a Foreground Service (default every 20 minutes, well before the 3-hour expiry) with a WorkManager backup.

## Building the APK

This project uses Android Gradle Plugin `8.7.3` (`compileSdk = 35`, `minSdk = 24`, JDK 17).

### Option 1: Android Studio (Recommended)
1. Open `d:\WIFI` in **Android Studio**.
2. Wait for Gradle sync to complete (uses Android Studio's bundled JDK 17/21 and Android SDK).
3. Click **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Install the generated `app\build\outputs\apk\debug\app-debug.apk` on any Android phone.

### Option 2: Command Line
With **JDK 17** (or **JDK 21**) and **Android SDK** (`ANDROID_HOME`) installed:
```powershell
gradle assembleDebug
```
The compiled APK will be created at `d:\WIFI\app\build\outputs\apk\debug\app-debug.apk`.
