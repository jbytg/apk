# Build the JB TV APK online (no Android Studio)

GitHub builds the app for you and gives you the APK file to download.

1. Create a free GitHub account and a **new repository** (any name, Public or Private).
2. Upload this folder's contents to the repository, keeping the structure:
   - `android-app/` (the whole folder)
   - `.github/workflows/build-apk.yml`
   If the web uploader skips the hidden `.github` folder: press **Add file → Create new file**, type
   `.github/workflows/build-apk.yml` as the name, and paste in the text of `build-apk.yml`.
3. Open the **Actions** tab. If asked, press **I understand my workflows, go ahead and enable them**.
4. Choose **Build JB TV APK → Run workflow**. Wait about 5–10 minutes for a green tick.
5. Open the finished run, scroll to **Artifacts**, and download **JBTV-apk**. Unzip it to get `app-debug.apk`.
6. Copy the APK to your phone and open it. Allow "install unknown apps" for your file manager or browser.

If the run fails (red cross), open it, copy the error from the failed step and send it to me.
The app code has not been compiled before, so a first-time fix is possible.
