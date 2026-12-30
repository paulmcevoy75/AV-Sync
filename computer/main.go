// AV Sync for computers: swaps the sound in a phone video for a separate recording, in sync.
//
// It's a small program that shows its screen in the web browser. Everything runs on this
// computer. If phone access is switched on, a phone on the same Wi-Fi can use the same screen
// and the computer still does the work.
package main

import (
	"context"
	"crypto/rand"
	"crypto/subtle"
	_ "embed"
	"encoding/json"
	"errors"
	"flag"
	"fmt"
	"io"
	"mime"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"
	"time"

	"rsc.io/qr"
)

const version = "1.2"
const firstPort = 8766

//go:embed index.html
var page []byte

type media struct {
	path string
	Name string `json:"name"`
	Size int64  `json:"size"`
	ID   int    `json:"id"`
	info mediaInfo
}

type app struct {
	mu       sync.Mutex
	dir      string
	port     int
	nextID   int
	uploads  int
	video    *media
	audio    *media
	result   *syncResult
	gain     float64
	preview  *media
	export   *media
	kind     string // running job: "", "sync", "preview" or "export"
	status   string
	progress int
	err      string
	cancel   context.CancelFunc
	done     chan struct{}
	lastSeen time.Time

	phoneSrv *http.Server
	phoneIP  string
	phoneKey string
	badKeys  int

	updates *updates
}

func main() {
	noBrowser := flag.Bool("no-browser", false, "don't open the web browser")
	flag.Parse()
	if handOff() {
		return
	}

	var ln net.Listener
	var port int
	for port = firstPort; port < firstPort+10; port++ {
		var err error
		if ln, err = net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", port)); err == nil {
			break
		}
		// Already running? Then just show it.
		if isUs(port) {
			if !*noBrowser {
				openBrowser(fmt.Sprintf("http://127.0.0.1:%d/", port))
			}
			return
		}
	}
	if ln == nil {
		os.Exit(1)
	}
	cache, err := os.UserCacheDir()
	if err != nil {
		cache = os.TempDir()
	}
	a := &app{dir: filepath.Join(cache, "AVSync-Computer", fmt.Sprintf("work-%d", port)), port: port, lastSeen: time.Now()}
	// Working copies left by a crash or a power cut.
	os.RemoveAll(a.dir)
	if err := os.MkdirAll(a.dir, 0o700); err != nil {
		a.err = "Couldn't create a working folder: " + err.Error()
	}
	if err := findFFmpeg(); err != nil {
		a.err = err.Error()
	}
	go a.quitWhenIdle()
	a.updates = loadUpdates()
	go a.updates.check(time.Now())
	if !*noBrowser {
		openBrowser(fmt.Sprintf("http://127.0.0.1:%d/", port))
	}
	srv := &http.Server{Handler: a.handler(true), ReadHeaderTimeout: 10 * time.Second}
	_ = srv.Serve(ln)
}

func isUs(port int) bool {
	c := http.Client{Timeout: time.Second}
	r, err := c.Get(fmt.Sprintf("http://127.0.0.1:%d/api/hello", port))
	if err != nil {
		return false
	}
	defer r.Body.Close()
	b, _ := io.ReadAll(io.LimitReader(r.Body, 100))
	return string(b) == "av-sync-computer"
}

func (a *app) quit() {
	a.mu.Lock()
	cancel, done := a.cancel, a.done
	a.mu.Unlock()
	if cancel != nil {
		cancel()
		<-done
	}
	os.RemoveAll(a.dir)
	os.Exit(0)
}

// quitWhenIdle closes the program some time after its page was closed.
func (a *app) quitWhenIdle() {
	for range time.Tick(time.Minute) {
		a.mu.Lock()
		limit := 30 * time.Minute
		if a.preview != nil {
			limit = 3 * time.Hour // there's a finished video; don't lose it because a tab went to sleep
		}
		idle := a.kind == "" && a.uploads == 0 && time.Since(a.lastSeen) > limit
		a.mu.Unlock()
		if idle {
			a.quit()
		}
	}
}

