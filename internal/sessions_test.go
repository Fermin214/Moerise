package moerise

import "testing"

func TestWebOriginCanonicalization(t *testing.T) {
	for _, item := range []struct {
		input, want string
	}{
		{"https://NOTES.example.com:443/", "https://notes.example.com"},
		{"http://LOCALHOST:80", "http://localhost"},
		{"http://127.0.0.1:015300", "http://127.0.0.1:15300"},
		{"http://[0:0:0:0:0:0:0:1]:80", "http://[::1]"},
		{"https://[::ffff:127.0.0.1]:443", "https://[::ffff:7f00:1]"},
		{"https://xn--fsqu00a.example:8443", "https://xn--fsqu00a.example:8443"},
	} {
		got, err := canonicalWebOrigin(item.input)
		if err != nil || got != item.want {
			t.Errorf("%q: origin=%q want=%q err=%v", item.input, got, item.want, err)
		}
	}
	for _, input := range []string{
		"https://notes.example.com/path", "https://notes.example.com:",
		"http://notes.example.com", "https://notes.example.com:65536",
		"https://例子.example", "https://127.1", "https://0x7f000001",
		"https://[::1%25zone]", "https://notes.example.com/#",
	} {
		if got, err := canonicalWebOrigin(input); err == nil {
			t.Errorf("unmatchable origin accepted: %q -> %q", input, got)
		}
	}
}
