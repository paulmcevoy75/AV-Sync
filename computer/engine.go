package main

// The sync engine. Same method as the Android app's SyncEngine.kt: decode both recordings to
// 8 kHz mono, take the loudness envelope at 100 Hz, and cross-correlate to find the offset.

import (
	"bufio"
	"bytes"
	"context"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"math"
	"math/cmplx"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
)

const (
	sampleRate    = 8000
	envRate       = 100 // envelope samples per second (10 ms resolution)
	minOverlapSec = 2
	minGainDb     = -10.0
	maxGainDb     = 30.0
	peakCeilingDb = -1.0
)

var ffmpegPath string

// findFFmpeg looks beside the program first, then on the PATH.
func findFFmpeg() error {
	name := "ffmpeg"
	if runtime.GOOS == "windows" {
		name += ".exe"
	}
	if exe, err := os.Executable(); err == nil {
		p := filepath.Join(filepath.Dir(exe), name)
		if _, err := os.Stat(p); err == nil {
			ffmpegPath = p
			return nil
		}
	}
	p, err := exec.LookPath("ffmpeg")
	if err != nil && runtime.GOOS == "darwin" {
		// Apps opened from Finder don't get the Terminal's PATH, so look where Homebrew installs.
		for _, dir := range []string{"/opt/homebrew/bin/", "/usr/local/bin/"} {
			if _, e := os.Stat(dir + name); e == nil {
				ffmpegPath = dir + name
				return nil
			}
		}
		return errors.New("FFmpeg is missing. Install it from https://brew.sh by typing \"brew install ffmpeg\" in Terminal, then close AV Sync and open it again.")
	}
	if err != nil {
		return errors.New("FFmpeg is missing. Keep ffmpeg in the same folder as AV Sync.")
	}
	ffmpegPath = p
	return nil
}

// tail keeps the last part of FFmpeg's log; damaged files can produce endless warnings.
type tail struct{ b []byte }

func (t *tail) Write(p []byte) (int, error) {
	t.b = append(t.b, p...)
	if len(t.b) > 1<<18 {
		t.b = append([]byte(nil), t.b[len(t.b)-1<<17:]...)
	}
	return len(p), nil
}

// ff runs FFmpeg. If out is set, it reads FFmpeg's standard output.
func ff(ctx context.Context, out func(io.Reader) error, args ...string) (string, error) {
	cmd := exec.CommandContext(ctx, ffmpegPath, append([]string{"-hide_banner", "-nostdin", "-nostats", "-y"}, args...)...)
	hideWindow(cmd)
	log := &tail{}
	cmd.Stderr = log
	var pipe io.Reader
	if out != nil {
		p, err := cmd.StdoutPipe()
		if err != nil {
			return "", err
		}
		pipe = p
	}
	if err := cmd.Start(); err != nil {
		return "", fmt.Errorf("couldn't start FFmpeg: %w", err)
	}
	var outErr error
	if out != nil {
		if outErr = out(pipe); outErr != nil {
			_ = cmd.Process.Kill()
		}
	}
	err := cmd.Wait()
	s := string(log.b)
	if ctx.Err() != nil {
		return s, ctx.Err()
	}
	if outErr != nil {
		return s, outErr
	}
	if err != nil {
		if strings.Contains(s, "No space left on device") {
			return s, errors.New("The computer ran out of disk space while processing.")
		}
		t := strings.TrimSpace(s)
		if len(t) > 1200 {
			t = t[len(t)-1200:]
		}
		return s, fmt.Errorf("FFmpeg failed:\n%s", t)
	}
	return s, nil
}

// input limits FFmpeg to the file itself, so a crafted "video" can't make it open web addresses.
func input(path string) []string { return []string{"-protocol_whitelist", "file,pipe", "-i", path} }

type mediaInfo struct {
	DurationMs int64
	HasVideo   bool
	HasAudio   bool
	HEVC       bool
	RecordedAt time.Time
}

var (
	reDuration = regexp.MustCompile(`Duration: (\d+):(\d\d):(\d\d)\.(\d+)`)
	reVideo    = regexp.MustCompile(`(?m)^\s*Stream #0:\d+.*: Video: (\w+)(.*)$`)
	reAudio    = regexp.MustCompile(`(?m)^\s*Stream #0:\d+.*: Audio: `)
	reCreated  = regexp.MustCompile(`creation_time\s*: (\S+)`)
)

func probe(ctx context.Context, path string) (mediaInfo, error) {
	// With no output file FFmpeg describes the input and exits with an error; that's expected.
	log, _ := ff(ctx, nil, input(path)...)
	if ctx.Err() != nil {
		return mediaInfo{}, ctx.Err()
	}
	return parseInfo(log), nil
}

