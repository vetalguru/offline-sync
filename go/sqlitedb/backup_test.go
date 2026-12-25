package sqlitedb

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"
)

func TestBackupToCopiesEverythingWhileOpen(t *testing.T) {
	ctx := context.Background()
	s, _ := openTemp(t)
	if _, err := s.Exec(`INSERT INTO homes (name) VALUES ('Home')`); err != nil {
		t.Fatal(err)
	}
	dst := filepath.Join(t.TempDir(), "copy.db")
	if err := s.BackupTo(ctx, dst); err != nil {
		t.Fatal(err)
	}
	// The database stays usable after the backup.
	if _, err := s.Exec(`INSERT INTO homes (name) VALUES ('Later')`); err != nil {
		t.Fatal(err)
	}
	fi, err := os.Stat(dst)
	if err != nil || fi.Mode().Perm() != 0o600 {
		t.Fatalf("copy: %v, %v; want mode 600", fi, err)
	}
	c, err := Open(ctx, dst, steps)
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	var check, names string
	if err := c.QueryRow(`PRAGMA integrity_check`).Scan(&check); err != nil || check != "ok" {
		t.Fatalf("integrity_check %q, %v", check, err)
	}
	if err := c.QueryRow(`SELECT group_concat(name) FROM homes`).Scan(&names); err != nil || names != "Home" {
		t.Fatalf("copy has %q, %v; want Home", names, err)
	}
	if v, _ := c.SchemaVersion(ctx); v != c.LatestSchemaVersion() {
		t.Fatalf("copy schema %d", v)
	}
	if _, err := os.Stat(dst + ".tmp"); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("temporary file left behind: %v", err)
	}
}

func TestBackupToRefusesToOverwrite(t *testing.T) {
	s, _ := openTemp(t)
	dst := filepath.Join(t.TempDir(), "copy.db")
	if err := os.WriteFile(dst, []byte("keep me"), 0o600); err != nil {
		t.Fatal(err)
	}
	err := s.BackupTo(context.Background(), dst)
	if !errors.Is(err, os.ErrExist) {
		t.Fatalf("err %v, want os.ErrExist", err)
	}
	b, _ := os.ReadFile(dst)
	if string(b) != "keep me" {
		t.Fatalf("existing file changed to %q", b)
	}
}

func TestBackupToErrors(t *testing.T) {
	ctx := context.Background()
	s, _ := openTemp(t)
	dir := t.TempDir()

	// A stale .tmp from a crash is replaced, and the copy still appears.
	path := filepath.Join(dir, "a.db")
	if err := os.WriteFile(path+".tmp", []byte("junk"), 0o600); err != nil {
		t.Fatal(err)
	}
	if err := s.BackupTo(ctx, path); err != nil {
		t.Fatalf("BackupTo over a stale .tmp: %v", err)
	}
	if _, err := os.Stat(path + ".tmp"); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf(".tmp left behind: %v", err)
	}

	// A .tmp that can't be removed (a non-empty directory) stops the backup.
	path = filepath.Join(dir, "b.db")
	if err := os.MkdirAll(filepath.Join(path+".tmp", "x"), 0o700); err != nil {
		t.Fatal(err)
	}
	if err := s.BackupTo(ctx, path); err == nil {
		t.Fatal("BackupTo with an unremovable .tmp: no error")
	}
	if _, err := os.Stat(path); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("a failed backup left %s: %v", path, err)
	}

	// A missing directory: VACUUM INTO fails, nothing is left.
	path = filepath.Join(dir, "missing", "c.db")
	if err := s.BackupTo(ctx, path); err == nil {
		t.Fatal("BackupTo into a missing directory: no error")
	}

	// A path whose parent is a file: Lstat fails with something other than not-exist.
	file := filepath.Join(dir, "file")
	if err := os.WriteFile(file, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	if err := s.BackupTo(ctx, filepath.Join(file, "d.db")); err == nil {
		t.Fatal("BackupTo under a file: no error")
	}
}
