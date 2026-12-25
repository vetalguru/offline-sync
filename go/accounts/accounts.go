// Package accounts keeps the households, their people and the sign-ins of
// their devices. An app's store embeds *Store to have its methods.
package accounts

import (
	"context"
	"database/sql"
	"errors"
	"fmt"
	"time"

	sqlite3 "modernc.org/sqlite/lib"

	"github.com/vetalguru/offline-sync/go/sqlitedb"
)

// Errors callers can check with errors.Is.
var (
	ErrNotFound    = errors.New("not found")
	ErrLoginTaken  = errors.New("login is taken")
	ErrNoHousehold = errors.New("household does not exist")
)

// User is a person who signs in. Times in the database are unix
// milliseconds, UTC.
type User struct {
	ID          int64
	HouseholdID int64
	Login       string
	DisplayName string
}

// NewUser is what CreateUser needs. Login must already be normalised and
// PasswordHash already computed.
type NewUser struct {
	HouseholdID  int64
	Login        string
	DisplayName  string
	PasswordHash string
}

// Schema makes the tables, for an app's first migration. An app that has them
// already, with these columns, leaves its migrations as they are.
const Schema = `
CREATE TABLE households (
	id         INTEGER PRIMARY KEY,
	name       TEXT    NOT NULL CHECK (length(name) BETWEEN 1 AND 64),
	created_at INTEGER NOT NULL
);

CREATE TABLE users (
	id            INTEGER PRIMARY KEY,
	household_id  INTEGER NOT NULL REFERENCES households(id),
	login         TEXT    NOT NULL UNIQUE CHECK (length(login) BETWEEN 1 AND 64),
	display_name  TEXT    NOT NULL CHECK (length(display_name) BETWEEN 1 AND 64),
	password_hash TEXT    NOT NULL,
	created_at    INTEGER NOT NULL
);

CREATE TABLE tokens (
	id           INTEGER PRIMARY KEY,
	user_id      INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
	token_hash   BLOB    NOT NULL UNIQUE CHECK (length(token_hash) = 32),
	device_name  TEXT    NOT NULL CHECK (length(device_name) BETWEEN 1 AND 64),
	created_at   INTEGER NOT NULL,
	last_used_at INTEGER NOT NULL
);
`

// Store reads and writes the accounts in DB.
type Store struct {
	DB *sqlitedb.DB
}

func ms(t time.Time) int64 { return t.UnixMilli() }

// CreateHousehold adds a household and returns its id.
func (s *Store) CreateHousehold(ctx context.Context, name string, now time.Time) (int64, error) {
	res, err := s.DB.ExecContext(ctx, `INSERT INTO households (name, created_at) VALUES (?, ?)`, name, ms(now))
	if err != nil {
		return 0, fmt.Errorf("create household: %w", err)
	}
	return res.LastInsertId()
}

// HouseholdExists reports whether a household with this id exists.
func (s *Store) HouseholdExists(ctx context.Context, id int64) (bool, error) {
	var one int
	err := s.DB.QueryRowContext(ctx, `SELECT 1 FROM households WHERE id = ?`, id).Scan(&one)
	if errors.Is(err, sql.ErrNoRows) {
		return false, nil
	}
	if err != nil {
		return false, fmt.Errorf("household %d: %w", id, err)
	}
	return true, nil
}

// CreateUser adds a user to an existing household.
func (s *Store) CreateUser(ctx context.Context, nu NewUser, now time.Time) (User, error) {
	return createUser(ctx, s.DB, nu, now)
}

// CreateHouseholdWithUser adds a household and its first user together: if
// the user cannot be added, the household is not added either.
func (s *Store) CreateHouseholdWithUser(ctx context.Context, name string, nu NewUser, now time.Time) (User, error) {
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return User{}, fmt.Errorf("begin: %w", err)
	}
	defer tx.Rollback()
	res, err := tx.ExecContext(ctx, `INSERT INTO households (name, created_at) VALUES (?, ?)`, name, ms(now))
	if err != nil {
		return User{}, fmt.Errorf("create household: %w", err)
	}
	if nu.HouseholdID, err = res.LastInsertId(); err != nil {
		return User{}, fmt.Errorf("create household: %w", err)
	}
	u, err := createUser(ctx, tx, nu, now)
	if err != nil {
		return User{}, err
	}
	if err := tx.Commit(); err != nil {
		return User{}, fmt.Errorf("commit: %w", err)
	}
	return u, nil
}

type execer interface {
	ExecContext(ctx context.Context, query string, args ...any) (sql.Result, error)
}

func createUser(ctx context.Context, db execer, nu NewUser, now time.Time) (User, error) {
	res, err := db.ExecContext(ctx, `
		INSERT INTO users (household_id, login, display_name, password_hash, created_at)
		VALUES (?, ?, ?, ?, ?)`,
		nu.HouseholdID, nu.Login, nu.DisplayName, nu.PasswordHash, ms(now))
	switch sqlitedb.Code(err) {
	case 0:
	case sqlite3.SQLITE_CONSTRAINT_UNIQUE:
		return User{}, ErrLoginTaken
	case sqlite3.SQLITE_CONSTRAINT_FOREIGNKEY:
		return User{}, ErrNoHousehold
	default:
		return User{}, fmt.Errorf("create user: %w", err)
	}
	id, err := res.LastInsertId()
	if err != nil {
		return User{}, fmt.Errorf("create user: %w", err)
	}
	return User{ID: id, HouseholdID: nu.HouseholdID, Login: nu.Login, DisplayName: nu.DisplayName}, nil
}

