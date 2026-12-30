package main

import (
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

const latestRelease = "https://api.github.com/repos/paulmcevoy75/AV-Sync/releases/latest"

// updates asks GitHub, at most once a day, whether there's a newer version. It only ever leads to a
// note with a link; nothing is downloaded or installed.
type updates struct {
	mu   sync.Mutex
	file string // where the choices below are remembered
	url  string
	os   string // as in the download's name: "Windows" or "Mac"
	saved
}

type saved struct {
	Off       bool      `json:"off"`
	Checked   time.Time `json:"checked"`
	Latest    string    `json:"latest"`
	Dismissed string    `json:"dismissed"`
}

// loadUpdates returns nil where there's no download to offer (Linux) or nowhere to remember the choice.
func loadUpdates() *updates {
	name := map[string]string{"windows": "Windows", "darwin": "Mac"}[runtime.GOOS]
	dir, err := os.UserConfigDir()
	if name == "" || err != nil {
		return nil
	}
	u := &updates{file: filepath.Join(dir, "AVSync-Computer", "updates.json"), url: latestRelease, os: name}
	if b, err := os.ReadFile(u.file); err == nil {
		_ = json.Unmarshal(b, &u.saved)
	}
	return u
}

// save needs u.mu held.
func (u *updates) save() error {
	b, err := json.Marshal(u.saved)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(filepath.Dir(u.file), 0o700); err != nil {
		return err
	}
	if err := os.WriteFile(u.file+".new", b, 0o600); err != nil {
		return err
	}
	return os.Rename(u.file+".new", u.file)
}

// check ignores problems, such as being offline.
func (u *updates) check(now time.Time) {
	if u == nil {
		return
	}
	u.mu.Lock()
	since := now.Sub(u.Checked)
	if u.Off || since >= 0 && since < 24*time.Hour {
		u.mu.Unlock()
		return
	}
	u.Checked = now
	err := u.save()
	u.mu.Unlock()
	if err != nil {
		return // can't remember that we asked, so don't ask at all
	}
	latest := u.ask()
	if latest == "" {
		return
	}
	u.mu.Lock()
	u.Latest = latest
	_ = u.save()
	u.mu.Unlock()
}

func (u *updates) ask() string {
	req, err := http.NewRequest(http.MethodGet, u.url, nil)
	if err != nil {
		return ""
	}
	req.Header.Set("User-Agent", "AV-Sync")
	req.Header.Set("Accept", "application/vnd.github+json")
	c := http.Client{Timeout: 15 * time.Second}
	r, err := c.Do(req)
	if err != nil {
		return ""
	}
	defer r.Body.Close()
	var rel struct{ Assets []struct{ Name string } }
	if r.StatusCode != http.StatusOK || json.NewDecoder(io.LimitReader(r.Body, 1<<20)).Decode(&rel) != nil {
		return ""
	}
	// From the file name, because one release also holds the Android version, numbered separately.
	re := regexp.MustCompile(`^AVSync-` + u.os + `-(\d{1,6}(?:\.\d{1,6}){0,3})\.zip$`)
	for _, a := range rel.Assets {
		if m := re.FindStringSubmatch(a.Name); m != nil {
			return m[1]
		}
	}
	return ""
}

// state is the newer version to mention ("" for none) and whether checking is switched on.
func (u *updates) state() (string, bool) {
	u.mu.Lock()
	defer u.mu.Unlock()
	if u.Off || u.Latest == u.Dismissed || !newer(u.Latest, version) {
		return "", !u.Off
	}
	return u.Latest, true
}

func (u *updates) change(on, dismiss bool) error {
	if u == nil {
		return errors.New("The update check isn't available here.")
	}
	u.mu.Lock()
	u.Off = !on
	if dismiss {
		u.Dismissed = u.Latest
	}
	err := u.save()
	u.mu.Unlock()
	if err != nil {
		return errors.New("Couldn't remember that choice: " + err.Error())
	}
	go u.check(time.Now())
	return nil
}

// newer compares as numbers, so 1.10 is newer than 1.9.
func newer(a, b string) bool {
	x, y := strings.Split(a, "."), strings.Split(b, ".")
	for i := range max(len(x), len(y)) {
		var n, m int
		if i < len(x) {
			n, _ = strconv.Atoi(x[i])
		}
		if i < len(y) {
			m, _ = strconv.Atoi(y[i])
		}
		if n != m {
			return n > m
		}
	}
	return false
}
