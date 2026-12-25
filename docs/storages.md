# What a storage must do

```kotlin
interface Storage {
    fun list(dir: String): List<Entry>      // empty when the folder is not there
    fun read(path: String): ByteArray       // StorageException.NotFound
    fun write(path: String, bytes: ByteArray) // makes the folders on the way
    fun delete(path: String)                // fine when it is already gone
}
```

Four calls, whole files, no rename, no lock, no "create only if absent".
`write` is always given a new name, except for repairing a broken photo. It
may fail half-way and leave a part behind; the reader's check finds that.

| | How | Notes |
|---|---|---|
| Local folder | `java.nio` | temporary file and rename; also fits folders kept by Syncthing |
| Android folder | the system's picker (SAF) | no rename |
| WebDAV | OkHttp: PROPFIND, GET, PUT, MKCOL, DELETE | Basic authentication; plain HTTP only when the app allows it |
| SMB 2/3 | smbj (Apache 2.0) | jcifs-ng is LGPL, which does not go well with an APK |
| Google Drive | not written yet | fits: listing by parent, upload by name. Drive allows two files with one name and a new file may show in the listing late; both are already dealt with. Needs an app registered with Google |

Errors say who can help: `Offline` (try later), `Denied` (sign-in or
permission, the person), `Full` (the person), `NotFound`, `Broken` (the rest).