// ---- web server ----

func (a *app) handler(local bool) http.Handler {
	mux := http.NewServeMux()
	mux.HandleFunc("GET /{$}", func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		w.Write(page)
	})
	mux.HandleFunc("GET /api/state", func(w http.ResponseWriter, r *http.Request) { a.writeState(w, local) })
	mux.HandleFunc("POST /api/upload/{kind}", a.upload)
	mux.HandleFunc("POST /api/sync", reply(a.startSync))
	mux.HandleFunc("POST /api/volume", func(w http.ResponseWriter, r *http.Request) {
		var v struct{ Gain float64 }
		if readJSON(w, r, &v) {
			answer(w, a.setVolume(clampGain(v.Gain)))
		}
	})
	mux.HandleFunc("POST /api/export", func(w http.ResponseWriter, r *http.Request) {
		var d details
		if readJSON(w, r, &d) {
			answer(w, a.startExport(d))
		}
	})
	mux.HandleFunc("POST /api/cancel", reply(func() error {
		a.mu.Lock()
		defer a.mu.Unlock()
		if a.cancel != nil {
			a.cancel()
		}
		return nil
	}))
	mux.HandleFunc("GET /media/{which}", a.serveMedia)
	if local {
		mux.HandleFunc("GET /api/hello", func(w http.ResponseWriter, r *http.Request) { io.WriteString(w, "av-sync-computer") })
		mux.HandleFunc("GET /api/qr", a.serveQR)
		mux.HandleFunc("POST /api/phone", func(w http.ResponseWriter, r *http.Request) {
			var v struct{ On bool }
			if readJSON(w, r, &v) {
				answer(w, a.setPhone(v.On))
			}
		})
		mux.HandleFunc("POST /api/updates", func(w http.ResponseWriter, r *http.Request) {
			var v struct{ On, Dismiss bool }
			if readJSON(w, r, &v) {
				answer(w, a.updates.change(v.On, v.Dismiss))
			}
		})
		mux.HandleFunc("POST /api/quit", func(w http.ResponseWriter, r *http.Request) {
			answer(w, nil)
			go func() { time.Sleep(300 * time.Millisecond); a.quit() }()
		})
	}
	return a.guard(mux, local)
}

// guard keeps other web pages and other people on the network out.
func (a *app) guard(next http.Handler, local bool) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		h := w.Header()
		h.Set("Cache-Control", "no-store")
		h.Set("X-Frame-Options", "DENY")
		h.Set("X-Content-Type-Options", "nosniff")
		h.Set("Referrer-Policy", "no-referrer")
		h.Set("Content-Security-Policy", "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; frame-ancestors 'none'")

		a.mu.Lock()
		ip, key := a.phoneIP, a.phoneKey
		a.mu.Unlock()
		// The address must be ours, so a web page can't reach us through a made-up domain name.
		ok := local && (r.Host == fmt.Sprintf("127.0.0.1:%d", a.port) || r.Host == fmt.Sprintf("localhost:%d", a.port)) ||
			!local && ip != "" && r.Host == fmt.Sprintf("%s:%d", ip, a.port)
		if !ok {
			http.Error(w, "Not allowed", http.StatusForbidden)
			return
		}
		// Browsers don't let other sites send this header, so they can't press our buttons.
		if r.Method != http.MethodGet && r.Header.Get("X-AVSync") != "1" {
			http.Error(w, "Not allowed", http.StatusForbidden)
			return
		}
		if !local && !a.checkKey(w, r, key) {
			return
		}
		if r.URL.Path != "/api/hello" {
			a.mu.Lock()
			a.lastSeen = time.Now()
			a.mu.Unlock()
		}
		next.ServeHTTP(w, r)
	})
}

