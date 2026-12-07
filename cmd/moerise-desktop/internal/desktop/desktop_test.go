package desktop

import (
	"context"
	"os"
	"path/filepath"
	"testing"
)

func TestDesktopSettings(t *testing.T) {
	root := t.TempDir()
	path := filepath.Join(root, "desktop.json")
	if settings, err := LoadSettings(path); err != nil || settings != (Settings{}) {
		t.Fatalf("first start = %+v, %v", settings, err)
	}
	remote := Settings{Mode: RemoteMode, RemoteOrigin: "https://NOTES.example.org:443/", DisableHotkey: true, CloseAction: CloseToTray}
	if err := SaveSettings(path, remote); err != nil {
		t.Fatal(err)
	}
	remote.RemoteOrigin = "https://notes.example.org"
	if settings, err := LoadSettings(path); err != nil || settings != remote {
		t.Fatalf("remote = %+v, %v", settings, err)
	}
	entries, err := os.ReadDir(root)
	if err != nil || len(entries) != 1 || entries[0].Name() != "desktop.json" {
		t.Fatalf("remote settings created extra files: %v, %v", entries, err)
	}
	if err := SaveSettings(path, Settings{Mode: RemoteMode, RemoteOrigin: "http://notes.example.org"}); err == nil {
		t.Fatal("accepted invalid HTTPS origin")
	}
	if settings, err := LoadSettings(path); err != nil || settings != remote {
		t.Fatalf("invalid edit replaced settings: %+v, %v", settings, err)
	}
	local := Settings{Mode: LocalMode, RemoteOrigin: remote.RemoteOrigin, DisableHotkey: true, CloseAction: CloseToQuit}
	if err := SaveSettings(path, local); err != nil {
		t.Fatal(err)
	}
	if settings, err := LoadSettings(path); err != nil || settings != local {
		t.Fatalf("local = %+v, %v", settings, err)
	}
	for _, raw := range []string{`null`, `{"mode":"unknown"}`, `{"mode":"remote"}`, `["local"]`, `{"mode":`, `{"mode":"local","close_action":"unknown"}`} {
		if err := os.WriteFile(path, []byte(raw), 0600); err != nil {
			t.Fatal(err)
		}
		if _, err := LoadSettings(path); err == nil {
			t.Errorf("accepted invalid configuration %s", raw)
		}
	}
}

func TestWindowGeometrySettings(t *testing.T) {
	path := filepath.Join(t.TempDir(), "desktop.json")
	placement := WindowPlacement{Bounds: WindowBounds{X: -1280, Y: 72, Width: 970, Height: 640}, Maximized: true}
	if err := SaveSettings(path, Settings{Mode: LocalMode, CloseAction: CloseToTray, Window: placement.Geometry()}); err != nil {
		t.Fatal(err)
	}
	settings, err := LoadSettings(path)
	if err != nil || settings.Mode != LocalMode || settings.CloseAction != CloseToTray || settings.Window == nil {
		t.Fatalf("saved window settings = %+v, %v", settings, err)
	}
	primary := WindowBounds{Width: 1920, Height: 1040}
	left := WindowBounds{X: -1600, Width: 1600, Height: 900}
	if got := RestoreWindow(settings.Window, primary, []WindowBounds{left}); got != placement {
		t.Fatalf("restored placement = %+v, want %+v", got, placement)
	}
	for _, raw := range []string{
		`{"mode":"local"}`,
		`{"mode":"local","window":{"width":-12,"height":820}}`,
		`{"mode":"local","window":{"width":1240,"height":0}}`,
		`{"mode":"local","window":{"width":"1240","height":820}}`,
		`{"mode":"local","window":{"width":1240,"height":9223372036854775808}}`,
		`{"mode":"local","window":[]}`,
	} {
		if err := os.WriteFile(path, []byte(raw), 0600); err != nil {
			t.Fatal(err)
		}
		settings, err := LoadSettings(path)
		if err != nil || settings.Mode != LocalMode || settings.Window != nil {
			t.Errorf("LoadSettings(%s) = %+v, %v", raw, settings, err)
		}
	}
}

