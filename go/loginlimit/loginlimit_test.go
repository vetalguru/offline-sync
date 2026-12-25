package loginlimit

import (
	"fmt"
	"testing"
	"time"
)

func TestLimiterCountsFailuresInTheWindow(t *testing.T) {
	l := New()
	t0 := time.Date(2026, 12, 22, 20, 0, 0, 0, time.UTC)
	for i := range MaxFails - 1 {
		l.Fail("maria", t0.Add(time.Duration(i)*time.Second))
	}
	if w := l.Wait("maria", t0.Add(time.Minute)); w != 0 {
		t.Fatalf("after %d failures: wait %v, want 0", MaxFails-1, w)
	}
	l.Fail("maria", t0.Add(time.Minute))
	// The tenth failure blocks until the first one leaves the window.
	if w := l.Wait("maria", t0.Add(2*time.Minute)); w != Window-2*time.Minute {
		t.Fatalf("wait %v, want %v", w, Window-2*time.Minute)
	}
	if w := l.Wait("ivan", t0.Add(2*time.Minute)); w != 0 {
		t.Fatalf("another login waits %v", w)
	}
	if w := l.Wait("maria", t0.Add(Window)); w != 0 {
		t.Fatalf("once the first failure is old: wait %v, want 0", w)
	}
	l.Reset("maria")
	if w := l.Wait("maria", t0.Add(2*time.Minute)); w != 0 {
		t.Fatalf("after a reset: wait %v", w)
	}
}

func TestLimiterStaysBounded(t *testing.T) {
	l := New()
	t0 := time.Date(2026, 12, 22, 20, 0, 0, 0, time.UTC)
	for i := range maxKeys + 5 {
		l.Fail(fmt.Sprintf("user%d", i), t0)
	}
	if n := len(l.fails); n > maxKeys {
		t.Fatalf("%d logins kept, at most %d", n, maxKeys)
	}
	// Old entries go first: an hour later, every key has expired.
	l.Fail("late", t0.Add(time.Hour))
	if n := len(l.fails); n > maxKeys {
		t.Fatalf("%d logins kept", n)
	}
}
