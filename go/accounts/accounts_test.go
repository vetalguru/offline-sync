package accounts

import (
	"context"
	"crypto/sha256"
	"errors"
	"path/filepath"
	"testing"
	"time"

	"github.com/vetalguru/offline-sync/go/sqlitedb"
)

func openTemp(t *testing.T) (*Store, string) {
	t.Helper()
	path := filepath.Join(t.TempDir(), "app.db")
	db, err := sqlitedb.Open(context.Background(), path, []string{Schema})
	if err != nil {
		t.Fatal(err)
	}
	t.Cleanup(func() { db.Close() })
	return &Store{DB: db}, path
}

var t0 = time.Date(2026, 12, 22, 20, 0, 0, 123_000_000, time.UTC)

func TestCreateHouseholdAndUser(t *testing.T) {
	ctx := context.Background()
	s, _ := openTemp(t)
	hid, err := s.CreateHousehold(ctx, "Home", t0)
	if err != nil {
		t.Fatal(err)
	}
	if hid != 1 {
		t.Fatalf("household id %d, want 1", hid)
	}
	u, err := s.CreateUser(ctx, NewUser{HouseholdID: hid, Login: "maria", DisplayName: "Марійка", PasswordHash: "$argon2id$x"}, t0)
	if err != nil {
		t.Fatal(err)
	}
	want := User{ID: 1, HouseholdID: 1, Login: "maria", DisplayName: "Марійка"}
	if u != want {
		t.Fatalf("user %+v, want %+v", u, want)
	}
	var created int64
	if err := s.DB.QueryRow(`SELECT created_at FROM users WHERE id = 1`).Scan(&created); err != nil {
		t.Fatal(err)
	}
	if created != 1797969600123 {
		t.Fatalf("created_at %d, want 1797969600123 (unix ms)", created)
	}

	got, hash, err := s.UserByLogin(ctx, "maria")
	if err != nil {
		t.Fatal(err)
	}
	if got != want || hash != "$argon2id$x" {
		t.Fatalf("UserByLogin = %+v %q", got, hash)
	}
}

func TestCreateUserErrors(t *testing.T) {
	ctx := context.Background()
	s, _ := openTemp(t)
	hid, _ := s.CreateHousehold(ctx, "Home", t0)
	nu := NewUser{HouseholdID: hid, Login: "maria", DisplayName: "V", PasswordHash: "h"}
	if _, err := s.CreateUser(ctx, nu, t0); err != nil {
		t.Fatal(err)
	}
	if _, err := s.CreateUser(ctx, nu, t0); !errors.Is(err, ErrLoginTaken) {
		t.Fatalf("second user with one login: %v, want ErrLoginTaken", err)
	}
	nu.Login, nu.HouseholdID = "other", 99
	if _, err := s.CreateUser(ctx, nu, t0); !errors.Is(err, ErrNoHousehold) {
		t.Fatalf("unknown household: %v, want ErrNoHousehold", err)
	}
	if _, _, err := s.UserByLogin(ctx, "nobody"); !errors.Is(err, ErrNotFound) {
		t.Fatalf("unknown login: %v, want ErrNotFound", err)
	}
}

func TestTokens(t *testing.T) {
	ctx := context.Background()
	s, _ := openTemp(t)
	hid, _ := s.CreateHousehold(ctx, "Home", t0)
	u, _ := s.CreateUser(ctx, NewUser{HouseholdID: hid, Login: "maria", DisplayName: "V", PasswordHash: "h"}, t0)
	sum := sha256.Sum256([]byte("token-1"))
	if err := s.CreateToken(ctx, u.ID, sum, "Pixel 9", t0); err != nil {
		t.Fatal(err)
	}

	later := t0.Add(90 * time.Second)
	got, err := s.UserByToken(ctx, sum, later)
	if err != nil {
		t.Fatal(err)
	}
	if got != u {
		t.Fatalf("UserByToken = %+v, want %+v", got, u)
	}
	var device string
	var created, used int64
	if err := s.DB.QueryRow(`SELECT device_name, created_at, last_used_at FROM tokens`).Scan(&device, &created, &used); err != nil {
		t.Fatal(err)
	}
	if device != "Pixel 9" || created != 1797969600123 || used != 1797969690123 {
		t.Fatalf("token row %q %d %d", device, created, used)
	}

	other := sha256.Sum256([]byte("token-2"))
	if _, err := s.UserByToken(ctx, other, later); !errors.Is(err, ErrNotFound) {
		t.Fatalf("unknown token: %v, want ErrNotFound", err)
	}
	if err := s.CreateToken(ctx, 99, other, "x", t0); !errors.Is(err, ErrNotFound) {
		t.Fatalf("token for unknown user: %v, want ErrNotFound", err)
	}
}

func TestHouseholdExists(t *testing.T) {
	ctx := context.Background()
	s, _ := openTemp(t)
	hid, _ := s.CreateHousehold(ctx, "Home", t0)
	for _, c := range []struct {
		id   int64
		want bool
	}{{hid, true}, {hid + 1, false}, {0, false}} {
		ok, err := s.HouseholdExists(ctx, c.id)
		if err != nil || ok != c.want {
			t.Errorf("HouseholdExists(%d) = %v, %v; want %v", c.id, ok, err, c.want)
		}
	}
}

func TestCreateHouseholdWithUser(t *testing.T) {
	ctx := context.Background()
	s, _ := openTemp(t)
	u, err := s.CreateHouseholdWithUser(ctx, "Home", NewUser{Login: "maria", DisplayName: "V", PasswordHash: "h"}, t0)
	if err != nil {
		t.Fatal(err)
	}
	if want := (User{ID: 1, HouseholdID: 1, Login: "maria", DisplayName: "V"}); u != want {
		t.Fatalf("%+v, want %+v", u, want)
	}
	// A taken login rolls the new household back.
	if _, err := s.CreateHouseholdWithUser(ctx, "Other", NewUser{Login: "maria", DisplayName: "V", PasswordHash: "h"}, t0); !errors.Is(err, ErrLoginTaken) {
		t.Fatalf("got %v, want ErrLoginTaken", err)
	}
	var n int
	_ = s.DB.QueryRow(`SELECT count(*) FROM households`).Scan(&n)
	if n != 1 {
		t.Fatalf("%d households, want 1", n)
	}
}