func (a *app) checkKey(w http.ResponseWriter, r *http.Request, key string) bool {
	same := func(s string) bool {
		return key != "" && subtle.ConstantTimeCompare([]byte(strings.ToUpper(strings.TrimSpace(s))), []byte(key)) == 1
	}
	if c, err := r.Cookie("avsync"); err == nil && same(c.Value) {
		return true
	}
	given := r.URL.Query().Get("k")
	if r.Method == http.MethodGet && r.URL.Path == "/" && given != "" {
		if same(given) {
			http.SetCookie(w, &http.Cookie{Name: "avsync", Value: key, Path: "/", HttpOnly: true, SameSite: http.SameSiteLaxMode})
			http.Redirect(w, r, "/", http.StatusSeeOther)
			return false
		}
		a.mu.Lock()
		a.badKeys++
		tooMany := a.badKeys >= 20
		a.mu.Unlock()
		if tooMany { // someone is guessing
			go a.setPhone(false)
		}
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	w.WriteHeader(http.StatusUnauthorized)
	io.WriteString(w, `<!doctype html><meta name="viewport" content="width=device-width,initial-scale=1"><title>AV Sync</title>
<body style="font-family:system-ui;max-width:24rem;margin:3rem auto;padding:0 1rem"><h1>AV Sync</h1>
<form><label>Type the code shown on the computer:<br><input name="k" autocomplete="off" autocapitalize="characters" style="font-size:1.5rem;width:100%;margin:.5rem 0"></label><button style="font-size:1.2rem">Connect</button></form>`)
	return false
}

func readJSON(w http.ResponseWriter, r *http.Request, v any) bool {
	if err := json.NewDecoder(http.MaxBytesReader(w, r.Body, 1<<16)).Decode(v); err != nil {
		http.Error(w, "Bad request", http.StatusBadRequest)
		return false
	}
	return true
}

func answer(w http.ResponseWriter, err error) {
	if err != nil {
		http.Error(w, err.Error(), http.StatusConflict)
		return
	}
	w.WriteHeader(http.StatusNoContent)
}

func reply(f func() error) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) { answer(w, f()) }
}

func (a *app) writeState(w http.ResponseWriter, local bool) {
	a.mu.Lock()
	defer a.mu.Unlock()
	s := map[string]any{
		"version": version, "local": local, "video": a.video, "audio": a.audio, "result": a.result,
		"gain": a.gain, "preview": a.preview, "export": a.export, "kind": a.kind, "status": a.status,
		"progress": a.progress, "error": a.err,
	}
	if a.video != nil {
		s["durationMs"] = a.video.info.DurationMs
		if t := a.video.info.RecordedAt; !t.IsZero() {
			s["date"] = t.Local().Format("2006-01-02")
		}
	}
	if local && a.phoneIP != "" {
		s["phone"] = map[string]string{"address": fmt.Sprintf("http://%s:%d", a.phoneIP, a.port), "code": a.phoneKey}
	}
	if local && a.updates != nil {
		s["newVersion"], s["checkUpdates"] = a.updates.state()
	}
	w.Header().Set("Content-Type", "application/json")
	json.NewEncoder(w).Encode(s)
}

func (a *app) serveMedia(w http.ResponseWriter, r *http.Request) {
	a.mu.Lock()
	m := map[string]*media{"video": a.video, "preview": a.preview, "export": a.export}[r.PathValue("which")]
	a.mu.Unlock()
	if m == nil {
		http.NotFound(w, r)
		return
	}
	if r.PathValue("which") == "export" {
		w.Header().Set("Content-Disposition", mime.FormatMediaType("attachment", map[string]string{"filename": m.Name}))
	}
	if strings.EqualFold(filepath.Ext(m.path), ".mov") {
		w.Header().Set("Content-Type", "video/mp4") // Chrome plays MOV files only when told they're MP4
	}
	http.ServeFile(w, r, m.path)
}

// ---- uploads ----

var reExt = regexp.MustCompile(`^\.[A-Za-z0-9]{1,5}$`)
var errBusy = errors.New("Wait for the current job to finish, or cancel it.")

func (a *app) newPath(ext string) (string, int) {
	a.mu.Lock()
	defer a.mu.Unlock()
	a.nextID++
	return filepath.Join(a.dir, fmt.Sprintf("%d%s", a.nextID, ext)), a.nextID
}

