package main

import (
	"bytes"
	"context"
	"encoding/binary"
	"encoding/json"
	"fmt"
	"math"
	"math/rand"
	"net/http"
	"net/http/httptest"
	"os"
	"path/filepath"
	"strings"
	"testing"
	"time"
)

func TestMain(m *testing.M) {
	if err := findFFmpeg(); err != nil {
		fmt.Println(err)
		os.Exit(1)
	}
	os.Exit(m.Run())
}

// performance is sound with an uneven rhythm, so there is only one right place to match it.
func performance(secs int) []float64 {
	rnd := rand.New(rand.NewSource(7))
	out := make([]float64, 0, secs*48000)
	for len(out) < secs*48000 {
		n, amp, freq := 2400+rnd.Intn(14400), 0.02+0.4*rnd.Float64(), 150+rnd.Float64()*900
		for i := 0; i < n; i++ {
			out = append(out, amp*math.Exp(-float64(i)/6000)*math.Sin(2*math.Pi*freq*float64(i)/48000))
		}
	}
	return out[:secs*48000]
}

func writeWav(t *testing.T, path string, s []float64) string {
	t.Helper()
	var b bytes.Buffer
	b.WriteString("RIFF")
	binary.Write(&b, binary.LittleEndian, uint32(36+len(s)*2))
	b.WriteString("WAVEfmt ")
	binary.Write(&b, binary.LittleEndian, uint32(16))
	for _, v := range []any{uint16(1), uint16(1), uint32(48000), uint32(96000), uint16(2), uint16(16)} {
		binary.Write(&b, binary.LittleEndian, v)
	}
	b.WriteString("data")
	binary.Write(&b, binary.LittleEndian, uint32(len(s)*2))
	for _, v := range s {
		binary.Write(&b, binary.LittleEndian, int16(v*32767))
	}
	if err := os.WriteFile(path, b.Bytes(), 0o600); err != nil {
		t.Fatal(err)
	}
	return path
}

// phoneVideo makes a video whose sound is a quieter, noisier take of s.
func phoneVideo(t *testing.T, path string, s []float64, size, codec string) string {
	t.Helper()
	rnd := rand.New(rand.NewSource(3))
	q := make([]float64, len(s))
	for i := range s {
		q[i] = s[i]*0.3 + 0.004*rnd.NormFloat64()
	}
	wav := writeWav(t, path+".wav", q)
	_, err := ff(context.Background(), nil, "-f", "lavfi", "-i", "testsrc=size="+size+":rate=30", "-i", wav, "-shortest",
		"-c:v", codec, "-preset", "ultrafast", "-pix_fmt", "yuv420p", "-c:a", "aac",
		"-metadata", "creation_time=2026-10-24T18:30:00Z", path)
	if err != nil {
		t.Fatal(err)
	}
	return path
}

func syncOf(t *testing.T, a, b string) (int64, float64) {
	t.Helper()
	ea, err := envelope(context.Background(), a, "")
	if err != nil {
		t.Fatal(err)
	}
	eb, err := envelope(context.Background(), b, "aresample=async=1:first_pts=0,")
	if err != nil {
		t.Fatal(err)
	}
	off, conf, err := findOffset(ea, eb)
	if err != nil {
		t.Fatal(err)
	}
	return off, conf
}

func near(t *testing.T, what string, got, want, tol float64) {
	t.Helper()
	if math.Abs(got-want) > tol {
		t.Errorf("%s: got %.2f, want %.2f (±%.2f)", what, got, want, tol)
	}
}

