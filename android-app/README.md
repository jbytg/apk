# JB TV – Android app (v2.3)

The JB TV website inside an Android app, with a native player (ExoPlayer, like VLC). Native players are
not limited by browser rules (CORS), so channels play without the proxy and HTTP-only streams work too.

## Build the APK with GitHub Actions (no Android Studio needed)
1. Put these files in a GitHub repository (the repo root can be this `android-app` folder, or a folder that contains it).
2. Push to `main`, or open **Actions -> Build JB TV APK -> Run workflow**.
3. When it finishes, open the run and download the artifact. It contains `JB_TV_v2.3.<build number>.apk`.
4. Every build gets a higher version number automatically, and all builds use the same signing key (`app/debug.keystore`), so each new APK installs as an update over the old one. If your phone has an APK from before this key was added, uninstall it once.

## Build it yourself (Android Studio)
Open this folder in Android Studio, wait for Gradle sync, then **Build -> Build APK(s)**.

## Features (same as the website)
Live TV player (native):
- Opens as a normal portrait watch page: video on top, channel name below, then YouTube-style suggested channels (logo, name, categories; same category first). Tap one to switch.
- Tap the picture: it dims and the buttons appear
- Fullscreen button (icon only, turns into "exit fullscreen"); fullscreen is manual, never forced
- Back = picture-in-picture (floating window with previous / play-pause / next and the system close button); tap the window to return to the portrait page. Home while playing also starts it
- Big play/pause in the centre with previous / next channel on its left and right (uses the list you were browsing)
- Quality menu: Auto (follows your network speed), Data saver (max 480p), or lock a quality; shows your connection speed and marks qualities that are too fast for it. A locked quality that keeps buffering switches back to Auto. Hidden for low-quality channels (under 480p).
- Audio track menu (when a channel has several), aspect ratio (fit / zoom / stretch), mute, picture-in-picture (also starts when you press Home while playing)
- In fullscreen: swipe the left half up/down for brightness, the right half up/down for volume
- Auto reconnect, Retry / Next channel when a channel is offline, live-window recovery

App:
- Whole website works: search, categories, languages, favourites, recent, movies, radio, theme
- Native share sheet, picture-in-picture for movies, links to tv.jbnet.dpdns.org open in the app
- Offline screen with "Try again", screen stays on in fullscreen, radio keeps playing when the app is minimised
- The proxy, Test proxy, Scan list and "Open in player" buttons are hidden inside the app

## How it works
- `MainActivity.kt` loads the website in a WebView and exposes `JBNative` to it
  (`playList`, `play`, `share`, `pip`, `reload`).
- `PlayerActivity.kt` is the native player. Its controls are built in code, icons are in `res/drawable`.
- Use the newest `index.html` on your website: it calls `JBNative.playList / share / pip`.

## Notes
- This project was written without being compiled here. If the build fails, open the red lines in the Actions log and send them to me.
- Radio and movies still play inside the web page. Radio keeps going in the background only while the system allows it (no foreground-service notification yet).