func TestRestoreWindowWorkAreas(t *testing.T) {
	primary := WindowBounds{Y: 40, Width: 1600, Height: 860}
	left := WindowBounds{X: -800, Width: 800, Height: 600}
	for _, test := range []struct {
		name  string
		saved *WindowGeometry
		areas []WindowBounds
		work  WindowBounds
		want  WindowPlacement
	}{
		{"first start centered", nil, nil, primary, WindowPlacement{Bounds: WindowBounds{X: 180, Y: 60, Width: 1240, Height: 820}}},
		{"small work area", nil, nil, WindowBounds{X: 10, Y: 40, Width: 500, Height: 380}, WindowPlacement{Bounds: WindowBounds{X: 10, Y: 40, Width: 500, Height: 380}}},
		{"no saved position", &WindowGeometry{Width: 700, Height: 500}, nil, primary, WindowPlacement{Bounds: WindowBounds{X: 450, Y: 220, Width: 700, Height: 500}}},
		{"cropped on secondary screen", (WindowPlacement{Bounds: WindowBounds{X: -780, Y: -50, Width: 950, Height: 800}}).Geometry(),
			[]WindowBounds{left}, primary, WindowPlacement{Bounds: WindowBounds{X: -800, Width: 800, Height: 600}}},
		{"disconnected monitor", (WindowPlacement{Bounds: WindowBounds{X: -780, Y: 60, Width: 700, Height: 500}, Maximized: true}).Geometry(),
			nil, primary, WindowPlacement{Bounds: WindowBounds{X: 450, Y: 220, Width: 700, Height: 500}, Maximized: true}},
		{"minimum on screen edge", (WindowPlacement{Bounds: WindowBounds{X: 1510, Y: 890, Width: 100, Height: 100}}).Geometry(),
			nil, primary, WindowPlacement{Bounds: WindowBounds{X: 1040, Y: 480, Width: 560, Height: 420}}},
	} {
		t.Run(test.name, func(t *testing.T) {
			if got := RestoreWindow(test.saved, test.work, test.areas); got != test.want {
				t.Fatalf("placement = %+v, want %+v", got, test.want)
			}
		})
	}
}

func TestRemoteOrigin(t *testing.T) {
	for _, item := range []struct{ input, want string }{
		{"https://笔记.example/", "https://xn--uvz335a.example"},
		{" https://Notes.Example:0443/ ", "https://notes.example"},
		{"https://[2001:0DB8::2]:9443", "https://[2001:db8::2]:9443"},
		{"https://127.0.0.1:8443", "https://127.0.0.1:8443"},
		{"http://notes.example", ""},
		{"https://notes.example/home", ""},
		{"https://notes.example?", ""},
		{"https://notes.example/#", ""},
		{"https://person@notes.example", ""},
		{"https://notes.example:65536", ""},
		{"https://notes.example:0", ""},
		{"https://notes.example\\@other.example", ""},
		{"https://[notes.example]", ""},
		{"https://notes.example:", ""},
		{"https://127.1", ""},
		{"https://", ""},
	} {
		got, err := ValidateRemoteOrigin(item.input)
		if got != item.want || (err == nil) != (item.want != "") {
			t.Errorf("validateRemoteOrigin(%q) = %q, %v, want %q", item.input, got, err, item.want)
		}
	}
}

func TestAttachmentPreviewURL(t *testing.T) {
	const origin = "https://notes.example"
	const attachment = "/api/app/v1/notes/note_1/attachments/picture-1/content"
	for _, target := range []string{origin + attachment, "https://NOTES.example:443" + attachment + "?download=1"} {
		if !AttachmentPreviewURL(target, origin) {
			t.Errorf("rejected same-origin attachment %q", target)
		}
	}
	for _, target := range []string{
		origin + "/", origin + "/notes/note_1", origin + attachment + "/extra",
		origin + "/api/app/v1/notes/note_1/attachments/%2e%2e/content",
		"https://another.example" + attachment, "http://notes.example" + attachment,
	} {
		if AttachmentPreviewURL(target, origin) {
			t.Errorf("accepted non-attachment or cross-origin URL %q", target)
		}
	}
}

