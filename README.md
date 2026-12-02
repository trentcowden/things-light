# Things for Light Phone

An unofficial [Things](https://culturedcode.com/things/) client for the Light Phone III. Built with the [Light SDK](https://github.com/lightphone/light-sdk).

It syncs with Things Cloud directly, so changes show up on your Mac and iPhone within moments. Things Cloud has no public API. This uses the same protocol Things does and writes each change the way Things would.

## Features

- Inbox, Today and This Evening, Upcoming, Anytime, Someday, and your projects grouped by area.
- Projects show their to-dos under their headings, in Things' order. Scheduled and Someday to-dos are under **Show later items**.
- Tap the circle to complete a to-do. Tap again within two seconds to undo.
- Open a to-do to change its title, notes, checklist, When, reminder, deadline or tags, move it, or delete it.
- New to-dos go into the project you're in, into Today if you're in Today, and otherwise into the Inbox.
- **EDIT** reorders to-dos and headings and lets you add, rename or delete headings.
- Reminders wake the phone and show the to-do until you press **OK**. They work without signal and without the tool open. Reminders you set here go to your other devices too.
- A `*` next to Things on the home screen while Today has to-dos. In **Settings** you can turn it off, or count only some projects and areas.
- Works offline. Changes made without signal are sent once it's back. Anything Things rejects is listed under **Problems**.
- Repeating to-dos are read-only until they come up, because completing the repeat itself would end it.
- Settings has your tags and which list the tool opens to.

## Screenshots

<img src="screenshots/1-lists.png" width="240" alt="Inbox, Today, Upcoming, Anytime and Someday" /> <img src="screenshots/2-project.png" width="240" alt="A project with headings" /> <img src="screenshots/3-todo.png" width="240" alt="A to-do with notes and a checklist" /> <img src="screenshots/4-reminder.png" width="240" alt="A to-do's When, Reminder and Deadline" />

## Installing

Side-load only for now. Things isn't in Light's Tool Library yet.

Turn on USB debugging in Android's own settings (**Developer options → USB debugging**), not LightOS's. Then download the APK from [Releases](../../releases) and either drop it on [Light Phone Manager](https://github.com/greghare/light-phone-manager), or run:

```sh
adb install -r things-*.apk
```

To update, install the new APK the same way. No need to uninstall first. Uninstalling deletes your sign-in and any changes that haven't synced yet.

## Setup

In Settings, enter your Things Cloud email and password. The first sync downloads your account's history, which takes a few seconds (up to half a minute for a big account). After that it only fetches what's new.

## Privacy

The tool only talks to Things Cloud (`cloud.culturedcode.com`). No analytics. Your password and Things Cloud key are encrypted with the Android Keystore.

## How sync works

Things Cloud stores an account as a history of changes. The tool downloads it, replays it to rebuild your lists, and adds to it for each change you make.

Changes made on the phone go into a saved queue and show right away. Each sync sends what's queued, then fetches. A change leaves the queue once a fetch shows it. Anything created on the phone gets its Things id up front, so later changes can refer to it before it's sent, and resending after a lost reply won't make a duplicate. Undoing a change that may already be in Things sends the opposite change.

It syncs when you open the tool, when you come back to it, after each change, and once a minute while it's on screen. It never syncs in the background.

## Development

The tool is the `:tool` module, in `tool/src/main/kotlin/com/trentcowden/things/`. Everything else is the upstream Light SDK. Leave it alone.

Needs JDK 17 and 21 and the Android SDK (API 36).

```bash
./gradlew :tool:assembleDebug -DlightSdk.toolOnly=true      # build
./gradlew :tool:testDebugUnitTest -DlightSdk.toolOnly=true  # test
./gradlew :tool:assembleRelease -DlightSdk.toolOnly=true    # release APK
adb install -r tool/build/outputs/apk/debug/tool-debug.apk   # sideload
```

For the LightOS emulator, switch `serverPackage` in `tool/lighttool.toml` and build with `-DlightSdk.allowAltServerPackage=true`.

### Code

- `cloud/`: Things Cloud client, history replay, and the writes for each change
- `model/`: the account's data and the `Change`s made on the phone
- `sync/`: the queue, the overlay of queued changes, Things' lists and reordering
- `notify/`: reminders and the home screen `*`
- `storage/`: versioned JSON files and the encrypted account
- `screens/`: one file per screen

### Testing

- **Unit tests**: history replay, the shape of every write, the overlay, the sync engine against a fake Things Cloud, lists, reordering, storage and migrations.
- **`RealCloudTest`**: checks a real account's history is still in a format the tool understands. Put credentials in `.env` (see `.env.example`). With `THINGS_CLOUD_WRITE_TESTS=true` it also makes every kind of change and checks the result.
- **`MacCheckTest`** (`./gradlew :tool:testDebugUnitTest -PmacCheck`): makes every kind of change and waits for Things for Mac, on the same account, to show each one. Takes 5 to 25 minutes.

The real-world tests only touch items titled "things-light test (safe to delete)" and clean up after themselves.

## Credits

Not affiliated with Cultured Code or The Light Phone, Inc. Things and Things Cloud belong to Cultured Code. The light-sdk's original README is [here](https://github.com/lightphone/light-sdk#readme).
