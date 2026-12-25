package backup

import (
	"context"
	"os"
	"path/filepath"
	"reflect"
	"sort"
	"testing"
	"time"

	"github.com/vetalguru/offline-sync/go/sqlitedb"
)

func TestName(t *testing.T) {
	kyiv, err := time.LoadLocation("Europe/Kyiv")
	if err != nil {
		t.Fatal(err)
	}
	// The name is always in UTC, whatever the clock's zone.
	at := time.Date(2026, 12, 23, 3, 30, 5, 999_000_000, kyiv)
	if got, want := Name("app", at), "app-20261223T013005Z.db"; got != want {
		t.Fatalf("Name = %q, want %q", got, want)
	}
}

func touch(t *testing.T, dir string, names ...string) {
	t.Helper()
	for _, n := range names {
		if err := os.WriteFile(filepath.Join(dir, n), []byte("x"), 0o600); err != nil {
			t.Fatal(err)
		}
	}
}

func list(t *testing.T, dir string) []string {
	t.Helper()
	es, err := os.ReadDir(dir)
	if err != nil {
		t.Fatal(err)
	}
	var names []string
	for _, e := range es {
		names = append(names, e.Name())
	}
	sort.Strings(names)
	return names
}

func TestRotateKeepsNewestAndLeavesOtherFiles(t *testing.T) {
	dir := t.TempDir()
	touch(t, dir,
		"app-20261220T013000Z.db",
		"app-20261221T013000Z.db",
		"app-20261222T013000Z.db",
		"app-20261223T013000Z.db",
		"app-20261219T013000Z.db.tmp", // unfinished copy: not ours to judge
		"app.db",                      // never touch a live database
		"notes.txt",
		"app-2026.db", // wrong pattern
	)
	removed, err := Rotate("app", dir, 2)
	if err != nil {
		t.Fatal(err)
	}
	if want := []string{"app-20261220T013000Z.db", "app-20261221T013000Z.db"}; !reflect.DeepEqual(removed, want) {
		t.Fatalf("removed %q, want %q", removed, want)
	}
	want := []string{
		"app-2026.db",
		"app-20261219T013000Z.db.tmp",
		"app-20261222T013000Z.db",
		"app-20261223T013000Z.db",
		"app.db",
		"notes.txt",
	}
	if got := list(t, dir); !reflect.DeepEqual(got, want) {
		t.Fatalf("left %q, want %q", got, want)
	}
}

func TestRotateFewerThanKeepRemovesNothing(t *testing.T) {
	dir := t.TempDir()
	touch(t, dir, "app-20261223T013000Z.db")
	removed, err := Rotate("app", dir, 14)
	if err != nil || len(removed) != 0 {
		t.Fatalf("removed %q, err %v; want nothing", removed, err)
	}
}

func TestRotateRejectsKeepBelowOne(t *testing.T) {
	if _, err := Rotate("app", t.TempDir(), 0); err == nil {
		t.Fatal("keep 0 accepted, want an error")
	}
}

func TestRunWritesCopyThenRotates(t *testing.T) {
	ctx := context.Background()
	st, err := sqlitedb.Open(ctx, filepath.Join(t.TempDir(), "app.db"), steps)
	if err != nil {
		t.Fatal(err)
	}
	defer st.Close()
	dir := filepath.Join(t.TempDir(), "backups") // created by Run
	at := time.Date(2026, 12, 23, 1, 30, 0, 0, time.UTC)

	for i := 0; i < 3; i++ {
		res, err := Run(ctx, "app", st, dir, 2, at.Add(time.Duration(i)*24*time.Hour))
		if err != nil {
			t.Fatal(err)
		}
		if res.Size <= 0 {
			t.Fatalf("run %d: size %d", i, res.Size)
		}
		wantPath := filepath.Join(dir, Name("app", at.Add(time.Duration(i)*24*time.Hour)))
		if res.Path != wantPath {
			t.Fatalf("run %d: path %q, want %q", i, res.Path, wantPath)
		}
		if i == 2 {
			if want := []string{"app-20261223T013000Z.db"}; !reflect.DeepEqual(res.Removed, want) {
				t.Fatalf("run 2 removed %q, want %q", res.Removed, want)
			}
		} else if len(res.Removed) != 0 {
			t.Fatalf("run %d removed %q, want nothing", i, res.Removed)
		}
	}
	if want := []string{"app-20261224T013000Z.db", "app-20261225T013000Z.db"}; !reflect.DeepEqual(list(t, dir), want) {
		t.Fatalf("dir has %q, want %q", list(t, dir), want)
	}
	fi, err := os.Stat(dir)
	if err != nil {
		t.Fatal(err)
	}
	if perm := fi.Mode().Perm(); perm != 0o750 {
		t.Fatalf("dir mode %o, want 750", perm)
	}
}

func TestNextRun(t *testing.T) {
	kyiv, err := time.LoadLocation("Europe/Kyiv")
	if err != nil {
		t.Fatal(err)
	}
	at := Clock{Hour: 3, Minute: 30}
	cases := []struct {
		name string
		now  time.Time
		want string // UTC
	}{
		{"later today", time.Date(2026, 12, 23, 1, 0, 0, 0, kyiv), "2026-12-23T01:30:00Z"}, // 03:30 EET = 01:30Z
		{"exactly now goes to tomorrow", time.Date(2026, 12, 23, 3, 30, 0, 0, kyiv), "2026-12-24T01:30:00Z"},
		{"after today's", time.Date(2026, 12, 23, 12, 0, 0, 0, kyiv), "2026-12-24T01:30:00Z"},
		{"before summer time", time.Date(2027, 3, 26, 12, 0, 0, 0, kyiv), "2027-03-27T01:30:00Z"},
		{"after summer time", time.Date(2027, 3, 28, 12, 0, 0, 0, kyiv), "2027-03-29T00:30:00Z"}, // 03:30 EEST
	}
	for _, c := range cases {
		got := NextRun(c.now, at).UTC().Format(time.RFC3339)
		if got != c.want {
			t.Errorf("%s: NextRun = %s, want %s", c.name, got, c.want)
		}
	}
}

func TestParseClock(t *testing.T) {
	good := map[string]Clock{"03:30": {3, 30}, "0:05": {0, 5}, "23:59": {23, 59}}
	for in, want := range good {
		got, err := ParseClock(in)
		if err != nil || got != want {
			t.Errorf("ParseClock(%q) = %v, %v; want %v", in, got, err, want)
		}
	}
	for _, in := range []string{"", "24:00", "3:60", "3", "03:30:00", "ab:cd", "-1:00", " 03:30"} {
		if _, err := ParseClock(in); err == nil {
			t.Errorf("ParseClock(%q) accepted, want an error", in)
		}
	}
}
