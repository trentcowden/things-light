# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A [Things](https://culturedcode.com/things/) client for the Light Phone III. The repo is a **fork of light-sdk**. Our code is the `:tool` module (`tool/`, package `com.trentcowden.things`). Everything else (`sdk/`, `plugin/`, `builder/`, `signer/`, `examples/`, `docs/`, `lint-rules/`) is upstream light-sdk. Leave it alone unless the task is about the SDK. Upstream releases are merged in from time to time (e.g. "Merge upstream light-sdk 0.2.12").

Things Cloud has no public API. The tool speaks the private protocol that Things itself uses, and it must write every change **in exactly the shape Things for Mac/iPhone writes it**. If a write is malformed, it can corrupt the user's real account on all their devices. Treat changes to `cloud/Writes.kt` and `cloud/History.kt` with that in mind.

## Commands

Always pass `-DlightSdk.toolOnly=true`. It configures only `:tool` and the SDK modules it needs, which skips the server/emulator/examples. You need JDK 17 + 21 and Android SDK API 36.

```bash
./gradlew :tool:assembleDebug -DlightSdk.toolOnly=true        # build
./gradlew :tool:testDebugUnitTest -DlightSdk.toolOnly=true    # all unit tests
./gradlew :tool:testDebugUnitTest -DlightSdk.toolOnly=true --tests '*.OverlayTest'          # one class
./gradlew :tool:testDebugUnitTest -DlightSdk.toolOnly=true --tests '*.OverlayTest.someName' # one test
./gradlew :tool:lintDebug -DlightSdk.toolOnly=true            # lint (RestrictedApi is an error)
adb install -r tool/build/outputs/apk/debug/tool-debug.apk     # sideload
./gradlew :tool:uploadTool -Pdevice.ip=… -Pdevice.token=<hex key>  # push to a device's Tool Manager
```

CI (`.github/workflows/tool.yml`) runs test + lintDebug + assembleDebug. Light's own release workflows were removed because they don't work in a fork.

Tests run as plain JVM tests (`unitTests.isReturnDefaultValues = true`, so `android.*` calls become no-ops). Pure logic belongs in `sync/`, `cloud/` and `notify/Reminders.kt` so it can be tested there.

### Real-world checks (opt-in)

- `RealCloudTest` reads `THINGS_CLOUD_EMAIL`/`THINGS_CLOUD_PASSWORD` from the repo-root `.env` (git-ignored; see `.env.example`). Gradle loads `.env` into the test environment. Without it, the test is skipped via `assumeTrue`. It checks that the account's history is still in a format we understand. With `THINGS_CLOUD_WRITE_TESTS=true` it also round-trips every kind of change against the real account.
- `MacCheckTest` is run by hand with `./gradlew :tool:testDebugUnitTest -PmacCheck`, which runs only that test. It makes every kind of change, then waits for Things for Mac on this machine to show each one, reading its SQLite database read-only. It takes about 5–25 minutes.
- Both checks touch only items titled `things-light test (safe to delete)` and clean up after themselves. Keep that invariant in any new real-world test.
- If you add a new `Change` kind or change how one is written, extend `RealCloudTest`/`MacCheckTest` as well as the unit tests.

## Architecture

Data flows in one direction: **Things Cloud history → `Snapshot` → overlay of queued `Change`s → screens**.

- **`cloud/`**: Things Cloud stores an account as an append-only history of items. `CloudClient` handles HTTP. `History.kt` replays the history, and `Snapshot.kt` rebuilds the account from it. `Writes.kt` turns each `Change` into the history items Things writes. `Ids.kt` derives ids deterministically. `ThingsCloud` ties these together and implements `sync/Backend`. The first sync downloads the full history; later syncs fetch only new items (cached by `FileHistoryStore`).
- **`model/Change.kt`**: a sealed, `@Serializable` interface with one class per kind of phone-side change (Add, Complete, Edit, Reorder, headings, tags, checklist…). These are **persisted in the on-disk queue**, so `@SerialName`s and fields are a storage format. Renaming or removing them needs a migration.
- **Deterministic ids**: anything created on the phone gets its final Things id when it is made (`Ids.forOp`). That lets later queued changes refer to it before it is sent, and makes resends idempotent (`Backend.send(id, change)` must be safe to repeat after a lost reply).
- **`sync/SyncEngine`**: holds the queue. Changes are enqueued and saved immediately; queue edits use a plain lock and never wait on the network. `sync()` (one at a time) sends unsent changes in order, then fetches. A change leaves the queue once a fetch shows it. Rejected changes go to "Problems" and are never silently dropped. Undo removes a change that hasn't been tried yet; once a change may already be in Things, undo sends the opposite change instead.
- **`sync/Overlay.kt`**: a **pure** function `overlay(snapshot, queue, today)` that produces what the screens show. Every new `Change` kind needs handling in `Writes.kt` (what Things stores) *and* `Overlay.kt` (what's shown before the fetch confirms it), and the two must agree.
- **`sync/Lists.kt` / `Reorder.kt`**: Things' list semantics (Today/Evening, Upcoming, Anytime, Someday, sidebar grouping by area, project sections under headings, "later" items) and position arithmetic for moves. `Sync.kt` decides when syncing runs: on open, on resume, after a change, and every minute while on screen. There is no background sync.
- **`storage/`**: `VersionedJsonFile` stores `{"version": n, "data": …}` with atomic writes. When you change a persisted shape, bump the version and add a `migrate` step so data already on users' phones survives. Data from a newer version is ignored, not misread. Credentials and Things Cloud's key are sealed with the Android Keystore (`TokenCipher`).
- **`notify/`**: `ThingsEntryPoint` (`@EntryPoint`) is where Light alerts arrive. `Reminders.kt` is pure planning and reconciliation of Things reminders into phone alarms. `Notices` handles alarms and the home-screen `*` shown while Today has to-dos.
- **`screens/`**: Compose UI on the light-sdk, one file per screen. Screens read `SyncView` and enqueue `Change`s; they never talk to the cloud directly.

Tool metadata (id, label, version, permissions, `capabilities = ["alerts"]`) lives in `tool/lighttool.toml`. For the LightOS emulator, switch `serverPackage` there and build with `-DlightSdk.allowAltServerPackage=true`.

## Conventions

- Match Things' behaviour and vocabulary (to-do, heading, area, When, Someday, This Evening, Trash). Where Things does something a particular way, do it the same way. Repeating to-dos are read-only on purpose: completing the template would end the repeat.
- Keep the code style and the user-facing copy in the README's style: short, plain sentences, quiet UI, nothing that pushes people to check back often. Light's `TOOL_GUIDELINES.md` applies here: no analytics, no data leaves the device except to `cloud.culturedcode.com`.
- Update the README's Features / How sync works sections when you change behaviour there.
