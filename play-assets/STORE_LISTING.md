# Precision Buttons — Play Store Listing

## App details
- **App name:** Precision Buttons
- **Package:** com.precisionbuttons
- **Category:** Tools
- **Contact email:** keithklein@gmail.com
- **Website:** https://keithissleeping.github.io/precision-buttons/
- **Privacy policy:** https://keithissleeping.github.io/precision-buttons/privacy.html

---

## Short description (max 80 chars)
> Customizable floating buttons that tap exact spots over any app.

(79 chars.) Alternatives:
- `Floating on-screen buttons that tap the exact spots you choose.` (62)
- `Resizable floating buttons that tap precise spots over other apps.` (66)

---

## Full description (max 4000 chars)

Precision Buttons puts customizable, always-on-top buttons anywhere on your screen. Each button taps an exact spot you choose — so a single press can hit that hard-to-reach control in any app or game.

Place a button, drag its crosshair target to the precise pixel you want it to tap, and press it whenever you like. Your buttons float above everything else and stay put until you move them.

WHAT YOU CAN DO
• Create floating buttons and place them anywhere on screen
• Set an exact tap target for each button with a draggable crosshair
• Resize buttons and restyle them — color, label, corner radius, text size, opacity
• Group buttons into profiles and switch between them instantly
• Lock a profile so buttons can't be moved by accident
• Hide and show your buttons without stopping the app
• Control everything from a floating hub — no need to reopen the app

HOW IT WORKS
Precision Buttons uses Android's Accessibility service to perform a tap at the position you set. That's the only thing the service does. It never reads your screen, your text, or any personal information, and a tap only happens when you press one of your own buttons.

PRIVATE BY DESIGN
• No account, no sign-in
• No ads, no analytics, no tracking
• No internet permission — nothing you configure ever leaves your device
• Your profiles and button positions are stored only on your phone

PERMISSIONS
• Accessibility service — to perform the taps you configure (it does not read screen content)
• Display over other apps — to show your floating buttons on top of other apps
• Foreground service + notification — to keep your buttons available while you use other apps

The floating overlay only appears when you start it, and you can stop it at any time from the app or the notification.

Questions or feedback? Email keithklein@gmail.com or open an issue at
https://github.com/KeithIsSleeping/precision-buttons

---

## App content form answers
- **Privacy policy URL:** https://keithissleeping.github.io/precision-buttons/privacy.html
- **Sign in details:** All functionality available without login / no login required
- **Ads:** No, my app does not contain ads
- **Content rating:** Utility category; answer No to all sensitive-content questions → Everyone / PEGI 3
- **Target audience:** 13+ (not designed for children)
- **Data safety:** No data collected, no data shared
- **Government apps:** No
- **Financial features:** None apply
- **Health:** No

## Separate declarations (required before publishing)
- **Permissions – Accessibility:** "App functionality." Non-accessibility-tool. No data collected.
  Provide a demo video showing: open app → in-app disclosure dialog → user consents (Open settings)
  → enable service → floating button performs a tap.
- **Foreground service (specialUse):** "User-controlled persistent overlay that renders the user's
  configured floating buttons on top of other apps." Provide a short video of the overlay in use.

## Graphics assets (in this folder)
- `play_icon_512.png` — 512×512 hi-res app icon (PNG, 32-bit)
- `feature_graphic_1024x500.png` — 1024×500 feature graphic (required)

## Screenshots (in this folder)
Upload each set under Store listing → "Phone", "7-inch tablet", "10-inch tablet".
Play requires 2–8 per form factor; phone is mandatory, tablets recommended.

**Phone** (1080×2400 portrait):
- `shot_home.png` — app home: Start overlay + Gaming / Media / Reader profiles
- `shot_overlay.png` — floating A/B buttons + crosshair targets over the home screen
- `shot_hub.png` — the floating control hub menu (Hide / Switch profile / Edit / Add / Lock / Open app / Exit)

**7-inch tablet** (1200×1920 portrait, Nexus 7):
- `tab7_home.png` — app home with the clean demo profiles
- `tab7_overlay.png` — floating A/B buttons + targets

**10-inch tablet** (2560×1600 landscape, Nexus 10):
- `tab10_home.png` — app home with the clean demo profiles
- `tab10_overlay.png` — floating A/B buttons + targets in a landscape gaming layout

All screenshots use clean demo profiles (Gaming/Media/Reader) generated with
`gen_demo_prefs.py` — no personal data. Phone screenshots (`shot_*.png`) are
gitignored; tablet screenshots are committed.

---

## Release / upload
- **Bundle to upload:** `app/build/outputs/bundle/release/app-release.aab` (signed, ~2.3 MB)
- **versionCode:** 3   **versionName:** 2.0
- **Signing:** upload key `CN=TeraWatt` (first upload locks this key to the package).
  Enroll in Play App Signing (recommended) so Google manages the app signing key.
- Build fresh with: `.\gradlew.bat bundleRelease` (R8 + resource shrink enabled).

## What's new (release notes, max 500 chars)
> Precision Buttons 2.0 — floating buttons that tap exact spots over any app.
> Draggable crosshair targets, resizable buttons, custom colors and labels,
> multiple profiles you can switch instantly, a lockable layout, and a floating
> control hub so you never have to reopen the app. Private by design: no ads,
> no tracking, no internet permission.
