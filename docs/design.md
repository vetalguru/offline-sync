# How it works

Several devices keep the same records. Each works on its own, without a
network, and they meet in a folder on a network storage or through an app's
own server. This page is the contract: the format of the folder, the rules
of merging, and what happens when something breaks.

## Words

- **Record**: a JSON body with a kind and an id, in a space. The app gives
  the kinds their meaning (`event`, `tx`); the library only keeps, sends and
  merges them. A kind or a field that a version does not know is kept.
- **Space**: a set of records shared by the same people, with its own key.
  babylog has one, moneylog two: the person's book and the family's.
- **Version** of a record: its body, `updated_at` (ms), `device_id` and
  whether it is deleted.
- **Remote**: where a device exchanges records: a folder or a server.
- **Stream**: the files that one installation writes to a folder.

## On the device

Everything is written to the app's own SQLite first, in one transaction:
the records, what each remote has not seen, and how far each was read. The
library reaches SQLite through a small `Db` interface, so its tables live in
the app's database and take part in the app's transactions. An app with
tables of its own (babylog's Room) keeps them as a projection, updated in the
same transaction.

Every write gets the next local number `seq` and remembers the remote it
came from. What a remote has not seen is `seq > sent` and "did not come from
there". So a record from a server goes on to a folder and the other way
round, nothing is echoed, and a change made while a sync runs waits for the
next one.

## Which version wins

The later `updated_at`; on a tie the larger `device_id`; on a tie of both
(starting records with fixed stamps) the larger body as text. This is the
order both apps' servers use, and it does not depend on the order of
arrival: devices with the same versions show the same records.

- **Clock behind**: a change is stamped `max(now, stamp of what it replaces
  + 1)`, so an edit always beats the version it was made from.
- **Clock ahead**: the same rule lets any later edit beat a version "from the
  future". The difference between the device's clock and the storage's is in
  the sync report, for the app to show. Servers refuse stamps too far ahead,
  so before a push to a server such records get the current time.
- **Two edits at once**: the later one stays. The other one is not lost
  silently: a version carries `base`, the stamp it was made from, and a
  version that lost to one that had not seen it (`base < loser < winner`) is
  kept in the device's list of conflicts. The list never holds an ordinary
  replaced version; it can miss one when the winner was edited again before
  the two met.
- **Deletion** is a version with `deleted`, and is never removed: a device
  that was off for a year must not bring a record back.

### Operations in two spaces

A moneylog operation can have a half in the person's book and a half in the
family's, with one id. For kinds declared as linked, all parts written by one
change share a stamp and list their spaces in `parts`, and the operation is
one value: the newest *complete* version wins whole.

- A version whose other part has not arrived yet waits aside; the earlier
  complete one stays visible.
  If the author's device is lost between writing the two spaces, it waits
  until somebody changes the operation again; the sync report has the number
  of waiting parts.
- A part of an older version that the winner did not write is deleted, with
  the winner's stamp, so that people who see only that space agree.
- An operation with a part in a space that is not open here can be read but
  not changed: nobody can replace a half they do not see.

## The folder

```
<root>/<space id>/space.json            format, version, app, a check of the key
<root>/<space id>/log/<file>            changes and snapshots of all streams
<root>/<space id>/blobs/<name>          photo files
```

One flat `log` folder: a single listing shows everything new. File names:

```
<stream>-<first>-<last>-<random>.chg    changes numbered first..last
<stream>-<last>-<random>.snp            everything the device knew at last
```

`stream` is 16 and `random` 8 lower-case hex digits; the numbers are
decimal, 1 to 18 digits. Names that do not match are ignored: temporary files,
"conflicted copy", `@Recycle`.

A device writes only files of its own stream, each once, under a new name.
Nothing is ever appended, replaced or locked, so the storage needs no atomic
rename, no locks and no exclusive create: WebDAV, SMB and Google Drive all
do.

A file is:

```
"OSYN" 0x01 | 12-byte nonce | AES-256-GCM(gzip(lines)) | 16-byte tag
```

with `offline-sync/1/<space id>/<file name>` as associated data, so a file
cannot be passed off as another one. The lines are JSON: a header with the
number of records, then one record per line.

```json
{"v":1,"space":"…","stream":"…","device":"…","first":5,"last":9,"count":2}
{"kind":"event","id":"…","updated_at":1766656800000,"device_id":"…","body":{…}}
{"kind":"tx","id":"…","updated_at":…,"device_id":"…","deleted":true,"base_at":…,"base_by":"…","parts":["…","…"],"body":{…}}
```

`testdata/` holds a sample with its key, for readers in other languages.

### One sync

1. List `log`.
2. Check the own files (below).
3. Read every file not read before, each in a transaction together with the
   mark that it was read. Order does not matter.
4. Write the changes the folder has not seen as one new file.
5. Compact, if there is enough to compact.
6. Exchange photo files.

An interruption anywhere leaves whole steps done; the next sync goes on.

### Snapshots and compaction

When a stream has 32 change files, or 1000 changes wait at once, the device
writes a snapshot: every record of the space it knows, whoever made it. Once
the listing shows the snapshot with the right size, and not before, the
device deletes its own files that it covers.

A reader that is past a snapshot's number skips it. One that finds a gap (a
new device, or one that was away while files were compacted) reads it. As a
snapshot holds everything its author knew, the space survives the loss of any
other device's files.

