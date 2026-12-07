# Transcribe Camera for Android

Native camera companion for Transcribe Helper. Requires Android 9 or later, a running Windows server, and a trusted HTTPS link. The iPad still uses its existing display page.

## Install with Droid-ify

In Droid-ify, open **Repositories → Add repository** and paste:

```text
https://raw.githubusercontent.com/pegatanc/transcribe-helper/fdroid/repo?fingerprint=6229FA4167F85362473177CB18CA115BF43801BE9CE523742E13F28757259FE0
```

Refresh the repositories, then search for **Transcribe Camera**. You can also get the signed APK from [GitHub Releases](https://github.com/pegatanc/transcribe-helper/releases).

If you installed the earlier debug APK, uninstall it once before installing the signed release. Android treats the two signatures as different; uninstalling clears the saved server link.

## Connect and use

1. Connect the Android phone to Tailscale. On the PC, right-click the Transcribe Helper tray icon and choose **Copy phone link**. Send that link to your phone.
2. In **Transcribe Camera**, tap **Connect to PC**, paste the link, and tap **Connect**. The app confirms the connection before it can send camera frames.
3. Paste a paragraph on your iPad’s display page and tap **Start**. Tap **Start camera** in the Android app, grant camera access, and point the rear camera at the notebook. **Light** appears if the camera supports it.
4. Tap **Stop camera** or leave the app to stop capture. If no paragraph is active, the app keeps the preview open without sending frames.

Tap **Ultra-wide** to fit more of the notebook into the preview, then tap it again to return to the standard lens. The button appears only if Android exposes a wider rear view to the app. Some phones expose extra lenses only in their stock camera app.

Use the Tailscale **hostname** for the Android app. It does not bypass certificate warnings for the PC’s self-signed IP address. If you only have the local Wi-Fi link, keep using the phone’s existing `/phone` web page. Your iPad can still use its existing IP link.

Camera frames go to the configured PC, and the PC sends them and target-text context to the model provider selected there. The app does not save frames or ask for API keys.

## Build

Use JDK 17 or newer and Android SDK Platform 36 (build-tools 35.0.0) with `ANDROID_HOME` set:

```powershell
cd android
.\gradlew.bat :app:testDebugUnitTest :app:lintDebug :app:assembleDebug
```

Installable debug APK: `app/build/outputs/apk/debug/app-debug.apk`. This is for sideloading/testing, not a Play Store release.

For a release, increment `versionCode`, build `:app:assembleRelease`, and align and sign the APK with the existing app signing key. Regenerate the signed `fdroid` branch indexes with `fdroid update` using the existing repository key. Keep both signing keys outside Git so Droid-ify can verify future updates.