func parseInfo(log string) (m mediaInfo) {
	if d := reDuration.FindStringSubmatch(log); d != nil {
		h, _ := strconv.Atoi(d[1])
		mi, _ := strconv.Atoi(d[2])
		s, _ := strconv.Atoi(d[3])
		f, _ := strconv.ParseFloat("0."+d[4], 64)
		m.DurationMs = int64(h*3600+mi*60+s)*1000 + int64(math.Round(f*1000))
	}
	for _, v := range reVideo.FindAllStringSubmatch(log, -1) {
		if strings.Contains(v[2], "attached pic") {
			continue // cover art on a music file
		}
		if !m.HasVideo {
			m.HEVC = v[1] == "hevc"
		}
		m.HasVideo = true
	}
	m.HasAudio = reAudio.MatchString(log)
	if c := reCreated.FindStringSubmatch(log); c != nil {
		if t, err := time.Parse(time.RFC3339, c[1]); err == nil && t.Year() >= 1980 {
			m.RecordedAt = t
		}
	}
	return m
}

type syncResult struct {
	OffsetMs   int64    `json:"offsetMs"`
	Confidence float64  `json:"confidence"`
	Loudness   *float64 `json:"loudness"`
	TruePeak   *float64 `json:"truePeak"`
	Pristine   float64  `json:"pristine"`
	Match      *float64 `json:"match"`
}

func clampGain(g float64) float64 { return math.Max(minGainDb, math.Min(maxGainDb, g)) }

// analyze finds the offset and measures loudness. The four FFmpeg passes run side by side.
func analyze(ctx context.Context, video, audio string) (*syncResult, error) {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	var phone, comp []float64
	var errPhone, errComp error
	var lufs, peak, videoLufs *float64
	var wg sync.WaitGroup
	run := func(f func()) { wg.Add(1); go func() { defer wg.Done(); f() }() }
	run(func() {
		// first_pts=0 keeps any gap before the phone's sound starts, so times match the picture.
		if phone, errPhone = envelope(ctx, video, "aresample=async=1:first_pts=0,"); errPhone != nil {
			cancel()
		}
	})
	run(func() {
		if comp, errComp = envelope(ctx, audio, ""); errComp != nil {
			cancel()
		}
	})
	run(func() { lufs, peak = loudness(ctx, audio) })
	run(func() { videoLufs, _ = loudness(ctx, video) })
	wg.Wait()
	// Report the real failure, not the cancellation it caused in the other passes.
	for _, e := range []error{errPhone, errComp} {
		if e != nil && !errors.Is(e, context.Canceled) {
			return nil, e
		}
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}
	offset, conf, err := findOffset(comp, phone)
	if err != nil {
		return nil, err
	}
	r := &syncResult{OffsetMs: offset, Confidence: conf, Loudness: lufs, TruePeak: peak}
	if peak != nil {
		r.Pristine = clampGain(peakCeilingDb - *peak)
	}
	if lufs != nil && videoLufs != nil {
		m := clampGain(*videoLufs - *lufs)
		r.Match = &m
	}
	return r, nil
}

// envelope is the RMS loudness of each 10 ms of a file's first audio track.
func envelope(ctx context.Context, path, pre string) ([]float64, error) {
	const block = sampleRate / envRate
	var env []float64
	args := append(input(path), "-map", "0:a:0", "-af", pre+"aresample="+strconv.Itoa(sampleRate),
		"-ac", "1", "-ar", strconv.Itoa(sampleRate), "-f", "s16le", "-")
	_, err := ff(ctx, func(r io.Reader) error {
		br := bufio.NewReaderSize(r, 1<<16)
		buf := make([]byte, block*2)
		for {
			if _, err := io.ReadFull(br, buf); err != nil {
				if err == io.EOF || err == io.ErrUnexpectedEOF {
					return nil
				}
				return err
			}
			sum := 0.0
			for i := 0; i < block; i++ {
				s := float64(int16(binary.LittleEndian.Uint16(buf[i*2:])))
				sum += s * s
			}
			env = append(env, math.Sqrt(sum/block))
		}
	}, args...)
	return env, err
}

func normalize(a []float64) bool {
	if len(a) == 0 {
		return false
	}
	mean, v := 0.0, 0.0
	for _, x := range a {
		mean += x
	}
	mean /= float64(len(a))
	for _, x := range a {
		v += (x - mean) * (x - mean)
	}
	std := math.Sqrt(v / float64(len(a)))
	if std < 1e-3 {
		return false
	}
	for i := range a {
		a[i] = (a[i] - mean) / std
	}
	return true
}

