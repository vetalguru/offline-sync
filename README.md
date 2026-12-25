# offline-sync

[![CI](https://github.com/vetalguru/offline-sync/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/vetalguru/offline-sync/actions/workflows/ci.yml)

Offline-first records for small apps: every device keeps everything in its
own SQLite, works without a network, and meets the others in a folder on a
NAS, or on the app's own server. A Kotlin library for Android and the JVM.

- **No server needed**: a folder is enough. Each device writes only its own
  files; nothing is locked, renamed or appended to.
- **Nothing is lost**: broken uploads, late listings, wrong clocks, copied
  databases and an unmounted share are expected and tested.
- **Encrypted** before it leaves the device, with a key that only the people
  have.
- **Folder or server**: the same records go either way, and can move from one
  to the other without doubles.

How it works and why: [docs/design.md](docs/design.md). What a storage must do:
[docs/storages.md](docs/storages.md). Moving an app onto it:
[docs/migration.md](docs/migration.md). Changes: [CHANGELOG.md](CHANGELOG.md).

## Modules

| Module | What | Needs |
|---|---|---|
| `core` | the store, merging, sync, encryption, a local folder as storage | Tink, kotlinx.serialization |
| `jdbc` | SQLite on a computer | sqlite-jdbc |
| `webdav` | a folder on a WebDAV server: a NAS, Nextcloud, Apache | OkHttp |
| `smb` | a network folder, SMB 2 and 3: a NAS, Windows, Samba | smbj, Bouncy Castle |
| `android` | the phone's SQLite, a folder from the system's picker | Android 9 or later |
| `testkit` | the tests every storage must pass | |

`go/` has what the servers of such apps share: accounts and device sign-ins,
password hashes, a brake on guessing them, an SQLite database with migrations,
nightly copies. The sync itself stays in each server, because that is where
the apps differ: one checks records of fixed kinds and takes photos, the other
decides two halves of an operation together.

## Use

```kotlin
val store = RecordStore(db, linked = setOf("tx"))
val home = store.space("home") ?: store.openSpace("home")

store.save(Draft(home.id, "event", id, body))          // at once, with no network
store.all(home.id, "event")

// The first device makes the space and shows the code; the others type it.
val secret = SpaceFolder.create(storage, home.id, app = "babylog")
showToPerson(secret.code)

val report = FolderSync(storage, store, home.id, secret).sync()   // off the main thread
```

## Build

```
./gradlew test
```

JDK 17 or later. The Android SDK is not needed, except for
`android-check/`, which runs everything on emulators in CI. `SYNC_SEEDS=5000` runs more
random histories, `SEED=42` repeats one. The tests against real servers are
skipped until one runs: `.github/scripts/webdav.sh` (Docker) and
`.github/scripts/samba.sh` (the samba package) start them and say how.

## License

[MIT](LICENSE)
