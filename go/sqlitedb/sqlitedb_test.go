package sqlitedb

import (
	"context"
	"database/sql"
	"path/filepath"
	"sort"
	"strings"
	"testing"

	sqlite3 "modernc.org/sqlite/lib"
)

// Two steps, as an app has them.
var steps = []string{
	`CREATE TABLE homes (id INTEGER PRIMARY KEY, name TEXT NOT NULL);`,
	`CREATE TABLE people (id INTEGER PRIMARY KEY, home_id INTEGER NOT NULL REFERENCES homes(id));`,
}

func openTemp(t *testing.T) (*DB, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "app.db")
	s, err := Open(context.Background(), path, steps)
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { s.Close() })
	return s, path
}

func tables(t *testing.T, db *sql.DB) []string {
	t.Helper()
	rows, err := db.Query(`SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'`)
	if err != nil {
		t.Fatal(err)
	}
	defer rows.Close()
	var names []string
	for rows.Next() {
		var n string
		if err := rows.Scan(&n); err != nil {
			t.Fatal(err)
		}
		names = append(names, n)
	}
	sort.Strings(names)
	return names
}

func TestOpenCreatesLatestSchema(t *testing.T) {
	s, _ := openTemp(t)
	v, err := s.SchemaVersion(context.Background())
	if err != nil {
		t.Fatal(err)
	}
	if v != 2 || s.LatestSchemaVersion() != 2 {
		t.Fatalf("schema version %d, latest %d, want 2 and 2", v, s.LatestSchemaVersion())
	}
	got := strings.Join(tables(t, s.DB), ",")
	want := "homes,people,schema_version"
	if got != want {
		t.Fatalf("tables %q, want %q", got, want)
	}
}

func TestReopenKeepsDataAndVersion(t *testing.T) {
	s, path := openTemp(t)
	if _, err := s.Exec(`INSERT INTO homes (name) VALUES ('Home')`); err != nil {
		t.Fatal(err)
	}
	s.Close()

	s2, err := Open(context.Background(), path, steps)
	if err != nil {
		t.Fatal(err)
	}
	defer s2.Close()
	var name string
	if err := s2.QueryRow(`SELECT name FROM homes`).Scan(&name); err != nil {
		t.Fatal(err)
	}
	if name != "Home" {
		t.Fatalf("home %q after reopen, want Home", name)
	}
	if v, _ := s2.SchemaVersion(context.Background()); v != 2 {
		t.Fatalf("schema version %d after reopen, want 2", v)
	}
}

func TestPragmas(t *testing.T) {
	s, _ := openTemp(t)
	var fk int
	var mode string
	if err := s.QueryRow(`PRAGMA foreign_keys`).Scan(&fk); err != nil {
		t.Fatal(err)
	}
	if err := s.QueryRow(`PRAGMA journal_mode`).Scan(&mode); err != nil {
		t.Fatal(err)
	}
	if fk != 1 || mode != "wal" {
		t.Fatalf("foreign_keys=%d journal_mode=%q, want 1 and wal", fk, mode)
	}
}

func TestForeignKeysEnforced(t *testing.T) {
	s, _ := openTemp(t)
	_, err := s.Exec(`INSERT INTO people (home_id) VALUES (42)`)
	if err == nil || !strings.Contains(err.Error(), "FOREIGN KEY") {
		t.Fatalf("insert with a missing home: err %v, want a FOREIGN KEY error", err)
	}
}

func TestFailedMigrationRollsBack(t *testing.T) {
	path := filepath.Join(t.TempDir(), "m.db")
	db, err := sql.Open("sqlite", "file:"+path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := context.Background()
	broken := []string{
		`CREATE TABLE a (x INTEGER);`,
		`CREATE TABLE b (y INTEGER); THIS IS NOT SQL;`,
	}
	if err := migrate(ctx, db, broken); err == nil || !strings.Contains(err.Error(), "migration 2") {
		t.Fatalf("err %v, want an error naming migration 2", err)
	}
	v, err := schemaVersion(ctx, db)
	if err != nil {
		t.Fatal(err)
	}
	if v != 1 {
		t.Fatalf("version %d after a failed migration 2, want 1", v)
	}
	if got := strings.Join(tables(t, db), ","); got != "a,schema_version" {
		t.Fatalf("tables %q, want a,schema_version (b rolled back)", got)
	}
}

func TestNewerDatabaseIsRefused(t *testing.T) {
	path := filepath.Join(t.TempDir(), "n.db")
	db, err := sql.Open("sqlite", "file:"+path)
	if err != nil {
		t.Fatal(err)
	}
	defer db.Close()
	ctx := context.Background()
	if err := migrate(ctx, db, []string{`CREATE TABLE a (x INTEGER);`, `CREATE TABLE b (x INTEGER);`}); err != nil {
		t.Fatal(err)
	}
	err = migrate(ctx, db, []string{`CREATE TABLE a (x INTEGER);`})
	if err == nil || !strings.Contains(err.Error(), "newer than this server") {
		t.Fatalf("err %v, want a refusal of a newer schema", err)
	}
}

func TestCode(t *testing.T) {
	s, _ := openTemp(t)
	_, err := s.Exec(`INSERT INTO people (home_id) VALUES (42)`)
	if got := Code(err); got != sqlite3.SQLITE_CONSTRAINT_FOREIGNKEY {
		t.Errorf("missing home: code %d", got)
	}
	if got := Code(nil); got != 0 {
		t.Errorf("no error: code %d", got)
	}
	s.Close()
	_, err = s.Exec(`SELECT 1`)
	if got := Code(err); got != -1 {
		t.Errorf("closed database: code %d, want -1", got)
	}
}
