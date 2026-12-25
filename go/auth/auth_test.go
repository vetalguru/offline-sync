package auth

import (
	"crypto/sha256"
	"regexp"
	"strings"
	"testing"
)

// Fixed salt and parameters: the hash must match exactly. The expected value
// comes from the reference C library (libargon2 via Python argon2-cffi), not
// from this code, so a wrong encoding or wrong parameters fail here.
func TestHashPasswordMatchesReference(t *testing.T) {
	got := hashWithSalt("correct horse battery staple", []byte("0123456789abcdef"), DefaultParams)
	want := "$argon2id$v=19$m=19456,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg$gy5SuVm5Z7Vw7keB9se9p87QGcomaseB/S2U1OhTsM0"
	if got != want {
		t.Fatalf("\n got %s\nwant %s", got, want)
	}
}

func TestVerifyPasswordAcceptsReferenceHash(t *testing.T) {
	ref := "$argon2id$v=19$m=19456,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg$gy5SuVm5Z7Vw7keB9se9p87QGcomaseB/S2U1OhTsM0"
	ok, err := VerifyPassword("correct horse battery staple", ref)
	if err != nil || !ok {
		t.Fatalf("got ok=%v err=%v, want true", ok, err)
	}
}

func TestHashPasswordUsesRandomSalt(t *testing.T) {
	a, err := HashPassword("secret-password")
	if err != nil {
		t.Fatal(err)
	}
	b, err := HashPassword("secret-password")
	if err != nil {
		t.Fatal(err)
	}
	if a == b {
		t.Fatal("two hashes of one password are equal: salt is not random")
	}
	re := regexp.MustCompile(`^\$argon2id\$v=19\$m=19456,t=2,p=1\$[A-Za-z0-9+/]{22}\$[A-Za-z0-9+/]{43}$`)
	for _, h := range []string{a, b} {
		if !re.MatchString(h) {
			t.Fatalf("hash %q does not match %s", h, re)
		}
	}
}

func TestVerifyPassword(t *testing.T) {
	h, err := HashPassword("secret-password")
	if err != nil {
		t.Fatal(err)
	}
	cases := []struct {
		password string
		want     bool
	}{
		{"secret-password", true},
		{"secret-passwore", false},
		{"Secret-password", false},
		{"secret-password ", false},
		{"", false},
	}
	for _, c := range cases {
		ok, err := VerifyPassword(c.password, h)
		if err != nil {
			t.Fatalf("%q: %v", c.password, err)
		}
		if ok != c.want {
			t.Errorf("VerifyPassword(%q) = %v, want %v", c.password, ok, c.want)
		}
	}
}

func TestVerifyPasswordRejectsMalformedHash(t *testing.T) {
	for _, h := range []string{
		"",
		"plain",
		"$argon2i$v=19$m=19456,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg$AAAA",
		"$argon2id$v=18$m=19456,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg$AAAA",
		"$argon2id$v=19$m=x,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg$AAAA",
		"$argon2id$v=19$m=19456,t=2,p=1$!!!$AAAA",
		"$argon2id$v=19$m=19456,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg$!!!",
		"$argon2id$v=19$m=19456,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg",
		// A key longer than 1024 bytes.
		"$argon2id$v=19$m=19456,t=2,p=1$MDEyMzQ1Njc4OWFiY2RlZg$" + strings.Repeat("A", 1368),
	} {
		ok, err := VerifyPassword("x", h)
		if err == nil || ok {
			t.Errorf("hash %q: got ok=%v err=%v, want an error", h, ok, err)
		}
	}
}

func TestNewToken(t *testing.T) {
	tok, sum, err := NewToken()
	if err != nil {
		t.Fatal(err)
	}
	if !regexp.MustCompile(`^[A-Za-z0-9_-]{43}$`).MatchString(tok) {
		t.Fatalf("token %q is not 32 bytes of raw URL base64", tok)
	}
	want := sha256.Sum256([]byte(tok))
	if sum != want {
		t.Fatalf("sum %x, want %x", sum, want)
	}
	if TokenHash(tok) != want {
		t.Fatal("TokenHash differs from the sum NewToken returned")
	}
	tok2, _, err := NewToken()
	if err != nil {
		t.Fatal(err)
	}
	if tok2 == tok {
		t.Fatal("two tokens are equal")
	}
}

func TestTokenHashKnownValue(t *testing.T) {
	// sha256("abc")
	want := "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
	got := TokenHash("abc")
	if hexOf(got[:]) != want {
		t.Fatalf("got %s, want %s", hexOf(got[:]), want)
	}
}

func TestValidatePassword(t *testing.T) {
	cases := []struct {
		pw   string
		want string
	}{
		{"1234567", "password must be at least 8 characters"},
		{"12345678", ""},
		{strings.Repeat("a", 256), ""},
		{strings.Repeat("a", 257), "password must be at most 256 characters"},
		{"пароль12", ""}, // 8 characters, 14 bytes
		{"пароль1", "password must be at least 8 characters"},
	}
	for _, c := range cases {
		err := ValidatePassword(c.pw)
		got := ""
		if err != nil {
			got = err.Error()
		}
		if got != c.want {
			t.Errorf("ValidatePassword(len %d) = %q, want %q", len([]rune(c.pw)), got, c.want)
		}
	}
}

func TestNormalizeLogin(t *testing.T) {
	cases := []struct {
		in, want, err string
	}{
		{"maria", "maria", ""},
		{"  Maria ", "maria", ""},
		{"ivan.k_2-x", "ivan.k_2-x", ""},
		{"", "", "login must be 1 to 64 characters: a-z, 0-9, dot, dash, underscore"},
		{"   ", "", "login must be 1 to 64 characters: a-z, 0-9, dot, dash, underscore"},
		{"марійка", "", "login must be 1 to 64 characters: a-z, 0-9, dot, dash, underscore"},
		{"a b", "", "login must be 1 to 64 characters: a-z, 0-9, dot, dash, underscore"},
		{strings.Repeat("a", 64), strings.Repeat("a", 64), ""},
		{strings.Repeat("a", 65), "", "login must be 1 to 64 characters: a-z, 0-9, dot, dash, underscore"},
	}
	for _, c := range cases {
		got, err := NormalizeLogin(c.in)
		gotErr := ""
		if err != nil {
			gotErr = err.Error()
		}
		if got != c.want || gotErr != c.err {
			t.Errorf("NormalizeLogin(%q) = %q, %q; want %q, %q", c.in, got, gotErr, c.want, c.err)
		}
	}
}
