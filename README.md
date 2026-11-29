# Things for Light Phone

A calm [Things](https://culturedcode.com/things/) companion for the Light Phone III, built with the [light-sdk](https://github.com/lightphone/light-sdk). See your to-dos, tick them off, jot down new ones and keep them organised, with or without signal.

It talks straight to your Things Cloud account, the same way Things on a Mac or iPhone does, so changes show up on your other devices within moments. Things Cloud has no public API: this uses the protocol Things itself uses, and writes every change in the same shape Things does (see [How it's checked](#how-its-checked)).

## Features

- **Things' lists**: Inbox, Today (with This Evening), Upcoming by day, Anytime and Someday, then every project, grouped by area as in Things' sidebar. Opens to a project or list of your choice (Settings → **Start in**)
- A project shows its open to-dos in Things' order under their headings (empty headings too). Scheduled and Someday to-dos are behind a quiet **Show later items**, as in Things
- **Tap the circle to complete a to-do**; it stays crossed out for two seconds (tap again to undo), then goes. **Tap the to-do itself to open it**
- On a to-do: title, notes, checklist (add, tick, rename, delete), **When** (today, this evening, any day in the next year, Someday), **Deadline**, **Tags**, **Move…** (another project, an area or the Inbox), and delete (to Things' Trash)
- **Add** a to-do: into the project on screen, into Today from Today, else into the Inbox
- **EDIT**: tap a to-do or heading and move it with ↑ ↓, across headings and into This Evening too. **NEW HEADING** adds one; tap a heading to rename or delete it (its to-dos move up, as in Things)
- **Tags**: pick a to-do's tags (or make a new one) on the to-do; add, rename and delete them under Settings → **Tags**
- Repeating to-dos show when they next come up, but are read-only (completing the template would end the repeat)
- **Works offline**: the last state is kept on the phone, changes show at once, and ones made without signal go when it's back
- A quiet line at the bottom when something's worth knowing ("Offline · 2 changes waiting"). Changes Things refused are listed under **Problems**, with the reason, so nothing vanishes silently
- **Reminders**: a to-do's Things reminder brings the tool forward at that time (screen on), showing the to-do until you press **OK** (it comes back each time the screen turns off until then). The reminder's time shows on the to-do, next to **When**
- **The home screen's \*** next to Things while Today has to-dos, as of the last time the tool ran
- No background syncing: it syncs when opened, when you come back to it, after a change, and once a minute while it's on screen. Reminders are set as alarms on the phone, so they go off without signal or the tool open

## Setup

Settings → **Things account** and **Password**: the email and password you use for Things Cloud. The first sync downloads your account's history (a few seconds for most; about half a minute for a big one); after that, only what's new.

## Privacy

The tool talks only to Things Cloud (`cloud.culturedcode.com`), with your account. No analytics, no other services. Your password and Things Cloud's key for your account are stored encrypted with the phone's Android Keystore, in the tool's private storage; nothing else leaves the phone.

## How sync works

- Things Cloud keeps an account as a history of changes. The tool reads it (all of it the first time, then just what's new), replays it to rebuild your to-dos, and adds a change to it for each one you make.
- Each change made on the phone is a `Change` (one class per kind: add, complete, edit, reorder, add heading…) in a saved queue, shown at once on top of the last fetched state. A sync sends unsent changes in order, then fetches the account; once a fetch after a change shows it, it leaves the queue.
- Anything made on the phone (a to-do, heading, tag or checklist item) gets the id it will have in Things when it's made, so later changes can refer to it before it's sent, and sending it again after a lost reply doesn't add it twice.
- Undo drops a change that hasn't been tried yet; once it may be in Things, the opposite change is sent.

## How it's checked

- **Unit tests** (`./gradlew :tool:testDebugUnitTest`): history replay, every change's written shape, the overlay, the sync engine against a fake Things Cloud, lists, reordering, storage and migrations.
- **Against the real Things Cloud** (`RealCloudTest`, with an account in `.env`, see `.env.example`): checks the account's history is still in the format the tool knows. With `THINGS_CLOUD_WRITE_TESTS=true`, it also makes every kind of change to a test to-do through the tool's own code and checks the rebuilt account shows it.
- **Against Things for Mac** (`MacCheckTest`, by hand now and then: `./gradlew :tool:testDebugUnitTest -PmacCheck`): makes every kind of change and waits for Things for Mac, signed in to the same account, to show each one as meant, reading its database read-only. About 5-25 minutes, depending on how quickly the Mac syncs.

Both real-world checks change only items titled "things-light test (safe to delete)", and clean up after themselves.

## Code layout

`tool/src/main/kotlin/com/trentcowden/things/`:

- `model/`: what the screens show (`Snapshot`, `Task`, `Heading`, `Tag`…), the changes made on the phone (`Change`), and errors
- `cloud/`: Things Cloud: the HTTP client, history replay, ids, rebuilding the account (`Snapshot.kt`), and turning each `Change` into what Things writes (`Writes.kt`). `ThingsCloud` ties them together
- `sync/`: `SyncEngine` (the queue and the round trip), `Overlay` (account + queued changes → what's shown; pure), `Sync` (when it runs), `Lists` (Things' lists, project sections, labels), `Reorder` (moving to-dos and headings)
- `notify/`: the home screen's \* and reminders (`Notices`, with the planning in `Reminders.kt`), and the entry point alerts arrive through
- `storage/`: versioned JSON files (the queue, the last state) and the Keystore-sealed account
- `screens/`: one file per screen, plus shared rows and pickers

## Building

Needs JDK 17 and 21 and the Android SDK (API 36). This repo is a fork of light-sdk; the tool is the `:tool` module.

```bash
./gradlew :tool:assembleDebug -DlightSdk.toolOnly=true      # build
./gradlew :tool:testDebugUnitTest -DlightSdk.toolOnly=true  # tests
adb install -r tool/build/outputs/apk/debug/tool-debug.apk   # sideload
```

For the LightOS emulator, switch `serverPackage` in `tool/lighttool.toml` and build with `-DlightSdk.allowAltServerPackage=true`.

## Credits

Unofficial, not affiliated with Cultured Code or The Light Phone, Inc. Things and Things Cloud are Cultured Code's. The Light SDK's original README is [here](https://github.com/lightphone/light-sdk#readme).
