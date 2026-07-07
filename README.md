# Precision Buttons

**Customizable floating buttons that tap exact spots over any app.**

Precision Buttons puts always‑on‑top buttons anywhere on your screen. Each button
taps an exact spot you choose — so a single press can hit that hard‑to‑reach
control in any app or game. Place a button, drag its crosshair target to the
precise pixel you want it to tap, and press it whenever you like.

<p align="center">
  <img src="play-assets/feature_graphic_1024x500.png" alt="Precision Buttons" width="640">
</p>

## Features

- **Floating buttons** you can place anywhere on screen
- **Exact tap targets** — set each button's tap point with a draggable crosshair
- **Fully restylable** — color, label, corner radius, text size, and opacity
- **Profiles** — group buttons and switch between layouts instantly
- **Lockable layout** so buttons can't be moved by accident
- **Floating control hub** — hide/show, edit, switch, lock, and exit without reopening the app
- **Private by design** — no account, no ads, no analytics, and no internet permission

## How it works

Precision Buttons uses Android's **Accessibility Service** to perform a tap at the
position you configure. That is the only thing the service does:

- It **never reads** your screen content, text, or any personal data
  (`canRetrieveWindowContent="false"`).
- A tap only happens **when you press one of your own buttons**.
- Nothing you configure ever leaves your device — the app has no internet permission.

An ongoing notification shows while the floating overlay is active, and you can
stop it at any time from the app or the notification.

## Building from source

**Requirements**

- Android Studio (or the Android SDK) with **compileSdk 35**
- **JDK 17**
- Android Gradle Plugin 8.7, Kotlin 2.0.20 (declared in the build files)
- Min SDK 26 (Android 8.0)

**Debug build**

```bash
./gradlew :app:assembleDebug        # macOS/Linux
.\gradlew.bat :app:assembleDebug    # Windows
```

The debug APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

**Release build (optional signing)**

Release signing is optional. To produce a signed build, copy the template and
fill in your own keystore details:

```bash
cp keystore.properties.example keystore.properties
```

Then edit `keystore.properties` with your keystore path, passwords, and alias.
Without this file, release builds are simply left unsigned.

```bash
.\gradlew.bat :app:bundleRelease    # signed AAB (if keystore.properties exists)
```

> `keystore.properties` and any `*.jks` / `*.keystore` files are git‑ignored and
> must **never** be committed.

## Permissions

| Permission | Why it's needed |
| --- | --- |
| Accessibility Service | Performs the taps you configure. Does **not** read screen content. |
| Display over other apps (`SYSTEM_ALERT_WINDOW`) | Shows the floating buttons on top of other apps. |
| Foreground service + notification | Keeps your buttons available while you use other apps. |
| Vibrate | Optional haptic feedback when a button is tapped. |

## Project layout

```
app/                     Android app module (Kotlin)
  src/main/java/...       Activities, overlay + accessibility services, widgets
  src/main/res/...        Layouts, drawables, themes, strings
play-assets/             Play Store icon, feature graphic, and screenshots
```

## Contributing

Issues and pull requests are welcome. Please keep the app's privacy guarantees
intact — no analytics, tracking, ads, or network calls.

## License

Released under the [MIT License](LICENSE).