// upload streams a chosen file into the working folder. It never touches the original.
func (a *app) upload(w http.ResponseWriter, r *http.Request) {
	kind := r.PathValue("kind")
	if kind != "video" && kind != "audio" {
		http.NotFound(w, r)
		return
	}
	a.mu.Lock()
	busy := a.kind != ""
	if !busy {
		a.uploads++
	}
	a.mu.Unlock()
	if busy {
		answer(w, errBusy)
		return
	}
	defer func() { a.mu.Lock(); a.uploads--; a.mu.Unlock() }()

	name, _ := url.PathUnescape(r.Header.Get("X-Name"))
	name = filepath.Base(strings.ReplaceAll(name, `\`, "/"))
	ext := filepath.Ext(name)
	if !reExt.MatchString(ext) {
		ext = ".bin"
	}
	path, id := a.newPath(ext)
	f, err := os.Create(path)
	if err != nil {
		answer(w, err)
		return
	}
	n, err := io.Copy(f, r.Body)
	if e := f.Close(); err == nil {
		err = e
	}
	if err != nil {
		os.Remove(path)
		answer(w, fmt.Errorf("The file didn't arrive completely: %w", err))
		return
	}
	info, err := probe(r.Context(), path)
	switch {
	case err != nil:
	case kind == "video" && !info.HasVideo:
		err = fmt.Errorf("%s isn't a video this program can read.", name)
	case kind == "video" && !info.HasAudio:
		err = errors.New("The video has no audio track, so there is nothing to sync the computer audio against.")
	case kind == "audio" && !info.HasAudio:
		err = fmt.Errorf("%s has no audio this program can read.", name)
	}
	m := &media{path: path, Name: name, Size: n, ID: id, info: info}
	var old *media
	a.mu.Lock()
	if err == nil && a.kind != "" {
		err = errBusy // a sync started on another screen while this was arriving
	}
	if err == nil {
		if kind == "video" {
			old, a.video = a.video, m
		} else {
			old, a.audio = a.audio, m
		}
		a.clearResult()
		a.err = ""
	}
	a.mu.Unlock()
	if err != nil {
		os.Remove(path)
	} else if old != nil {
		os.Remove(old.path)
	}
	answer(w, err)
}

// clearResult needs a.mu held.
func (a *app) clearResult() {
	for _, m := range []*media{a.preview, a.export} {
		if m != nil {
			os.Remove(m.path)
		}
	}
	a.result, a.preview, a.export = nil, nil, nil
}

// ---- jobs ----

// start runs work in the background; only one job runs at a time. Needs a.mu held.
func (a *app) start(kind, status string, work func(ctx context.Context) error) {
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	a.kind, a.status, a.progress, a.err, a.cancel, a.done = kind, status, 0, "", cancel, done
	go func() {
		err := work(ctx)
		a.mu.Lock()
		if err != nil && !errors.Is(err, context.Canceled) {
			a.err = err.Error()
		}
		a.kind, a.status, a.cancel = "", "", nil
		a.lastSeen = time.Now()
		a.mu.Unlock()
		cancel()
		close(done)
	}()
}

func (a *app) startSync() error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.kind != "" {
		return errBusy
	}
	if a.video == nil || a.audio == nil {
		return errors.New("Choose a video and an audio file first.")
	}
	v, s := a.video, a.audio
	a.clearResult()
	a.start("sync", "Comparing the two recordings and measuring volume…", func(ctx context.Context) error {
		r, err := analyze(ctx, v.path, s.path)
		if err != nil {
			return err
		}
		a.mu.Lock()
		a.status = "Putting the new sound on the video…"
		a.mu.Unlock()
		return a.makePreview(ctx, v, s, r, r.Pristine)
	})
	return nil
}

func (a *app) makePreview(ctx context.Context, v, s *media, r *syncResult, gain float64) error {
	path, id := a.newPath(".mp4")
	if err := mux(ctx, v.path, s.path, v.info, r, gain, path); err != nil {
		return err
	}
	st, err := os.Stat(path)
	if err != nil {
		return err
	}
	a.mu.Lock()
	defer a.mu.Unlock()
	a.clearResult()
	a.result, a.gain = r, gain
	a.preview = &media{path: path, Name: "preview.mp4", Size: st.Size(), ID: id}
	return nil
}

func (a *app) setVolume(gain float64) error {
	for {
		a.mu.Lock()
		if a.kind != "preview" {
			break
		}
		// A newer volume replaces the update in progress.
		cancel, done := a.cancel, a.done
		a.mu.Unlock()
		cancel()
		<-done
	}
	defer a.mu.Unlock()
	if a.kind != "" {
		return errBusy
	}
	if a.result == nil {
		return errors.New("Sync the recordings first.")
	}
	v, s, r := a.video, a.audio, a.result
	a.start("preview", "Updating the preview at this volume…", func(ctx context.Context) error {
		return a.makePreview(ctx, v, s, r, gain)
	})
	return nil
}

func (a *app) startExport(d details) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.kind != "" {
		return errBusy
	}
	if a.preview == nil {
		return errors.New("Sync the recordings first.")
	}
	if a.export != nil {
		os.Remove(a.export.path)
		a.export = nil
	}
	in, info := a.preview.path, a.video.info
	a.start("export", "Preparing the file to save…", func(ctx context.Context) error {
		path, id := a.newPath(".mp4")
		err := export(ctx, in, info, d, path, func(p int) { a.mu.Lock(); a.progress = p; a.mu.Unlock() })
		if err != nil {
			return err
		}
		st, err := os.Stat(path)
		if err != nil {
			return err
		}
		a.mu.Lock()
		a.export = &media{path: path, Name: fileName(d), Size: st.Size(), ID: id}
		a.mu.Unlock()
		return nil
	})
	return nil
}

// ---- phone access ----

func (a *app) setPhone(on bool) error {
	a.mu.Lock()
	defer a.mu.Unlock()
	if a.phoneSrv != nil {
		if on {
			return nil
		}
		a.phoneSrv.Close()
		a.phoneSrv, a.phoneIP, a.phoneKey = nil, "", ""
		return nil
	}
	if !on {
		return nil
	}
	ip := lanIP()
	if ip == "" {
		return errors.New("This computer isn't on a Wi-Fi or home network right now.")
	}
	ln, err := net.Listen("tcp", fmt.Sprintf("%s:%d", ip, a.port))
	if err != nil {
		return fmt.Errorf("Couldn't switch on phone access: %w", err)
	}
	a.phoneIP, a.phoneKey, a.badKeys = ip, rand.Text()[:8], 0
	a.phoneSrv = &http.Server{Handler: a.handler(false), ReadHeaderTimeout: 10 * time.Second}
	go a.phoneSrv.Serve(ln)
	return nil
}

// lanIP is this computer's home-network address, or "".
func lanIP() string {
	private := func(ip net.IP) bool { return ip != nil && ip.To4() != nil && ip.IsPrivate() }
	// Asks the system which address it would use to go out. Nothing is actually sent.
	if c, err := net.Dial("udp4", "192.0.2.1:9"); err == nil {
		defer c.Close()
		if ip := c.LocalAddr().(*net.UDPAddr).IP; private(ip) {
			return ip.String()
		}
	}
	addrs, _ := net.InterfaceAddrs()
	for _, x := range addrs {
		if n, ok := x.(*net.IPNet); ok && private(n.IP) {
			return n.IP.String()
		}
	}
	return ""
}

func (a *app) serveQR(w http.ResponseWriter, r *http.Request) {
	a.mu.Lock()
	ip, key := a.phoneIP, a.phoneKey
	a.mu.Unlock()
	if ip == "" {
		http.NotFound(w, r)
		return
	}
	c, err := qr.Encode(fmt.Sprintf("http://%s:%d/?k=%s", ip, a.port, key), qr.M)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	w.Header().Set("Content-Type", "image/png")
	w.Write(c.PNG())
}