// Syncs, writes the video, then measures the written file against the phone's own sound.
func TestSyncAndMux(t *testing.T) {
	perf := performance(40)
	for _, c := range []struct {
		name         string
		audio, video []float64
		want         float64
		size, codec  string
	}{
		{"computer started first", perf, perf[int(7.35*48000) : 27*48000], -7350, "640x360", "libx264"},
		{"phone started first", perf[int(3.21*48000):], perf[:25*48000], 3210, "640x360", "libx264"},
		{"hevc portrait", perf, perf[5*48000 : 20*48000], -5000, "360x640", "libx265"},
	} {
		t.Run(c.name, func(t *testing.T) {
			t.Parallel()
			ctx, dir := context.Background(), t.TempDir()
			audio := writeWav(t, filepath.Join(dir, "a.wav"), c.audio)
			video := phoneVideo(t, filepath.Join(dir, "v.mov"), c.video, c.size, c.codec)
			info, err := probe(ctx, video)
			if err != nil || !info.HasVideo || !info.HasAudio || info.HEVC != (c.codec == "libx265") {
				t.Fatalf("probe: %+v %v", info, err)
			}
			if info.RecordedAt.Format("2006-01-02") != "2026-10-24" {
				t.Errorf("recording date: %v", info.RecordedAt)
			}
			r, err := analyze(ctx, video, audio)
			if err != nil {
				t.Fatal(err)
			}
			near(t, "offset", float64(r.OffsetMs), c.want, 10)
			if r.Confidence < 0.8 || r.TruePeak == nil || r.Match == nil {
				t.Fatalf("result: %+v", r)
			}
			near(t, "pristine puts peaks at -1", *r.TruePeak+r.Pristine, -1, 0.01)

			out := filepath.Join(dir, "out.mp4")
			if err := mux(ctx, video, audio, info, r, r.Pristine, out); err != nil {
				t.Fatal(err)
			}
			left, conf := syncOf(t, out, video)
			near(t, "leftover offset in the finished video", float64(left), 0, 10)
			if conf < 0.8 {
				t.Errorf("finished video matches phone sound only %.2f", conf)
			}
			if _, peak := loudness(ctx, out); peak == nil || *peak > 0 {
				t.Errorf("finished video clips: %v", peak)
			}
			oi, _ := probe(ctx, out)
			near(t, "length", float64(oi.DurationMs), float64(info.DurationMs), 60)

			// Far too loud: the limiter must hold the peaks and not move the sync.
			loud := filepath.Join(dir, "loud.mp4")
			if err := mux(ctx, video, audio, info, r, r.Pristine+10, loud); err != nil {
				t.Fatal(err)
			}
			if _, peak := loudness(ctx, loud); peak == nil || *peak > 0.5 {
				t.Errorf("limiter let peaks through: %v", *peak)
			}
			left, _ = syncOf(t, loud, video)
			near(t, "leftover offset with limiter", float64(left), 0, 10)

			d := details{Title: "Test", Artist: "A", Date: "2026-10-24", Tags: "x, y", Size: "original"}
			exp := filepath.Join(dir, "exp.mp4")
			if err := export(ctx, out, info, d, exp, func(int) {}); err != nil {
				t.Fatal(err)
			}
			log, _ := ff(ctx, nil, "-i", exp)
			for _, want := range []string{"2026-10-24T18:30:00", "title           : Test"} {
				if !strings.Contains(log, want) {
					t.Errorf("saved file lacks %q", want)
				}
			}
			if info.HEVC && !strings.Contains(log, "hvc1") {
				t.Error("HEVC needs the hvc1 tag to play on Apple devices")
			}
		})
	}
}

func TestSmallerSizes(t *testing.T) {
	perf := performance(3)
	for _, c := range []struct{ in, q, want string }{
		{"1920x1080", "720p", "1280x720"}, {"1080x1920", "720p", "720x1280"}, {"640x360", "1080p", "640x360"},
	} {
		t.Run(c.in+" "+c.q, func(t *testing.T) {
			t.Parallel()
			ctx, dir := context.Background(), t.TempDir()
			v := phoneVideo(t, filepath.Join(dir, "v.mp4"), perf, c.in, "libx264")
			info, _ := probe(ctx, v)
			out, last := filepath.Join(dir, "o.mp4"), 0
			if err := export(ctx, v, info, details{Size: c.q}, out, func(p int) { last = p }); err != nil {
				t.Fatal(err)
			}
			log, _ := ff(ctx, nil, "-i", out)
			if !strings.Contains(log, c.want) {
				t.Errorf("want %s in:\n%s", c.want, log)
			}
			if last < 90 {
				t.Errorf("progress stopped at %d", last)
			}
		})
	}
}

func TestOffsetErrors(t *testing.T) {
	if _, _, err := findOffset(make([]float64, 100), make([]float64, 1000)); err == nil || !strings.Contains(err.Error(), "too short") {
		t.Error(err)
	}
	if _, _, err := findOffset(make([]float64, 1000), make([]float64, 1000)); err == nil || !strings.Contains(err.Error(), "silent") {
		t.Error(err)
	}
}

func TestFileName(t *testing.T) {
	if n := fileName(details{Title: `Sat: "live"/1`, Artist: "Me", Date: "2026-10-24"}); n != "Me - Sat live 1 (2026-10-24).mp4" {
		t.Error(n)
	}
	if n := fileName(details{}); n != "Synced video.mp4" {
		t.Error(n)
	}
}

func newApp(t *testing.T) *app { return &app{dir: t.TempDir(), port: 8766, lastSeen: time.Now()} }

func call(h http.Handler, method, target, host string, body []byte, hdr ...string) *httptest.ResponseRecorder {
	r := httptest.NewRequest(method, target, bytes.NewReader(body))
	r.Host = host
	for i := 0; i < len(hdr); i += 2 {
		r.Header.Set(hdr[i], hdr[i+1])
	}
	w := httptest.NewRecorder()
	h.ServeHTTP(w, r)
	return w
}

