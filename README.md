# ZoomTap

**Floating magnifier zones that show a live, zoomed view of any part of your screen — so you can tap it precisely.**

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.precisionbuttons">
    <img src="https://img.shields.io/badge/Google%20Play-Download-brightgreen?logo=googleplay&logoColor=white" alt="Get ZoomTap on Google Play">
  </a>
  <img src="https://img.shields.io/badge/license-MIT-blue" alt="MIT License">
  <img src="https://img.shields.io/badge/min%20SDK-26-orange" alt="Min SDK 26">
</p>

ZoomTap puts always‑on‑top *magnifier zones* anywhere on your screen. Each zone shows a
live, zoomed‑in view of a different screen region you choose (its **source region**), so
small or hard‑to‑see controls become big and easy to read. Tapping (or long‑pressing) a
zone forwards a real tap to the matching spot in the source region — so you can see and hit
a tiny control in any app or game without squinting.

<p align="center">
  <img src="play-assets/feature_graphic_1024x500.png" alt="ZoomTap" width="640">
</p>

## Download

ZoomTap is free on Google Play, with no ads and no tracking:

**[Get it on Google Play →](https://play.google.com/store/apps/details?id=com.precisionbuttons)**

Or [build it from source](#building-from-source).

## Features

- **Floating magnifier zones** you can place anywhere on screen
- **Live magnification** — each zone mirrors a source region you pick, zoomed in
- **Pinch to zoom** a zone in edit mode; drag its dotted source box to re‑aim it
- **Tap‑through** — tapping a zone taps the exact source point it's showing
- **Two capture modes** — smooth live video (MediaProjection) or a slower screenshot
  interval; you choose, and the app never switches on its own
- **Fully restylable** — size, corner radius, and opacity
- **Profiles** — group zones and switch between layouts instantly
- **Lockable layout** so zones can't be moved by accident
- **Floating control hub** — hide/show, edit, switch, lock, and exit without reopening the app
- **Private by design** — no account, no ads, no analytics, and **no internet permission**

## How it works

ZoomTap combines two Android capabilities:

- **Screen capture** to build the magnified image. In **live video** mode it uses
  **MediaProjection** (Android shows a "Start recording?" prompt once per session and a
  recording indicator while active); in **screenshot** mode it uses the accessibility
  screenshot API (~2 fps). Either way, the captured pixels are cropped and zoomed **on your
  device only** and are never stored or transmitted.
- **Accessibility Service** to perform a tap at the source point when you press a zone.
  The service exists only to dispatch that tap — it is declared with
  `canRetrieveWindowContent="false"` and does not read accessibility event content.

The app has **no internet permission**, so nothing it captures or configures can leave your
device. An ongoing notification shows while the overlay is active, and you can stop it at any
time from the app or the notification.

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
| Screen capture (MediaProjection) | Builds the live magnified image in live‑video mode. Processed on‑device only; never recorded or sent anywhere. |
| Display over other apps (`SYSTEM_ALERT_WINDOW`) | Shows the floating zones on top of other apps. |
| Foreground service + notification | Keeps your zones available while you use other apps. |
| Vibrate | Optional haptic feedback when a zone is tapped. |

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

---

<p align="center">
  <a href="https://play.google.com/store/apps/details?id=com.precisionbuttons">Google Play</a> ·
  <a href="https://keithissleeping.github.io/zoomtap/">Website</a> ·
  <a href="https://keithissleeping.github.io/zoomtap/privacy.html">Privacy Policy</a>
</p>
