// Package loginlimit slows down guessing a password.
package loginlimit

import (
	"sync"
	"time"
)

// Sign-in attempts: after MaxFails wrong passwords for one login within
// Window, that login is refused until the oldest failure leaves the
// window. It is keyed by login and not by address: behind Tailscale serve
// every request comes from the same proxy address.
const (
	MaxFails = 10
	Window   = 15 * time.Minute
	// maxKeys bounds the memory a flood of made-up logins can take.
	maxKeys = 10_000
)

// Limiter counts the wrong passwords of each login.
type Limiter struct {
	mu    sync.Mutex
	fails map[string][]time.Time
}

// New returns a Limiter that has counted nothing yet.
func New() *Limiter {
	return &Limiter{fails: map[string][]time.Time{}}
}

// recent drops the failures that left the window and returns the rest.
// The caller holds mu.
func (l *Limiter) recent(login string, now time.Time) []time.Time {
	kept := l.fails[login][:0]
	for _, t := range l.fails[login] {
		if now.Sub(t) < Window {
			kept = append(kept, t)
		}
	}
	if len(kept) == 0 {
		delete(l.fails, login)
		return nil
	}
	l.fails[login] = kept
	return kept
}

// Wait is how long the login must wait before the next try; 0 when it may try now.
func (l *Limiter) Wait(login string, now time.Time) time.Duration {
	l.mu.Lock()
	defer l.mu.Unlock()
	f := l.recent(login, now)
	if len(f) < MaxFails {
		return 0
	}
	return f[len(f)-MaxFails].Add(Window).Sub(now)
}

// Fail records a wrong password for the login.
func (l *Limiter) Fail(login string, now time.Time) {
	l.mu.Lock()
	defer l.mu.Unlock()
	if _, known := l.fails[login]; !known && len(l.fails) >= maxKeys {
		for k := range l.fails {
			l.recent(k, now)
		}
		if len(l.fails) >= maxKeys {
			l.fails = map[string][]time.Time{}
		}
	}
	l.fails[login] = append(l.recent(login, now), now)
}

// Reset forgets the login's failures after a successful sign-in.
func (l *Limiter) Reset(login string) {
	l.mu.Lock()
	defer l.mu.Unlock()
	delete(l.fails, login)
}