func TestStrangersKeptOut(t *testing.T) {
	a := newApp(t)
	me, lan := "127.0.0.1:8766", "192.168.1.5:8766"
	h, p := a.handler(true), a.handler(false)
	code := func(what string, w *httptest.ResponseRecorder, want int) {
		t.Helper()
		if w.Code != want {
			t.Errorf("%s: got %d, want %d", what, w.Code, want)
		}
	}
	code("own page", call(h, "GET", "/", me, nil), 200)
	code("made-up domain", call(h, "GET", "/api/state", "evil.example:8766", nil), 403)
	code("button pressed by another site", call(h, "POST", "/api/quit", me, nil), 403)
	code("phone access off", call(p, "GET", "/", lan, nil), 403)

	a.phoneIP, a.phoneKey = "192.168.1.5", "ABCDEFGH"
	code("no code", call(p, "GET", "/api/state", lan, nil), 401)
	code("wrong code", call(p, "GET", "/?k=WRONG", lan, nil), 401)
	w := call(p, "GET", "/?k=abcdefgh", lan, nil)
	code("right code", w, 303)
	cookie := w.Header().Get("Set-Cookie")
	w = call(p, "GET", "/api/state", lan, nil, "Cookie", cookie)
	code("with cookie", w, 200)
	if strings.Contains(w.Body.String(), "ABCDEFGH") {
		t.Error("phone can read the code")
	}
	code("phone can't quit the program", call(p, "POST", "/api/quit", lan, nil, "Cookie", cookie, "X-AVSync", "1"), 404)
	for i := 0; i < 20; i++ {
		call(p, "GET", "/?k=GUESS", lan, nil)
	}
	a.phoneSrv = nil
	if a.badKeys < 20 {
		t.Error("guesses aren't counted")
	}
}

// The whole thing through the web interface, as the page does it.
func TestWholeFlow(t *testing.T) {
	a := newApp(t)
	h, me := a.handler(true), "127.0.0.1:8766"
	dir, perf := t.TempDir(), performance(20)
	audio := writeWav(t, filepath.Join(dir, "a.wav"), perf)
	video := phoneVideo(t, filepath.Join(dir, "v.mp4"), perf[4*48000:14*48000], "640x360", "libx264")
	post := func(path string, body []byte, want int, hdr ...string) string {
		t.Helper()
		w := call(h, "POST", path, me, body, append(hdr, "X-AVSync", "1")...)
		if w.Code != want {
			t.Fatalf("%s: %d %s", path, w.Code, w.Body)
		}
		return w.Body.String()
	}
	send := func(kind, path string, want int) string {
		b, _ := os.ReadFile(path)
		return post("/api/upload/"+kind, b, want, "X-Name", "..%2F..%2F"+filepath.Base(path))
	}
	wait := func() map[string]any {
		t.Helper()
		for i := 0; i < 600; i++ {
			var s map[string]any
			json.Unmarshal(call(h, "GET", "/api/state", me, nil).Body.Bytes(), &s)
			if s["kind"] == "" {
				if s["error"] != "" {
					t.Fatal(s["error"])
				}
				return s
			}
			time.Sleep(50 * time.Millisecond)
		}
		t.Fatal("job never finished")
		return nil
	}
	post("/api/sync", nil, 409)
	send("video", audio, 409) // a sound file isn't a video
	send("video", video, 204)
	send("audio", audio, 204)
	post("/api/sync", nil, 204)
	send("audio", audio, 409) // can't swap the audio mid-job
	s := wait()
	near(t, "offset", s["result"].(map[string]any)["offsetMs"].(float64), -4000, 10)
	for _, g := range []string{"1", "2", "-3"} { // a newer volume replaces the one before
		post("/api/volume", []byte(`{"Gain":`+g+`}`), 204)
	}
	if s = wait(); s["gain"].(float64) != -3 {
		t.Errorf("gain is %v", s["gain"])
	}
	post("/api/export", []byte(`{"size":"540p","title":"Gig"}`), 204)
	wait()
	w := call(h, "GET", "/media/export", me, nil)
	if w.Code != 200 || !strings.Contains(w.Header().Get("Content-Disposition"), "Gig.mp4") || w.Body.Len() < 10000 {
		t.Errorf("download: %d %v %d bytes", w.Code, w.Header(), w.Body.Len())
	}
	post("/api/sync", nil, 204)
	post("/api/cancel", nil, 204)
	wait()
	send("audio", audio, 204)
	if s = wait(); s["result"] != nil || s["preview"] != nil {
		t.Error("old result survived a new audio file")
	}
	files, _ := os.ReadDir(a.dir)
	if len(files) != 2 {
		t.Errorf("working folder should hold just the two inputs, has %v", files)
	}
}
