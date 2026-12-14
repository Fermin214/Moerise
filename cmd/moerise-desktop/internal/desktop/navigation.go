package desktop

import (
	"errors"
	"net"
	"net/netip"
	"net/url"
	"regexp"
	"strconv"
	"strings"
	"time"
	"unicode"

	"golang.org/x/net/idna"
)

const ControlOrigin = "http://wails.localhost"

var attachmentContentPath = regexp.MustCompile(`^/api/app/v1/notes/[a-zA-Z0-9_-]+/attachments/[a-zA-Z0-9][a-zA-Z0-9-]{0,35}/content$`)

func WebURL(value string) (*url.URL, string) {
	if strings.Contains(value, "\\") || strings.IndexFunc(value, unicode.IsSpace) >= 0 {
		return nil, ""
	}
	parsed, err := url.Parse(value)
	if err != nil || parsed.Opaque != "" || parsed.User != nil ||
		(parsed.Scheme != "http" && parsed.Scheme != "https") || parsed.Hostname() == "" || strings.HasSuffix(parsed.Host, ":") {
		return nil, ""
	}
	host := parsed.Hostname()
	if addr, err := netip.ParseAddr(host); err == nil && addr.Zone() == "" {
		if addr.Is6() != strings.HasPrefix(parsed.Host, "[") {
			return nil, ""
		}
		host = addr.String()
	} else {
		host, err = idna.Lookup.ToASCII(host)
		if err != nil || host == "" || strings.HasPrefix(parsed.Host, "[") || strings.ContainsAny(host, ":/%[]") {
			return nil, ""
		}
		host = strings.ToLower(host)
		withoutDot := strings.TrimSuffix(host, ".")
		lastLabel := withoutDot[strings.LastIndexByte(withoutDot, '.')+1:]
		if lastLabel == "" || strings.Contains(withoutDot, "..") ||
			strings.Trim(lastLabel, "0123456789") == "" ||
			(strings.HasPrefix(lastLabel, "0x") && strings.Trim(lastLabel[2:], "0123456789abcdef") == "") {
			return nil, ""
		}
	}
	port := parsed.Port()
	if port != "" {
		number, err := strconv.ParseUint(port, 10, 16)
		if err != nil || number == 0 {
			return nil, ""
		}
		port = strconv.FormatUint(number, 10)
	}
	if port == "" || parsed.Scheme == "https" && port == "443" || parsed.Scheme == "http" && port == "80" {
		if strings.Contains(host, ":") {
			host = "[" + host + "]"
		}
	} else {
		host = net.JoinHostPort(host, port)
	}
	return parsed, parsed.Scheme + "://" + host
}

func ValidateRemoteOrigin(value string) (string, error) {
	value = strings.TrimSpace(value)
	parsed, origin := WebURL(value)
	if parsed == nil || parsed.Scheme != "https" ||
		(parsed.EscapedPath() != "" && parsed.EscapedPath() != "/") ||
		parsed.RawQuery != "" || parsed.ForceQuery || strings.Contains(value, "#") {
		return "", errors.New("请输入 HTTPS 服务器地址，例如 https://notes.example.com")
	}
	return origin, nil
}

type NavigationAction uint8

const (
	BlockNavigation NavigationAction = iota
	KeepNavigation
	OpenExternal
)

func NavigationPolicy(target, sourceOrigin string) NavigationAction {
	_, origin := WebURL(target)
	switch {
	case origin == "" || origin == ControlOrigin:
		return BlockNavigation
	case origin == sourceOrigin:
		return KeepNavigation
	default:
		return OpenExternal
	}
}

func SameOrigin(value, origin string) bool {
	_, actual := WebURL(value)
	return actual != "" && actual == origin
}

func SameDocumentFragment(source, target string) bool {
	return strings.Contains(target, "#") && SameWebDocument(source, target)
}

func SameWebDocument(source, target string) bool {
	current, currentOrigin := WebURL(source)
	destination, destinationOrigin := WebURL(target)
	return current != nil && destination != nil && currentOrigin == destinationOrigin &&
		current.RequestURI() == destination.RequestURI()
}

func AttachmentPreviewURL(value, origin string) bool {
	parsed, actual := WebURL(value)
	return parsed != nil && actual == origin && actual != ControlOrigin && attachmentContentPath.MatchString(parsed.EscapedPath())
}

type FirstRemoteNavigation struct {
	waiting   bool
	started   bool
	id        uint64
	startedAt time.Time
}

func NewFirstRemoteNavigation(waiting bool) FirstRemoteNavigation {
	return FirstRemoteNavigation{waiting: waiting}
}

func (first *FirstRemoteNavigation) Begin(id uint64) {
	if first.waiting && !first.started {
		first.started = true
		first.id = id
		first.startedAt = time.Now()
	}
}

func (first *FirstRemoteNavigation) Failed(id uint64, success bool) bool {
	failed, _ := first.FailedWithDuration(id, success)
	return failed
}

func (first *FirstRemoteNavigation) FailedWithDuration(id uint64, success bool) (bool, time.Duration) {
	if !first.waiting || !first.started || id != first.id {
		return false, 0
	}
	var elapsed time.Duration
	if !first.startedAt.IsZero() {
		elapsed = time.Since(first.startedAt)
	}
	*first = FirstRemoteNavigation{}
	return !success, elapsed
}