### What breaks, and what then

| What | Then |
|---|---|
| The upload breaks off, half a file stays | The reader's check fails, the file counts as not there yet and is tried again. The author sees the wrong size, deletes it and writes a snapshot. |
| The answer is lost, the file is there | The author wrote down the name before the upload and finds it in the next listing. |
| A listing misses a new file for a while | The author waits ten minutes before it takes an own file for lost; readers see it next time. |
| A file vanishes between listing and reading | It was compacted: the next sync reads the snapshot. |
| Own files are gone | The device starts a new stream with a snapshot. |
| The app's database was rolled back or copied to a second phone | The device finds files of its stream it does not know, and starts a new stream. Files have random names, so two copies never overwrite each other, and readers go by names, not only by numbers. |
| The whole folder looks empty (share not mounted, wrong path) | `space.json` is missing: the sync stops and changes nothing. Only the person can say "start it again here". |
| A file or folder of a newer version | The sync stops with "update the app" and writes nothing. |

### Photo files

A record names a photo by its SHA-256 and size. In the folder its name is an
keyed hash (HKDF-SHA256) of that hash, so the storage cannot test which photo it is. The size
shows a broken upload, and any device that has the photo repairs it. A photo
is deleted from the folder when the record that names it has been deleted for
30 days and no other record names it. Files nobody here knows are left alone:
their record may still be on its way.

## The key

Everything in the folder is encrypted, on the own NAS too: one way to work,
nothing to choose, and a folder that moves to a cloud later is already safe.

A space has a random 128-bit secret, shown as a code of 7 groups of 4
characters (Crockford base32, with a check against typing errors). It is
random, not a password, so there is nothing to guess and no slow key
derivation. HKDF-SHA256 makes from it the file key and the key for photo
names. AES-256-GCM and HKDF come from [Tink](https://developers.google.com/tink);
the library adds no cryptography of its own.

- **A new device**: point it at the folder and give the code (typed, or as a
  QR code from the first device). The code finds its space in the folder by
  the check in `space.json`.
- **The code is lost**: any device that is connected shows it again. When
  the code and all devices are lost, the folder cannot be read by anyone;
  the plain copy in a file (below) is the way back.
- **A lost phone** still knows the code. Start a new space from another
  device (a new code) and delete the old folder.

The storage sees sizes, times, the number of installations and the app's
name; not the records, the photos or their hashes.

## Folder or server

Both are remotes of the same records, with ids and stamps that never change,
so moving from one to the other sends everything once and makes no doubles.
Use one at a time; both at once only while moving.

A device that has records of its own takes over the id of the space it
joins, before the first sync (`moveSpace`), as moneylog does today.

## The copy in a file

The folder is encrypted and made for the library. The automatic copy is for
people: the app's own readable file, written into a folder on the device when
the records changed, a new file each time, the newest ten kept. It is a copy,
not a way to sync.

## Versions

`space.json` and every file carry a format version. Adding a field that
readers may ignore keeps it; anything else raises it, and an app that meets a
higher one stops before it writes.

## Does it fit both apps

| | babylog | moneylog |
|---|---|---|
| Spaces | one | own book, family book |
| Kinds | `child`, `event`, `contact`, `photo` | `tx` (linked), `account`, `category`, `person`, `setting` |
| Files | photos, by SHA-256 as today | none |
| Order of versions | the same | the same |
| Fixed starting records | none | same id and stamp on every device |
| What the server decides | a record at a time | both halves together |
| Differs from the server | nothing | an operation whose other half one cannot see is read-only; the server refuses most such edits already |

## NAS notes (QNAP QTS)

From QNAP's manual for QTS 5.1:

- **WebDAV** is off until enabled in Control Panel > Network & File Services >
  Win/Mac/NFS/WebDAV, and can use ports of its own. It follows either the
  shared folder's permissions or separate WebDAV permissions; with the second
  choice a user who can use the share over SMB may still get 403 here.
- **SMB**: the lowest and highest version and signing are settings. Signing can
  be enforced, so the client always offers it. The library speaks SMB 2 and 3
  only. "Veto files" can hide names; these are plain hex.
- Not checked on a real NAS yet.
