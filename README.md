# Anki Gate

An Android app that puts a short Anki review batch between you and selected distracting apps.

## First install

1. Install **AnkiDroid** and open it at least once. Select the deck you want to review.
2. Install the APK from the [latest Anki Gate build](https://github.com/Mark-G321/JapaneseLearningTool/releases/download/latest-apk/app-debug.apk).
3. Open **Anki Gate**, tap **Grant AnkiDroid API permission**, and allow the Android permission prompt.
4. In AnkiDroid, open **Settings → Advanced → Plugins** and enable **AnkiDroid API**.
5. In Anki Gate, set your batch size and unlock duration, and choose the apps to gate.
6. For audio cards, tap **Choose collection.media folder** in Anki Gate and select AnkiDroid's `collection.media` directory (usually inside the `AnkiDroid` folder). This is a one-time, read-only folder grant.
7. Tap **Open Accessibility settings** and enable **Anki Gate** under installed accessibility services.

If Android warns that the APK is from an unknown source, allow installation for the browser or file manager you used to open it.

## Behavior

- Reads the next scheduled card from AnkiDroid's currently selected deck.
- Records answers in AnkiDroid itself, preserving Anki's scheduler.
- **Again** never counts. **Good** and **Easy** count once per unique card in a batch. **Hard** is optional and off by default.
- A successful batch unlocks the selected apps for the configured number of minutes.
- The unlock expires even if the selected app stays in the foreground.
- The master **Block selected apps** switch is off by default and can disable the gate immediately.
- During review, **Leave review** returns to the Android home screen without grading the current card or unlocking selected apps. The Android navigation area is no longer covered by the overlay.
- Audio markers (`[sound:...]`) are converted into playable controls. To read files safely on modern Android, select `collection.media` once in settings; Anki Gate stores only the folder URI and a read-only access grant.
- Android Settings, launchers, core system apps, and AnkiDroid are excluded from the blocker list to preserve a recovery path.
- Foreground app changes are debounced; transient system-window, permission-sheet, and keyboard events are ignored to reduce overlay flickering.
- Built-in system apps are generally omitted from the selector; user-installed distractions and updated apps remain selectable.
- If no card is currently available, switch to a deck with cards ready to review in AnkiDroid and retry.

## Build and tests

The GitHub Actions workflow runs the unit tests and builds a debug-signed APK. It keeps a stable debug signing key in the GitHub Actions cache so future builds from this workflow can install as updates on the same device. The latest push build is attached to the latest-apk prerelease.

## Privacy and current limitations

The app declares INTERNET permission so WebView can load media through Anki Gate's local virtual host. The WebView intercepts and blocks all external HTTP(S) subresources; the app does not upload cards, settings, or review progress. Tapped links are handed to Android's installed apps. Anki Gate needs Android Accessibility access to place a blocking overlay over selected apps and AnkiDroid's API permission to read scheduled cards and record grades.

The reviewer displays AnkiDroid-provided card HTML with scripts and external network loads disabled. Audio playback requires the one-time `collection.media` folder selection described above. Images and JavaScript-heavy templates may still not render completely. Android Accessibility services and background app behavior vary by device, so test Instagram blocking, turning the master switch off, returning from AnkiDroid, and unlock expiration on your phone before relying on it.

The first APK was built before a persistent signing key was configured. Installing v0.1.2 over that first APK may be rejected as an update; if Android reports a signature conflict, uninstall the old Anki Gate once, install v0.1.2, and then future builds should update in place.


### Audio access fallback (v0.1.4)
- Anki Gate first tests the configured AnkiDroid media path and the legacy `/storage/emulated/0/AnkiDroid/collection.media` path, then a user-selected folder URI.
- If Android blocks direct access, export the relevant deck from AnkiDroid as an `.apkg` with media included, save it somewhere like Downloads, then choose **Choose exported .apkg fallback** in Anki Gate. Re-export after adding/updating audio.
- **Test media access** reports whether the direct paths are visible to Anki Gate. A hardcoded path cannot bypass Android's protected app-data restrictions.


### Audio, TTS, and display sizing (v0.1.8)
- The review overlay is sized to the usable display area between Android's status and navigation bars.
- Media responses include byte-range support for the WebView audio player, including seeking and duration detection. The resolver checks the configured folder, AnkiDroid's path, and the selected `.apkg`.
- Anki's `[anki:tts lang=...]...[/anki:tts]` and AnkiDroid's `<tts service="android" voice="ja_JP">...` markup are converted into a Play speech control backed by Android's installed TTS engine.
- While the gate is visible, Anki Gate requests temporary exclusive audio focus and sends a media-pause event to the underlying player. This is best effort and depends on the underlying app honoring focus or media-button events.


### Speech and media fallback (v0.2.0)
- Anki's `[anki:play:a:0]` replay marker and `[sound:...]` fields are converted to Android TTS controls when original media isn't playable in the protected-storage setup. The target is the first Japanese text run in the rendered card, with ruby readings stripped.
- Media lookup decodes percent-escaped filenames before searching folders or exported packages, improving image/media lookup.
- The accessibility overlay uses standard match-parent window bounds instead of manually estimating status and navigation bar heights.
- When a blocked app is first covered, Anki Gate requests temporary exclusive audio focus and sends a media-pause key event. Some apps may ignore the event.
