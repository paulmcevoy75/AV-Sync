package main

import (
	"io"
	"net/http"
	"net/http/httptest"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestNewer(t *testing.T) {
	for _, c := range []struct {
		a, b string
		want bool
	}{{"1.10", "1.9", true}, {"2", "1.9.9", true}, {"1.2", "1.2", false}, {"1.2.0", "1.2", false}, {"1.1", "1.2", false}, {"", "1.2", false}} {
		if newer(c.a, c.b) != c.want {
			t.Errorf("newer(%q, %q) = %v", c.a, c.b, !c.want)
		}
	}
}

func TestUpdateCheck(t *testing.T) {
	calls, code, body := 0, 200, `{"tag_name":"v99","assets":[{"name":"AVSync-99.0.apk"},{"name":"AVSync-Mac-98.0.zip"},{"name":"AVSync-Windows-97.10.zip"}]}`
	srv := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		calls++
		if ua := r.Header.Get("User-Agent"); ua != "AV-Sync" {
			t.Errorf("User-Agent %q", ua)
		}
		w.WriteHeader(code)
		io.WriteString(w, body)
	}))
	defer srv.Close()
	fresh := func() *updates {
		return &updates{file: filepath.Join(t.TempDir(), "x", "updates.json"), url: srv.URL, os: "Windows"}
	}
	expect := func(u *updates, want string) {
		t.Helper()
		if got, _ := u.state(); got != want {
			t.Errorf("offers %q, want %q", got, want)
		}
	}
	now := time.Now()
	u := fresh()
	u.check(now)
	u.check(now.Add(23 * time.Hour))
	expect(u, "97.10")
	if calls != 1 {
		t.Errorf("asked %d times in a day", calls)
	}
	u.check(now.Add(25 * time.Hour))
	if calls != 2 {
		t.Errorf("asked %d times in two days", calls)
	}
	u.Checked = now // so that change doesn't ask again below
	if err := u.change(true, true); err != nil {
		t.Fatal(err)
	}
	expect(u, "")
	u.Latest = "97.11"
	expect(u, "97.11")
	if err := u.change(false, false); err != nil {
		t.Fatal(err)
	}
	expect(u, "")
	u.check(now.Add(99 * time.Hour))
	if calls != 2 {
		t.Error("asked while switched off")
	}

	for _, bad := range []struct {
		code int
		body string
	}{{403, body}, {200, "not json"}, {200, "{}"}, {200, `{"assets":[{"name":"AVSync-99.0.apk"}]}`}, {200, `{"assets":[{"name":"AVSync-Windows-` + version + `.zip"}]}`}} {
		code, body = bad.code, bad.body
		u := fresh()
		u.check(now)
		expect(u, "")
	}
	srv.Close()
	u = fresh()
	u.check(now)
	expect(u, "")
}

func TestUpdatesOnlyOnTheComputer(t *testing.T) {
	a := newApp(t)
	a.updates = &updates{file: filepath.Join(t.TempDir(), "u.json"), os: "Windows", saved: saved{Latest: "99", Checked: time.Now()}}
	a.phoneIP, a.phoneKey = "192.168.1.5", "ABCDEFGH"
	if b := call(a.handler(true), "GET", "/api/state", "127.0.0.1:8766", nil).Body.String(); !strings.Contains(b, `"newVersion":"99"`) {
		t.Error("not shown on the computer:", b)
	}
	phone := call(a.handler(false), "GET", "/api/state", "192.168.1.5:8766", nil, "Cookie", "avsync=ABCDEFGH")
	if phone.Code != 200 || strings.Contains(phone.Body.String(), "newVersion") {
		t.Error("phone screen:", phone.Code, phone.Body.String())
	}
}