func TestSameDocumentFragment(t *testing.T) {
	const source = "https://notes.example/workspace?view=all#top"
	for _, test := range []struct {
		source string
		target string
		same   bool
	}{
		{source, "https://notes.example/workspace?view=all#bottom", true},
		{source, "https://NOTES.example:443/workspace?view=all#", true},
		{source, source, true},
		{source, "https://notes.example/workspace?view=all", false},
		{source, "https://notes.example/workspace?view=archived#top", false},
		{source, "https://notes.example/other?view=all#top", false},
		{source, "https://other.example/workspace?view=all#top", false},
		{"https://notes.example", "https://notes.example/#top", true},
		{"about:blank", "about:blank#top", false},
	} {
		if got := SameDocumentFragment(test.source, test.target); got != test.same {
			t.Errorf("SameDocumentFragment(%q, %q) = %t, want %t", test.source, test.target, got, test.same)
		}
	}
}

func TestNavigationPolicy(t *testing.T) {
	for _, item := range []struct {
		input, origin string
		want          NavigationAction
	}{
		{"https://NOTES.example:443/file/attachments/photo", "https://notes.example", KeepNavigation},
		{"http://127.0.0.1:8787/__desktop/bootstrap?code=new", "http://127.0.0.1:8787", KeepNavigation},
		{"https://notes.example.other.example", "https://notes.example", OpenExternal},
		{"http://notes.example", "https://notes.example", OpenExternal},
		{"https://notes.example:8443", "https://notes.example", OpenExternal},
		{"http://wails.localhost:80/choose", "https://notes.example", BlockNavigation},
		{"https://notes.example@external.example", "https://notes.example", BlockNavigation},
		{"file:///C:/notes.txt", "https://notes.example", BlockNavigation},
		{"javascript:open()", "https://notes.example", BlockNavigation},
		{"mailto:someone@example.org", "https://notes.example", BlockNavigation},
		{"about:blank", "", BlockNavigation},
	} {
		if got := NavigationPolicy(item.input, item.origin); got != item.want {
			t.Errorf("navigationPolicy(%q, %q) = %v, want %v", item.input, item.origin, got, item.want)
		}
	}
}

func TestRemoteFallbackOnlyForFirstNavigation(t *testing.T) {
	first := NewFirstRemoteNavigation(true)
	first.Begin(10)
	first.Begin(11)
	if first.Failed(11, false) || first.Failed(10, true) || first.Failed(12, false) {
		t.Fatal("later navigation or successful first load caused fallback")
	}
	first = NewFirstRemoteNavigation(true)
	first.Begin(13)
	if !first.Failed(13, false) || first.Failed(13, false) {
		t.Fatal("initial failure must produce exactly one fallback")
	}
}

func TestLeaveCheck(t *testing.T) {
	var check LeaveCheck
	const origin = "https://notes.example"
	var cleanID string
	if check.NeedsConfirmation(t.Context(), origin, func(id string) {
		cleanID = id
		if check.Receive(id, "https://someone.example", false) || check.Receive("wrong", origin, false) {
			t.Fatal("accepted unmatched reply")
		}
		if !check.Receive(id, origin, false) || check.Receive(id, origin, true) {
			t.Fatal("request must accept exactly one reply")
		}
	}) {
		t.Fatal("clean page requested confirmation")
	}
	if !check.NeedsConfirmation(t.Context(), origin, func(id string) {
		if id == cleanID || check.Receive(cleanID, origin, false) || !check.Receive(id, origin, true) {
			t.Fatal("dirty check accepted reply from earlier request")
		}
	}) {
		t.Fatal("dirty page bypassed confirmation")
	}
	var missedID string
	ctx, cancel := context.WithCancel(t.Context())
	defer cancel()
	if check.NeedsConfirmation(ctx, origin, func(id string) {
		missedID = id
		if check.NeedsConfirmation(ctx, origin, func(string) { t.Fatal("sent a concurrent request") }) {
			t.Fatal("concurrent request requested confirmation")
		}
		cancel()
	}) || check.Receive(missedID, origin, false) {
		t.Fatal("missing or late reply requested confirmation")
	}
}
