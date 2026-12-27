// Command macpackage builds "AV Sync.app" for Apple and Intel Macs and zips it.
// Works from any computer. Run it from the computer folder: go run ./macpackage out.zip [ffmpeg]
// The optional second argument is a Mac ffmpeg program to put inside the app.
package main

import (
	"archive/zip"
	"bytes"
	"encoding/binary"
	"fmt"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
)

const plist = `<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict>
<key>CFBundleName</key><string>AV Sync</string>
<key>CFBundleDisplayName</key><string>AV Sync</string>
<key>CFBundleIdentifier</key><string>com.example.avsync.computer</string>
<key>CFBundleExecutable</key><string>avsync-computer</string>
<key>CFBundlePackageType</key><string>APPL</string>
<key>CFBundleShortVersionString</key><string>%[1]s</string>
<key>CFBundleVersion</key><string>%[1]s</string>
<key>LSMinimumSystemVersion</key><string>13.0</string>
<key>LSUIElement</key><true/>
</dict></plist>
`

const readme = `AV Sync for Mac, version %s (needs macOS 13 or later)

1. Drag "AV Sync" into your Applications folder.
2. Install FFmpeg, unless it came inside the app: get Homebrew from https://brew.sh, then type this
   in Terminal:
       brew install ffmpeg
3. Open AV Sync. It opens in your web browser, but everything runs on this Mac.
   The app isn't signed by Apple, so the first time the Mac may refuse to open it or call it
   "damaged". If so, type this in Terminal, then open it again:
       xattr -cr "/Applications/AV Sync.app"
4. Choose the phone video and the computer recording, click Sync, check the preview, then Save video.

To use an iPhone or Android phone, click "Switch on phone access" and point the phone's camera at
the square code. The phone must be on the same Wi-Fi.

Click "Close AV Sync" when you're done. Your original files are never changed.
`

func check(err error) {
	if err != nil {
		fmt.Fprintln(os.Stderr, err)
		os.Exit(1)
	}
}

func build(arch, dir string) []byte {
	out := filepath.Join(dir, arch)
	c := exec.Command("go", "build", "-trimpath", "-ldflags", "-s -w", "-o", out, ".")
	c.Env = append(os.Environ(), "GOOS=darwin", "GOARCH="+arch, "CGO_ENABLED=0")
	c.Stderr = os.Stderr
	check(c.Run())
	b, err := os.ReadFile(out)
	check(err)
	return b
}

// universal joins both builds into one file that runs on either kind of Mac.
func universal(intel, arm []byte) []byte {
	const align = 14 // 2^14, the page size on Apple chips
	var head bytes.Buffer
	var body []byte
	put := func(v ...uint32) { check(binary.Write(&head, binary.BigEndian, v)) }
	put(0xcafebabe, 2)
	pos := uint32(1 << align)
	for _, p := range []struct {
		cpu, sub uint32
		b        []byte
	}{{0x01000007, 3, intel}, {0x0100000c, 0, arm}} {
		put(p.cpu, p.sub, pos, uint32(len(p.b)), align)
		body = append(body, p.b...)
		for len(body)%(1<<align) != 0 {
			body = append(body, 0)
		}
		pos = 1<<align + uint32(len(body))
	}
	return append(append(head.Bytes(), make([]byte, 1<<align-head.Len())...), body...)
}

func main() {
	if len(os.Args) < 2 {
		check(fmt.Errorf("usage: go run ./macpackage out.zip [ffmpeg]"))
	}
	src, err := os.ReadFile("main.go")
	check(err)
	version := string(regexp.MustCompile(`const version = "(.+)"`).FindSubmatch(src)[1])
	licence, err := os.ReadFile("../LICENSE")
	check(err)
	dir, err := os.MkdirTemp("", "avsync-mac")
	check(err)
	defer os.RemoveAll(dir)

	f, err := os.OpenFile(os.Args[1], os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o644) // never overwrite
	check(err)
	z := zip.NewWriter(f)
	add := func(name string, mode os.FileMode, data []byte) {
		h := &zip.FileHeader{Name: "AVSync-Mac-" + version + "/" + name, Method: zip.Deflate}
		h.SetMode(mode)
		w, err := z.CreateHeader(h)
		check(err)
		_, err = w.Write(data)
		check(err)
	}
	const app = "AV Sync.app/Contents/"
	add(app+"Info.plist", 0o644, fmt.Appendf(nil, plist, version))
	add(app+"MacOS/avsync-computer", 0o755, universal(build("amd64", dir), build("arm64", dir)))
	if len(os.Args) > 2 {
		b, err := os.ReadFile(os.Args[2])
		check(err)
		add(app+"MacOS/ffmpeg", 0o755, b)
	}
	add("READ ME FIRST.txt", 0o644, fmt.Appendf(nil, readme, version))
	add("AVSync-licence.txt", 0o644, licence)
	check(z.Close())
	check(f.Close())
}