// findOffset returns how many ms later each sound happens in phone than in comp, and a 0..1
// match strength. Every position with a reasonable overlap is considered.
func findOffset(comp, phone []float64) (int64, float64, error) {
	na, nb := len(comp), len(phone)
	if na < minOverlapSec*envRate || nb < minOverlapSec*envRate {
		return 0, 0, fmt.Errorf("Recording too short. Each file needs at least %d s of audio.", minOverlapSec)
	}
	if !normalize(comp) || !normalize(phone) {
		return 0, 0, errors.New("One of the files is silent, so there is nothing to match.")
	}
	n := na + nb - 1
	size := 1
	for size < n {
		size <<= 1
	}
	a, b := make([]complex128, size), make([]complex128, size)
	for i, x := range comp {
		a[na-1-i] = complex(x, 0)
	}
	for i, x := range phone {
		b[i] = complex(x, 0)
	}
	fft(a)
	fft(b)
	// Inverse transform by conjugating before and after a forward one.
	for i := range a {
		a[i] = cmplx.Conj(a[i] * b[i])
	}
	fft(a)
	corr := func(i int) float64 { return real(a[i]) / float64(size) }

	overlap := func(shift int) int { return min(na, nb-shift) - max(0, -shift) }
	need := max(minOverlapSec*envRate, min(na, nb)/4)
	best, bestVal := -1, math.Inf(-1)
	for i := 0; i < n; i++ {
		if overlap(i-(na-1)) < need {
			continue
		}
		if v := corr(i); v > bestVal {
			best, bestVal = i, v
		}
	}
	if best < 0 {
		return 0, 0, errors.New("The recordings don't overlap enough to sync.")
	}
	// Parabolic interpolation around the peak for finer than 10 ms precision.
	frac := 0.0
	if best > 0 && best < n-1 {
		y0, y1, y2 := corr(best-1), corr(best), corr(best+1)
		if d := y0 - 2*y1 + y2; math.Abs(d) > 1e-9 {
			frac = math.Max(-0.5, math.Min(0.5, 0.5*(y0-y2)/d))
		}
	}
	shift := best - (na - 1)
	conf := math.Max(0, math.Min(1, bestVal/float64(overlap(shift))))
	return int64(math.Round((float64(shift) + frac) * 1000 / envRate)), conf, nil
}

// fft is an in-place radix-2 transform; len(x) must be a power of two.
func fft(x []complex128) {
	n := len(x)
	for i, j := 1, 0; i < n; i++ {
		bit := n >> 1
		for ; j&bit != 0; bit >>= 1 {
			j ^= bit
		}
		j |= bit
		if i < j {
			x[i], x[j] = x[j], x[i]
		}
	}
	tw := make([]complex128, n/2)
	for k := range tw {
		s, c := math.Sincos(-2 * math.Pi * float64(k) / float64(n))
		tw[k] = complex(c, s)
	}
	for l := 2; l <= n; l <<= 1 {
		h, step := l/2, n/l
		for i := 0; i < n; i += l {
			for k := 0; k < h; k++ {
				u, v := x[i+k], x[i+k+h]*tw[k*step]
				x[i+k], x[i+k+h] = u+v, u-v
			}
		}
	}
}

var reLoud = map[string]*regexp.Regexp{
	"i":  regexp.MustCompile(`"input_i"\s*:\s*"(-?[0-9.]+)"`),
	"tp": regexp.MustCompile(`"input_tp"\s*:\s*"(-?[0-9.]+)"`),
}

// loudness is the integrated loudness (LUFS) and true peak (dBTP), or nil if unmeasurable.
func loudness(ctx context.Context, path string) (lufs, peak *float64) {
	log, err := ff(ctx, nil, append(input(path), "-map", "0:a:0", "-af", "loudnorm=print_format=json", "-f", "null", "-")...)
	if err != nil {
		return nil, nil // Nice to have; never fail the sync over it.
	}
	get := func(k string) *float64 {
		if m := reLoud[k].FindStringSubmatch(log); m != nil {
			if v, err := strconv.ParseFloat(m[1], 64); err == nil {
				return &v
			}
		}
		return nil
	}
	if lufs = get("i"); lufs != nil && *lufs <= -70 {
		lufs = nil
	}
	return lufs, get("tp")
}

