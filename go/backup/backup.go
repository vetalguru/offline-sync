// Package backup makes consistent copies of the server's database and keeps
// the newest few.
package backup

import (
	"context"
	"errors"
	"fmt"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"strconv"
	"strings"
	"time"
)

// Database is what a copy is made of; *sqlitedb.DB is one.
type Database interface {
	// BackupTo writes a consistent copy to path, or nothing.
	BackupTo(ctx context.Context, path string) error
}

// Name is the backup file name of app for a copy made at t, in UTC. Names
// sort in the order the copies were made.
func Name(app string, t time.Time) string {
	return app + "-" + t.UTC().Format("20060102T150405Z") + ".db"
}

// Result says what one backup did.
type Result struct {
	Path    string   // the new copy
	Size    int64    // its size in bytes
	Removed []string // older copies deleted, oldest first
}

// Run writes a copy of the database into dir (created if missing) and then
// keeps only the newest keep copies. app starts the file names.
func Run(ctx context.Context, app string, db Database, dir string, keep int, now time.Time) (Result, error) {
	if keep < 1 {
		return Result{}, fmt.Errorf("keep must be at least 1, got %d", keep)
	}
	if err := os.MkdirAll(dir, 0o750); err != nil {
		return Result{}, fmt.Errorf("create backup dir %q: %w", dir, err)
	}
	path := filepath.Join(dir, Name(app, now))
	if err := db.BackupTo(ctx, path); err != nil {
		return Result{}, err
	}
	fi, err := os.Stat(path)
	if err != nil {
		return Result{}, err
	}
	removed, err := Rotate(app, dir, keep)
	if err != nil {
		return Result{Path: path, Size: fi.Size()}, err
	}
	return Result{Path: path, Size: fi.Size(), Removed: removed}, nil
}

// Rotate deletes all but the newest keep backups of app in dir and returns
// the names it deleted, oldest first. It never touches any other file.
func Rotate(app, dir string, keep int) ([]string, error) {
	if keep < 1 {
		return nil, fmt.Errorf("keep must be at least 1, got %d", keep)
	}
	entries, err := os.ReadDir(dir)
	if err != nil {
		return nil, err
	}
	ours := regexp.MustCompile(`^` + regexp.QuoteMeta(app) + `-\d{8}T\d{6}Z\.db$`)
	var names []string
	for _, e := range entries {
		if e.Type().IsRegular() && ours.MatchString(e.Name()) {
			names = append(names, e.Name())
		}
	}
	sort.Strings(names)
	if len(names) <= keep {
		return nil, nil
	}
	old := names[:len(names)-keep]
	var removed []string
	for _, n := range old {
		if err := os.Remove(filepath.Join(dir, n)); err != nil && !errors.Is(err, os.ErrNotExist) {
			return removed, err
		}
		removed = append(removed, n)
	}
	return removed, nil
}

// Clock is a time of day, in the server's local time zone (TZ).
type Clock struct{ Hour, Minute int }

func (c Clock) String() string { return fmt.Sprintf("%02d:%02d", c.Hour, c.Minute) }

// ParseClock reads "H:MM" or "HH:MM", 00:00 to 23:59.
func ParseClock(s string) (Clock, error) {
	h, m, ok := strings.Cut(s, ":")
	bad := fmt.Errorf("time of day %q: want HH:MM, 00:00 to 23:59", s)
	if !ok || len(h) < 1 || len(h) > 2 || len(m) != 2 {
		return Clock{}, bad
	}
	hh, err1 := strconv.Atoi(h)
	mm, err2 := strconv.Atoi(m)
	if err1 != nil || err2 != nil || h[0] == '-' || h[0] == '+' || m[0] == '-' || m[0] == '+' ||
		hh < 0 || hh > 23 || mm < 0 || mm > 59 {
		return Clock{}, bad
	}
	return Clock{hh, mm}, nil
}

// NextRun is the first moment after now when the wall clock in now's zone
// shows at.
func NextRun(now time.Time, at Clock) time.Time {
	y, mo, d := now.Date()
	next := time.Date(y, mo, d, at.Hour, at.Minute, 0, 0, now.Location())
	if !next.After(now) {
		next = time.Date(y, mo, d+1, at.Hour, at.Minute, 0, 0, now.Location())
	}
	return next
}
