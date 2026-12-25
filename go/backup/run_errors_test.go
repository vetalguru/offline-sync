package backup

import (
	"context"
	"errors"
	"os"
	"path/filepath"
	"testing"
	"time"

	"github.com/vetalguru/offline-sync/go/sqlitedb"
)

var steps = []string{`CREATE TABLE homes (name TEXT NOT NULL);`}

func openStore(t *testing.T) *sqlitedb.DB {
	t.Helper()
	st, err := sqlitedb.Open(context.Background(), filepath.Join(t.TempDir(), "app.db"), steps)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { st.Close() })
	return st
}

func TestRunErrors(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	at := time.Date(2026, 12, 23, 1, 30, 0, 0, time.UTC)

	if _, err := Run(ctx, "app", st, t.TempDir(), 0, at); err == nil {
		t.Fatal("keep 0: no error")
	}

	// The backup directory can't be created under a file.
	file := filepath.Join(t.TempDir(), "file")
	if err := os.WriteFile(file, nil, 0o600); err != nil {
		t.Fatal(err)
	}
	if _, err := Run(ctx, "app", st, filepath.Join(file, "backups"), 7, at); err == nil {
		t.Fatal("dir under a file: no error")
	}

	// Two runs in the same second: the second refuses and keeps the first copy.
	dir := t.TempDir()
	first, err := Run(ctx, "app", st, dir, 7, at)
	if err != nil {
		t.Fatal(err)
	}
	if _, err := Run(ctx, "app", st, dir, 7, at); !errors.Is(err, os.ErrExist) {
		t.Fatalf("second run at the same time: %v, want os.ErrExist", err)
	}
	fi, err := os.Stat(first.Path)
	if err != nil || fi.Size() != first.Size {
		t.Fatalf("first copy changed: %v, size %v want %d", err, fi, first.Size)
	}

	// A closed store: the copy fails and nothing is left in the directory.
	closed := openStore(t)
	closed.Close()
	empty := t.TempDir()
	if _, err := Run(ctx, "app", closed, empty, 7, at); err == nil {
		t.Fatal("closed store: no error")
	}
	if got := list(t, empty); len(got) != 0 {
		t.Fatalf("failed run left %q", got)
	}
}

// A copy is a working database: it opens at the latest schema with the data.
func TestBackupRestores(t *testing.T) {
	ctx := context.Background()
	st := openStore(t)
	if _, err := st.Exec(`INSERT INTO homes (name) VALUES ('Home')`); err != nil {
		t.Fatal(err)
	}
	res, err := Run(ctx, "app", st, t.TempDir(), 7, time.Now())
	if err != nil {
		t.Fatal(err)
	}
	copyDB, err := sqlitedb.Open(ctx, res.Path, steps)
	if err != nil {
		t.Fatalf("open the copy: %v", err)
	}
	defer copyDB.Close()
	if v, err := copyDB.SchemaVersion(ctx); err != nil || v != copyDB.LatestSchemaVersion() {
		t.Fatalf("copy schema %d, %v; want %d", v, err, copyDB.LatestSchemaVersion())
	}
	var name string
	if err := copyDB.QueryRow(`SELECT name FROM homes`).Scan(&name); err != nil || name != "Home" {
		t.Fatalf("the copy holds %q, %v", name, err)
	}
	fi, err := os.Stat(res.Path)
	if err != nil {
		t.Fatal(err)
	}
	if perm := fi.Mode().Perm(); perm != 0o600 {
		t.Fatalf("copy mode %o, want 600", perm)
	}
}

func TestClockString(t *testing.T) {
	for _, c := range []struct {
		in   Clock
		want string
	}{{Clock{3, 5}, "03:05"}, {Clock{23, 59}, "23:59"}, {Clock{0, 0}, "00:00"}} {
		if got := c.in.String(); got != c.want {
			t.Errorf("%+v.String() = %q, want %q", c.in, got, c.want)
		}
		back, err := ParseClock(c.want)
		if err != nil || back != c.in {
			t.Errorf("ParseClock(%q) = %+v, %v", c.want, back, err)
		}
	}
}
