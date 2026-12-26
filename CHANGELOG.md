# Changelog

All notable changes, newest first. The format follows
[Keep a Changelog](https://keepachangelog.com/en/1.1.0/), versions follow
[SemVer](https://semver.org/).

## [Unreleased]

## [0.1.1] - 2026-12-26

### Fixed

- `load` also takes in a part of a linked operation that was deleted before the
  operation's last change. Without it a server that still had the part refused
  the next sync. Nothing that is shown was ever missing.

## [0.1.0] - 2026-12-25

### Added

- The design: the format of the shared folder, the rules of merging, the key,
  and what happens when something breaks.
- The store on a device: records in the app's own SQLite, changes made as one,
  operations with parts in two spaces, a list of changes that lost to others.
- Sync through a folder: encrypted change files and snapshots of each device,
  photo files, recovery from broken uploads, lost files and copied databases.
- Sync with an app's own server through a small interface.
- Folders on WebDAV servers, tested with Apache and Nextcloud.
- Network folders over SMB 2 and 3, tested with Samba: plain, signed and
  encrypted.
- Android: the phone's SQLite and folders picked in the system's picker, tested
  on Android 9 and 15.
- `go/`: accounts, password hashes, a sign-in limiter, SQLite with migrations
  and backups for the apps' servers.
- The automatic readable copy in a folder on the device.
- How to move babylog and moneylog onto it: docs/migration.md.
