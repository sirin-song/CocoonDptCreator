# Cocoon DPT Creator

A native Android utility for creating ScummVM `.dpt` tag files for Cocoon Launcher.

## Requirements
- Android Studio with JDK 17
- Android SDK Platform 35
- Android device/emulator running Android 11 (API 30) or newer

## Open and build
1. Extract this project.
2. Open the `CocoonDptCreator` folder in Android Studio.
3. Allow Gradle sync and install missing SDK components if prompted.
4. Run the `app` configuration on an Android 11+ device.

## Usage
1. Tap **Cocoon ScummVM folder** and choose Cocoon's `scummvm` platform directory using Android's folder picker (this unlocks importing, scanning, and exporting, and is remembered across restarts).
2. Tap **Import list** and select `scummvm.ini`, a supported CSV file, or a JSON list — or tap **Fetch scummvm.ini from ScummVM server** to pull `scummvm.ini` directly over HTTP from ScummVM's built-in LAN server (`Options → LAN → Run server`, port `12345`).
3. Tap **Check existing DPT files** to scan the selected folder. The app reports how many `.dpt` files exist, which expected filenames already match this library, and which are missing or obsolete.
4. Tap **Generate & export DPT files**. Existing files are skipped, never overwritten.
5. Tap the **?** icon in the top bar for built-in help, or **Ko-fi** ([ko-fi.com/funabuta](https://ko-fi.com/funabuta)) to support development.

Each generated file contains exactly one ScummVM tag line, for example:

    [scummvm_id] sword1-win-gb

## ScummVM INI import

- Every game section with a non-empty `gameid` is treated as a game profile.
- Global `[scummvm]` and `[cloud]` sections are ignored; sections without `gameid` are also ignored.
- The INI section name is stored as the ScummVM target and written after `[scummvm_id]`.
- The `description` value is used as the display title.
- The `gameid` value is deliberately not substituted for the section name. For example, `[sword1-win-gb]` has `gameid=sword1`, but the DPT target remains `sword1-win-gb`.

The supplied `scummvm.ini` was checked against this parser logic: it contains 36 game profiles.

## CSV and JSON imports

CSV header must contain `title` and `scummvm_id` columns:

    title,scummvm_id
    The Secret of Monkey Island,monkey
    Beneath a Steel Sky,sky

JSON format:

    {
      "games": [
        {"title": "The Secret of Monkey Island", "scummvmId": "monkey"},
        {"title": "Beneath a Steel Sky", "scummvmId": "sky"}
      ]
    }

## Notes
- CSV parsing remains a simple comma-separated parser; quoted commas are not handled.
- Duplicate targets in an imported file are collapsed. Existing library entries are unchecked by default in the import preview and are never replaced by the import action.
- Existing DPT detection scans the selected directory's top level and compares expected filenames using the app's `Clean Name [scummvm_id].dpt` naming convention (trailing parenthetical platform/language metadata stripped).
- The export action rechecks existing filenames immediately before creating files and skips matches. It does not overwrite.
- The selected folder URI is persisted across app restarts once granted via Android's folder picker.
- The ScummVM target IDs must match the actual ScummVM launch targets. The app does not query ScummVM's running process or infer target IDs from `gameid`.
- This update has not been built or run in an Android emulator in this environment. Please run Gradle sync/build in Android Studio and report any errors for correction.


### v0.2.5
- Export checks actual SAF child-document display names before creating files.
- Existing filenames are compared case-insensitively and skipped.
- If a document provider still auto-renames a collision (for example, adding `(1)`), the newly created duplicate is deleted and counted as skipped.


### v0.2.7
- Create `.dpt` files using a dedicated `application/x-cocoon-dpt` MIME type instead of `text/plain`, preventing storage providers from appending `.txt` to the requested filename.


## ScummVM INI synchronization (v0.2.7)

Importing a file named `scummvm.ini` now performs an authoritative synchronization: the Room library is replaced with the game entries from the INI, including updated descriptions/titles, and entries absent from the INI are removed. The manual add/edit/delete controls have been removed because Cocoon can only launch targets registered in ScummVM's configuration.

When a Cocoon ScummVM folder is selected, the synchronization preview also identifies app-format `.dpt` files by reading their embedded `[scummvm_id]` target. After confirmation, DPT files whose target is absent from the new INI are deleted. Unreadable or unrecognized DPT files are preserved. The user sees a preview before any changes are applied.

### v0.2.8
- Added **Fetch scummvm.ini from ScummVM server** to pull `scummvm.ini` directly over HTTP from ScummVM's built-in LAN web server (`Options → LAN → Run server`, port `12345`), with server address persistence and an in-dialog folder browser fallback.
- Renamed **Cocoon folder** to **Cocoon ScummVM folder** for clarity.

### v0.2.9
- Persisted the selected **Cocoon ScummVM folder** URI across app restarts (with permission and folder validation on launch) and displayed the active folder name.
- Improved obsolete `.dpt` cleanup via dual SAF query + `DocumentFile` enumeration, BOM-tolerant `[scummvm_id]` detection, and direct `DocumentsContract.deleteDocument` deletion.
- Added obsolete `.dpt` file reporting and a **Remove obsolete DPT files** action under **Check existing DPT files**.

### v0.3.0
- Added in-app **Help** guide (`?` button, backed by `res/raw/help.txt`), tasteful **Ko-fi** support link ([ko-fi.com/funabuta](https://ko-fi.com/funabuta)), and **Settings** dialog (gear icon).
- Required selecting **Cocoon ScummVM folder** before enabling import, server fetch, scan, and export actions.
- Cleaned `.dpt` filenames to `<Clean Name> [<scummvm_id>].dpt` by stripping trailing balanced parenthetical platform/language tags.
- Added **Experimental: ZIP Creator** tab (hidden behind **Settings → Experimental features** toggle, default OFF):
  - Packs ScummVM game folders into uncompressed `STORED` (method 0) `.zip` archives named `<Clean Name> [<scummvm_id>].zip`, with game files and `.scummvm-meta.ini` directly at the ZIP root.
  - Added Room `Migration(1, 2)` persisting `gameId` and `sourcePath` from `scummvm.ini` for automatic folder matching.
  - Groups duplicate `path=` entries from `scummvm.ini` so you can choose a single target entry per shared folder, supports manual folder picking, optional OS-junk skipping, free-space check, progress/cancel, and partial-file cleanup.
