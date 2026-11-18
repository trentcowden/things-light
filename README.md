# Things for Light Phone

A calm [Things](https://culturedcode.com/things/) companion for the Light Phone III, built with the [light-sdk](https://github.com/lightphone/light-sdk). See today's to-dos, tick them off, and jot down new ones, with or without signal.

Things has no sync API, so this talks to a small relay (things-sync) that a Mac keeps up to date: the Mac pushes a snapshot of open to-dos and applies the changes made on the phone.

## Features

- Opens to a **project** (Personal under Trent by default; Settings → **Start in**). The menu (☰, or tap the title) lists every project, grouped by area as in Things' sidebar
- A project shows its open to-dos in Things' order, grouped by heading. Scheduled and Someday to-dos are hidden behind a quiet **Show later items**, as in Things
- Repeating to-dos show when they next come up and can't be completed from the phone (that would end the repeat)
- **Tap the circle to complete a to-do**; it stays crossed out for two seconds (tap again to undo), then goes, as in Things. **Tap the to-do itself to open it** and edit its title, notes or when (Today, This Evening, a day this week, Anytime, Someday)
- **Add**: type a title and SAVE; it's filed in the project on screen
- Changes show at once, before the Mac has made them. The Mac is often asleep; they wait on the relay and apply when it wakes
- **Works offline**: the last state is kept on the phone, and changes made without signal are sent when it's back
- A quiet line at the bottom when something's worth knowing: "Offline · 2 changes waiting", "Mac last synced 3 h ago". Changes the Mac couldn't make are listed under **Problems**, with the reason, so nothing vanishes silently
- No background activity: it refreshes when opened, when you come back to it, and after a change (checking every 15 s for a few minutes while a change is waiting on the Mac and the tool is on screen)

## Setup

Settings → **Token**: enter the phone token (`~/.config/things-sync/phone-token` on the Mac). The server defaults to `https://todos.trentcowden.com`; change it under **Server**.

## Privacy

The tool talks only to the relay you set. No analytics, no other services. The token is stored encrypted with the phone's Android Keystore, in the tool's private storage.

## How sync works

- Each change (add, complete, uncomplete, update) is an op with an id made on the phone (`POST /api/ops`), so resending after a dropped connection is safe.
- What's shown = the relay's snapshot with every op not reflected in it yet applied on top (the phone's own queue, plus any the relay lists). An op leaves the phone's queue once the relay acknowledged it and a later fetch no longer lists it, i.e. the snapshot includes it.
- Undo cancels a change: if it was never sent it's dropped; if the relay has it and the Mac hasn't applied it, it's deleted there (`DELETE /api/ops/<id>`); if the Mac already applied it, the opposite op is sent.

## Code layout

`tool/src/main/kotlin/com/trentcowden/things/`:

- `api/`: the relay client and its JSON models
- `storage/`: versioned JSON files (the op queue, the last state) and the Keystore-sealed config
- `sync/`: `Overlay` (snapshot + ops → what's shown; pure), `SyncEngine` (the queue and the round trip), `Sync` (when it runs), `Lists` (project sections, later items, labels, status line)
- `screens/`: the project screen, menu, to-do (edit), when picker, add, problems, settings

## Building

Needs JDK 17 and 21 and the Android SDK (API 36). This repo is a fork of light-sdk; the tool is the `:tool` module.

```bash
./gradlew :tool:assembleDebug -DlightSdk.toolOnly=true      # build
./gradlew :tool:testDebugUnitTest -DlightSdk.toolOnly=true  # unit tests (overlay, sync engine against a fake relay, API client, storage)
adb install -r tool/build/outputs/apk/debug/tool-debug.apk   # sideload
```

A read-only check against the real relay (GET /api/state only): `THINGS_REAL_RELAY=1 ./gradlew :tool:testDebugUnitTest -DlightSdk.toolOnly=true --tests '*RealRelayTest*'`.

For the LightOS emulator, switch `serverPackage` in `tool/lighttool.toml` and build with `-DlightSdk.allowAltServerPackage=true`.

## Credits

Unofficial, not affiliated with Cultured Code or The Light Phone, Inc. The Light SDK's original README is [here](https://github.com/lightphone/light-sdk#readme).
