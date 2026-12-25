# Moving an app onto the library

For babylog and moneylog, the two apps it was made from. Both were tried on
copies: all of moneylog's tests of the store, the screens and the real server
pass on the library, and babylog's records make the round old table → library →
folder → real server → second phone without a loss or a double.

Do it in this order, each step its own release that works by itself:

1. the store: the library in place of the app's own tables, the server as before;
2. the folder: a new choice next to the server;
3. the server's shared code (`go/`), whenever it suits.

## 1. Take the library in

There is no package registry. A git submodule pins the exact commit, and
Gradle builds it with the app:

```
git submodule add https://github.com/vetalguru/offline-sync offline-sync
```

```kotlin
// settings.gradle.kts of the build that uses it
includeBuild("../offline-sync")

// build.gradle.kts
implementation("org.vetalguru.offlinesync:core")      // no version: it is the submodule's
implementation("org.vetalguru.offlinesync:android")   // or :jdbc on a computer
implementation("org.vetalguru.offlinesync:webdav")
implementation("org.vetalguru.offlinesync:smb")
```

- In CI: `actions/checkout` with `submodules: true`.
- The library is built with Kotlin 2.4.20. Where the Android Gradle plugin
  brings an older Kotlin, name the version as `android-check/build.gradle.kts` does.
- With `smb`, an APK needs
  `packaging.resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"`.
- R8 was not tried. Both apps ship without it today.
- In the server: `go get github.com/vetalguru/offline-sync/go@<commit>`.

## 2. The first start

The same for both apps, in one transaction (`RecordStore.together`, or the
app's own transaction around it):

1. `openSpace(role, id)`, with the id the app has already, if it has one;
2. `load(records)` with everything in the old tables, **deleted records too**,
   with their `updated_at` and `device_id` as they are;
3. compare: every record that is not deleted is there with the same body;
   throw if not, and the old tables stay as they were;
4. only then drop or stop using the old tables.

What the server had seen is not carried over. The first sync sends everything
once more and reads everything once; the server finds equal versions and
changes nothing.

Before the first start on real data the app writes its usual copy in a file.

`load` gives the records their old stamps. After that the app does not set
`updated_at` or `device_id` itself: `save(Draft(...))` does, and returns the
record with its stamp.

## 3. moneylog

| Now | With the library |
|---|---|
| `books` | `openSpace(kind.name, id)` |
| `records`, `pending`, `cursor` | the library's tables |
| `Store.save`, `saveAll`, `delete`, `restore` | `records.save(drafts)`, `linked = setOf("tx")`: a half that is not given any more is deleted by the library |
| `start(starter)` | `seed(drafts, by = "starter")` |
| `adopt(books)` | `moveSpace(role, to, editId, edit)` for each book |
| `SyncEngine` | `ServerSync` over a `SyncServer` that calls `ApiClient.sync` |
| `forgetServer` | not needed: each server and login has a name of its own |
| `pendingCount` | `ServerSync.unsent` |
| `AndroidDb`, `JdbcDb`, `Db` | the library's |

Points that are easy to miss:

- **Another person's operation.** In a folder a device also has the family's
  half of what someone else paid. The server takes a half only together with
  the other one, so the `SyncServer` leaves out a `tx` whose `pair` is a book
  that is not open here. That person's own device sends it.
- **An edit of such an operation** throws `UnseenPartException`: show it as
  read-only.
- **One code per person.** Each book has a code of its own. Keep the family's
  as a setting in the person's own book (`folder-family`; the server allows
  no dots in an id). Then a person's second device needs only that person's
  code, and the other member of the family gets only the family's.
- **Look first, join after.** On the second device read that setting with
  `SpaceFolder.look`, give both books their ids with `moveSpace`, and only
  then make the first sync. The other way round, operations made here before
  would go out naming a family book that nobody has.
- `RecordStore.onChange` names the records to read again. It may come from the
  sync's thread.

## 4. babylog

One space, `openSpace("home")`; kinds `child`, `event`, `contact`, `photo`;
nothing linked. The body is the API's JSON without `id`, `device_id`,
`updated_at`, `deleted`, `server_seq`, `author_user_id` and `uploaded`.

- **Room stays.** The library's tables live in the same database, through
  `SupportDb` (copy it from `android-check/`) on
  `db.openHelper.writableDatabase`. Room does not mind tables it does not know.
  No Room migration is needed for them; the entities stay version 3.
- **The screens stay.** A `Projection` writes the changed records into Room's
  tables in the same transaction: `put` is an upsert by kind (deleted ones
  too, as today), `remove` deletes the rows. It needs plain functions in the
  DAO next to the `suspend` ones. `pending` and `sync_state` are no longer
  read; drop them in a later version.
- **Writing.** `LocalStore.save…` checks the rules, then
  `store.save(record.draft())`. `Recorder` stops setting the time and the device.
- **Threads.** The library blocks: call it on `Dispatchers.IO`.
- **`uploaded`** belongs to the server, not to the record: the projection
  keeps the column as it is while the photo's `sha256` stays the same, and the
  `SyncServer` marks the photos that the server says it holds.
- **Photo files**: with a folder, `Blobs` over `PhotoFiles`; with a server, as
  today, after the sync.
- **Joining.** The second phone calls `SpaceFolder.find`, `moveSpace("home", id)`,
  then syncs.
- **One phone, one child, entered twice** before the phones met: two records,
  as today with a server; the app's own merge of children deals with it.
- **`AutoBackup`** can stay as it is. `AutoCopy` in the library is the same
  thing for a new app.

## 5. The folder in the settings

The person chooses one: nothing, a server, or a folder. Two at once are only
for moving from one to the other; to move, connect the new one, sync every
device, then disconnect the old one with `forget()`.

- Ask for: WebDAV address or SMB host, share and folder; user; password. Best
  is a user of the NAS that can open this folder and nothing else.
- First device: `SpaceFolder.create`, show `secret.code` and ask to keep it
  somewhere other than the phone and the NAS. Let it be shown again later.
- Next devices: `SpaceSecret.parse` (null: a typing error), `SpaceFolder.find`
  (null: this folder has no space with that code).
- Keep the password and the code where the app keeps its server token, and out
  of the system's backups and the log.
- Plain `http://` and SMB only make sense in the home network or a VPN. The
  records are encrypted anyway, the password of `http://` is not.

Sync when the app opens, some seconds after a change, and from WorkManager
every 15 minutes or more with a network; one `FolderSync` object for a space.

| What comes | Say or do |
|---|---|
| `StorageException.Offline` | nothing: try later |
| `Denied`, `Full` | tell the person |
| `SpaceMissingException` | "the folder is empty or not mounted"; nothing was changed. Only on the person's word `create` again with the same secret |
| `WrongKeyException` | the code is of another space |
| `NewerFormatException` | "update the app" |
| `report.broken` stays for days | show the file names |
| `report.clockSkewMs` over 5 minutes | "check the clock" |
| `store.conflicts()` | a quiet list: "changed on two devices at once", with the version that lost |

## 6. The servers

`go/` replaces the files that the two servers have in common: accounts and
tokens, password hashes, the sign-in limiter, opening and migrating SQLite,
nightly copies. The tables stay, so nothing happens to the data. The sync
stays in each server.

## 7. Check before the release

- A database of the released version, with deleted records and a photo, opens
  in the new one, and a copy in a file made before and after is the same.
- The same database with the update killed in the middle of the first start.
- Old version on one device, new one on the other, one server between them.
- Two devices with records of their own meet in a folder; then in a server.
- The folder is taken away, comes back empty, comes back whole.