// UserByLogin returns the user and the stored password hash.
func (s *Store) UserByLogin(ctx context.Context, login string) (User, string, error) {
	var u User
	var hash string
	err := s.DB.QueryRowContext(ctx, `
		SELECT id, household_id, login, display_name, password_hash
		FROM users WHERE login = ?`, login).
		Scan(&u.ID, &u.HouseholdID, &u.Login, &u.DisplayName, &hash)
	if errors.Is(err, sql.ErrNoRows) {
		return User{}, "", ErrNotFound
	}
	if err != nil {
		return User{}, "", fmt.Errorf("user by login: %w", err)
	}
	return u, hash, nil
}

// CreateToken stores the SHA-256 of a new device token.
func (s *Store) CreateToken(ctx context.Context, userID int64, hash [32]byte, device string, now time.Time) error {
	_, err := s.DB.ExecContext(ctx, `
		INSERT INTO tokens (user_id, token_hash, device_name, created_at, last_used_at)
		VALUES (?, ?, ?, ?, ?)`, userID, hash[:], device, ms(now), ms(now))
	switch sqlitedb.Code(err) {
	case 0:
		return nil
	case sqlite3.SQLITE_CONSTRAINT_FOREIGNKEY:
		return ErrNotFound
	default:
		return fmt.Errorf("create token: %w", err)
	}
}

// UserByToken returns the owner of a token and records that it was used.
func (s *Store) UserByToken(ctx context.Context, hash [32]byte, now time.Time) (User, error) {
	var u User
	err := s.DB.QueryRowContext(ctx, `
		SELECT u.id, u.household_id, u.login, u.display_name
		FROM tokens t JOIN users u ON u.id = t.user_id
		WHERE t.token_hash = ?`, hash[:]).
		Scan(&u.ID, &u.HouseholdID, &u.Login, &u.DisplayName)
	if errors.Is(err, sql.ErrNoRows) {
		return User{}, ErrNotFound
	}
	if err != nil {
		return User{}, fmt.Errorf("user by token: %w", err)
	}
	if _, err := s.DB.ExecContext(ctx, `UPDATE tokens SET last_used_at = ? WHERE token_hash = ?`, ms(now), hash[:]); err != nil {
		return User{}, fmt.Errorf("token last used: %w", err)
	}
	return u, nil
}

// DeleteToken signs one device out.
func (s *Store) DeleteToken(ctx context.Context, hash [32]byte) error {
	if _, err := s.DB.ExecContext(ctx, `DELETE FROM tokens WHERE token_hash = ?`, hash[:]); err != nil {
		return fmt.Errorf("delete token: %w", err)
	}
	return nil
}

// SetPassword stores a new password hash for the login. With signOut it also
// deletes the user's device tokens, so every phone and computer has to sign in
// again; it returns how many were deleted.
func (s *Store) SetPassword(ctx context.Context, login, hash string, signOut bool) (int64, error) {
	tx, err := s.DB.BeginTx(ctx, nil)
	if err != nil {
		return 0, fmt.Errorf("set password: %w", err)
	}
	defer tx.Rollback()
	var id int64
	err = tx.QueryRowContext(ctx, `SELECT id FROM users WHERE login = ?`, login).Scan(&id)
	if errors.Is(err, sql.ErrNoRows) {
		return 0, ErrNotFound
	}
	if err != nil {
		return 0, fmt.Errorf("set password: %w", err)
	}
	if _, err := tx.ExecContext(ctx, `UPDATE users SET password_hash = ? WHERE id = ?`, hash, id); err != nil {
		return 0, fmt.Errorf("set password: %w", err)
	}
	var gone int64
	if signOut {
		res, err := tx.ExecContext(ctx, `DELETE FROM tokens WHERE user_id = ?`, id)
		if err != nil {
			return 0, fmt.Errorf("sign out: %w", err)
		}
		if gone, err = res.RowsAffected(); err != nil {
			return 0, fmt.Errorf("sign out: %w", err)
		}
	}
	if err := tx.Commit(); err != nil {
		return 0, fmt.Errorf("set password: %w", err)
	}
	return gone, nil
}

// UserInfo is a user as the users command lists it: no hashes, no tokens.
type UserInfo struct {
	User
	Devices  int
	LastUsed time.Time // zero when no device has signed in
}

// Users lists every user by household, then id, with the number of signed-in
// devices and when one was last used.
func (s *Store) Users(ctx context.Context) ([]UserInfo, error) {
	rows, err := s.DB.QueryContext(ctx, `
		SELECT u.id, u.household_id, u.login, u.display_name, count(t.id), coalesce(max(t.last_used_at), 0)
		FROM users u LEFT JOIN tokens t ON t.user_id = u.id
		GROUP BY u.id ORDER BY u.household_id, u.id`)
	if err != nil {
		return nil, fmt.Errorf("users: %w", err)
	}
	defer rows.Close()
	var out []UserInfo
	for rows.Next() {
		var ui UserInfo
		var last int64
		if err := rows.Scan(&ui.ID, &ui.HouseholdID, &ui.Login, &ui.DisplayName, &ui.Devices, &last); err != nil {
			return nil, fmt.Errorf("users: %w", err)
		}
		if last > 0 {
			ui.LastUsed = time.UnixMilli(last).UTC()
		}
		out = append(out, ui)
	}
	if err := rows.Err(); err != nil {
		return nil, fmt.Errorf("users: %w", err)
	}
	return out, nil
}
