# JB TV – Android app

A small Android app that shows your JB TV website and plays live channels with the phone's own
player (ExoPlayer, like VLC). Native players are not limited by browser rules (CORS), so channels
play without the Cloudflare proxy, and HTTP-only streams work too.

## Build it (Android Studio)
1. Install **Android Studio** (free) from developer.android.com/studio.
2. **File → Open** and choose this `android-app` folder. If asked about the Gradle wrapper or
   JDK, accept the suggested options (JDK 17 is bundled with Android Studio).
3. Wait for "Gradle sync" to finish (first time downloads about 1 GB).
4. Connect your phone (Settings → About phone → tap Build number 7 times → Developer options →
   USB debugging) and press the green **Run** button. Or use an emulator.
5. To get an APK file: **Build → Build Bundle(s) / APK(s) → Build APK(s)**. It is saved in
   `app/build/outputs/apk/debug/app-debug.apk`. Copy it to a phone and open it to install.

## How it works
- `MainActivity.kt` loads `https://tv.jbnet.dpdns.org/` in a WebView (change `START_URL` to use another address).
- The website sees an object called `JBNative`. When you open a live channel it calls `JBNative.play(url, name)`.
- `PlayerActivity.kt` plays that stream full screen with ExoPlayer.
- Movies (Internet Archive) and Radio keep playing inside the web page.
- The proxy, Test proxy, Scan list and "Open in player" buttons are hidden inside the app.

## Notes
- You need the newest `index.html` on the website (it contains the `JBNative` hook).
- Streams that are offline, or limited to a certain country, still won't play.
- This project was written without being compiled. If Android Studio shows an error, send it to me.