// mux copies the picture untouched and lays the computer audio, shifted and at gain, over it.
func mux(ctx context.Context, video, audio string, info mediaInfo, r *syncResult, gain float64, out string) error {
	var chain []string
	if r.OffsetMs > 0 {
		chain = append(chain, fmt.Sprintf("adelay=%d:all=1", r.OffsetMs))
	} else if r.OffsetMs < 0 {
		chain = append(chain, fmt.Sprintf("atrim=start=%.3f", float64(-r.OffsetMs)/1000), "asetpts=PTS-STARTPTS")
	}
	if math.Abs(gain) >= 0.05 {
		chain = append(chain, fmt.Sprintf("volume=%.1fdB", gain))
	}
	// The limiter is only there if this gain would push peaks over the ceiling.
	if gain > 0 && (r.TruePeak == nil || *r.TruePeak+gain-peakCeilingDb > 0.001) {
		chain = append(chain, "alimiter=limit=0.891:level=0:latency=1")
	}
	chain = append(chain, "apad")
	args := append(input(video), input(audio)...)
	args = append(args, "-filter_complex", "[1:a:0]"+strings.Join(chain, ",")+"[a]",
		"-map", "0:v:0", "-map", "[a]", "-c:v", "copy", "-c:a", "aac", "-b:a", "256k", "-ar", "48000")
	if info.HEVC {
		args = append(args, "-tag:v", "hvc1") // Apple devices won't play the other HEVC tag.
	}
	if info.DurationMs > 0 {
		args = append(args, "-t", fmt.Sprintf("%.3f", float64(info.DurationMs)/1000))
	} else {
		args = append(args, "-shortest")
	}
	_, err := ff(ctx, nil, append(args, "-movflags", "+faststart", out)...)
	if err != nil {
		os.Remove(out)
	}
	return err
}

type details struct {
	Title  string `json:"title"`
	Artist string `json:"artist"`
	Date   string `json:"date"`
	Tags   string `json:"tags"`
	Size   string `json:"size"`
}

type quality struct {
	short int
	bps   int
}

var qualities = map[string]quality{
	"original": {}, "1080p": {1080, 8_000_000}, "720p": {720, 4_000_000}, "540p": {540, 2_000_000},
}

// export writes the finished file with its details, re-encoding the picture only for a smaller size.
func export(ctx context.Context, in string, info mediaInfo, d details, out string, progress func(int)) error {
	q, ok := qualities[d.Size]
	if !ok {
		return errors.New("Unknown video size.")
	}
	args := append(input(in), "-map", "0:v:0", "-map", "0:a:0", "-c:a", "copy")
	if q.short == 0 {
		args = append(args, "-c:v", "copy")
		if info.HEVC {
			args = append(args, "-tag:v", "hvc1")
		}
	} else {
		// Scale by the short side, so portrait and landscape both work. Never enlarge.
		s := strconv.Itoa(q.short)
		args = append(args, "-vf", "scale=w='if(lt(iw,ih),min(iw,"+s+"),-2)':h='if(lt(iw,ih),-2,min(ih,"+s+"))',scale=trunc(iw/2)*2:trunc(ih/2)*2",
			"-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
			"-b:v", strconv.Itoa(q.bps), "-maxrate", strconv.Itoa(q.bps*3/2), "-bufsize", strconv.Itoa(q.bps*2))
	}
	meta := func(k, v string) {
		if v = strings.TrimSpace(v); v != "" {
			args = append(args, "-metadata", k+"="+v)
		}
	}
	meta("title", d.Title)
	meta("artist", d.Artist)
	meta("date", d.Date)
	if t := strings.TrimSpace(d.Tags); t != "" {
		meta("keywords", t)
		meta("comment", "Tags: "+t)
		meta("description", "Tags: "+t)
	}
	if !info.RecordedAt.IsZero() {
		meta("creation_time", info.RecordedAt.UTC().Format(time.RFC3339))
	}
	args = append(args, "-movflags", "+faststart", "-progress", "pipe:1", out)
	_, err := ff(ctx, func(r io.Reader) error {
		sc := bufio.NewScanner(r)
		for sc.Scan() {
			if v, ok := bytes.CutPrefix(sc.Bytes(), []byte("out_time_us=")); ok && info.DurationMs > 0 {
				us, _ := strconv.ParseInt(string(v), 10, 64)
				progress(int(max(0, min(100, us/10/info.DurationMs))))
			}
		}
		return sc.Err()
	}, args...)
	if err != nil {
		os.Remove(out)
	}
	return err
}

var reBad = regexp.MustCompile(`[\\/:*?"<>|\x00-\x1f]`)

func fileName(d details) string {
	clean := func(s string) string { return strings.Join(strings.Fields(reBad.ReplaceAllString(s, " ")), " ") }
	name := clean(d.Title)
	if a := clean(d.Artist); a != "" && name != "" {
		name = a + " - " + name
	} else if name == "" {
		name = a
	}
	if name == "" {
		name = "Synced video"
	}
	if dt := clean(d.Date); dt != "" {
		name += " (" + dt + ")"
	}
	if r := []rune(name); len(r) > 120 {
		name = string(r[:120])
	}
	return name + ".mp4"
}
