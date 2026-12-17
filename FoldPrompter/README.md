# FoldPrompter (Galaxy Z Fold8 Cover Screen Audition Teleprompter)

Record audition self-tapes using the **Galaxy Z Fold8's rear camera while unfolded**, with your **dialogues scrolling on the Cover Screen** right next to the lenses.

## How It Works
- Uses **Android Jetpack WindowManager Rear Display Mode** (`OPERATION_TRANSFER_ACTIVITY_TO_AREA`) to move the teleprompter onto the **Cover Screen** while the Fold8 stays unfolded.
- Uses **CameraX** to record 1080p or 4K video + audio from the **rear wide camera**, saving directly to **Gallery → Movies/FoldPrompter**.
- Shows **dialogues only on a pure black background** by default, with a one-tap **Frame: ON/OFF** toggle to briefly peek at your camera framing before hitting Record.
- Supports **Volume Up / Down** (or a Bluetooth camera shutter remote) to start/stop recording hands-free.

## Fastest Way to Get the `.apk` (No Android Studio Required!)
1. Create a free repository on [GitHub](https://github.com/new) (can be Private).
2. Upload all files/folders from this ZIP into the repository (make sure `.github/workflows/build-apk.yml` is included).
3. Go to the **Actions** tab → click **Build FoldPrompter APK** → wait ~2 minutes.
4. Scroll to **Artifacts** at the bottom of the completed run and download **`FoldPrompter-Fold8-APK`**.
5. Unzip it to get **`app-debug.apk`**, transfer it to the Fold 8, and tap to install (enable *Install unknown apps* if prompted).

## Alternative: Build Locally in Android Studio
1. Unzip this folder and open `FoldPrompter` in Android Studio.
2. Wait for Gradle sync to finish.
3. Click **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
4. Copy `app/build/outputs/apk/debug/app-debug.apk` to the Fold 8 and install.
