package moerise

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"sync"
	"time"
)

type DesktopLANConfig struct {
	Enabled bool `json:"enabled"`
	Port    int  `json:"port,omitempty"`
}

type DesktopLANUpdate struct {
	Enabled *bool `json:"enabled"`
}

type DesktopLANStatus struct {
	Enabled bool   `json:"enabled"`
	Origin  string `json:"origin,omitempty"`
	Paired  bool   `json:"paired"`
}

type desktopLAN struct {
	mu        sync.Mutex
	closeOnce sync.Once
	config    DesktopLANConfig
	persist   func(DesktopLANConfig) error
	sessions  *localSessions
	directory string
	address   func() (netip.Addr, error)
	handler   http.Handler
	listener  *lanServer
	stop      chan struct{}
	done      chan struct{}
}

type lanServer struct {
	server      *http.Server
	requests    *drainingHandler
	done        chan struct{}
	address     string
	port        int
	origin      string
	fingerprint string
	expires     time.Time
}

func desktopLANAddress() (netip.Addr, error) {
	interfaces, err := net.Interfaces()
	if err != nil {
		return netip.Addr{}, err
	}
	var candidates []netip.Addr
	for _, device := range interfaces {
		if device.Flags&net.FlagUp == 0 || device.Flags&net.FlagLoopback != 0 {
			continue
		}
		addresses, err := device.Addrs()
		if err != nil {
			continue
		}
		for _, address := range addresses {
			prefix, err := netip.ParsePrefix(address.String())
			if ip := prefix.Addr(); err == nil && ip.Is4() && ip.IsPrivate() {
				candidates = append(candidates, ip)
			}
		}
	}
	if len(candidates) == 0 {
		return netip.Addr{}, errors.New("no private IPv4 address is available")
	}
	conn, err := net.Dial("udp4", "192.0.2.1:9")
	if err == nil {
		defer conn.Close()
		preferred := conn.LocalAddr().(*net.UDPAddr).AddrPort().Addr().Unmap()
		for _, ip := range candidates {
			if ip == preferred {
				return ip, nil
			}
		}
	}
	return candidates[0], nil
}

func listenDesktopLAN(address string, preferred int) (net.Listener, error) {
	ports := []int{8788}
	if preferred == 8788 || preferred >= 18888 && preferred <= 18910 {
		ports = append([]int{preferred}, ports...)
	}
	for port := 18888; port <= 18910; port++ {
		ports = append(ports, port)
	}
	var err error
	for _, port := range ports {
		var listener net.Listener
		listener, err = net.Listen("tcp4", net.JoinHostPort(address, strconv.Itoa(port)))
		if err == nil {
			return listener, nil
		}
	}
	return nil, err
}

func (d *DesktopCore) StartLAN(handler http.Handler, config DesktopLANConfig, persist func(DesktopLANConfig) error) {
	d.startLAN(handler, config, persist, desktopLANAddress)
}

func (d *DesktopCore) startLAN(handler http.Handler, config DesktopLANConfig, persist func(DesktopLANConfig) error, address func() (netip.Addr, error)) {
	lan := &desktopLAN{config: config, persist: persist, handler: handler, sessions: d.App.localSessions,
		directory: d.App.Store.Settings.StateDir, address: address, stop: make(chan struct{}), done: make(chan struct{})}
	d.App.desktopLAN = lan
	if config.Enabled {
		lan.mu.Lock()
		_ = lan.refreshLocked()
		lan.mu.Unlock()
	}
	go lan.watch()
}

func (l *desktopLAN) watch() {
	defer close(l.done)
	ticker := time.NewTicker(15 * time.Second)
	defer ticker.Stop()
	for {
		select {
		case <-l.stop:
			return
		case <-ticker.C:
			l.mu.Lock()
			if l.config.Enabled {
				_ = l.refreshLocked()
			}
			l.mu.Unlock()
		}
	}
}

func (d *DesktopCore) StopLAN() {
	lan := d.App.desktopLAN
	if lan == nil {
		return
	}
	lan.closeOnce.Do(func() {
		close(lan.stop)
		<-lan.done
		lan.mu.Lock()
		defer lan.mu.Unlock()
		lan.stopLocked()
	})
}

func (l *desktopLAN) stopLocked() {
	if l.listener == nil {
		return
	}
	server := l.listener
	l.listener = nil
	l.sessions.setLANOrigin("")
	server.requests.mu.Lock()
	server.requests.stopping = true
	server.requests.mu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 30*time.Second)
	defer cancel()
	if server.server.Shutdown(ctx) != nil {
		_ = server.server.Close()
	}
	server.requests.active.Wait()
	<-server.done
}

func (l *desktopLAN) statusLocked() DesktopLANStatus {
	status := DesktopLANStatus{Enabled: l.config.Enabled}
	if l.listener != nil {
		status.Origin = l.listener.origin
	}
	return status
}

func (l *desktopLAN) status(ctx context.Context) (DesktopLANStatus, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	status := l.statusLocked()
	if status.Origin == "" {
		return status, nil
	}
	binding := l.sessions.binding(context.WithValue(ctx, lanOriginKey{}, status.Origin))
	err := l.sessions.store.state.QueryRowContext(ctx, `SELECT EXISTS(SELECT 1 FROM local_sessions
		WHERE binding_hash=? AND client_kind=? AND expires_at>?)`, binding, lanPairedClient, time.Now().Unix()).Scan(&status.Paired)
	return status, err
}

func (l *desktopLAN) configure(ctx context.Context, enabled bool) (DesktopLANStatus, error) {
	l.mu.Lock()
	defer l.mu.Unlock()
	select {
	case <-l.stop:
		return l.statusLocked(), context.Canceled
	default:
	}
	if !enabled {
		if err := l.sessions.revokeLANPairings(ctx); err != nil {
			return l.statusLocked(), err
		}
		next := DesktopLANConfig{Port: l.config.Port}
		if err := l.persist(next); err != nil {
			return l.statusLocked(), err
		}
		l.config = next
		l.stopLocked()
		return l.statusLocked(), nil
	}
	if err := l.refreshLocked(); err != nil {
		return l.statusLocked(), err
	}
	return l.statusLocked(), nil
}

func (l *desktopLAN) refreshLocked() error {
	select {
	case <-l.stop:
		return context.Canceled
	default:
	}
	address, err := l.address()
	if err != nil {
		l.stopLocked()
		return err
	}
	if l.listener != nil && l.listener.address == address.String() && time.Until(l.listener.expires) > 30*24*time.Hour {
		select {
		case <-l.listener.done:
		default:
			return nil
		}
	}
	l.stopLocked()
	return l.startLocked(address)
}

func (l *desktopLAN) startLocked(address netip.Addr) error {
	listener, err := listenDesktopLAN(address.String(), l.config.Port)
	if err != nil {
		return err
	}
	opened := false
	defer func() {
		if !opened {
			_ = listener.Close()
		}
	}()
	now := time.Now()
	ca, err := loadLANAuthority(l.directory, false, now)
	if err != nil {
		return err
	}
	certificate, err := ca.serverCertificate(net.IP(address.AsSlice()), now)
	if err != nil {
		return err
	}
	port := listener.Addr().(*net.TCPAddr).Port
	next := DesktopLANConfig{Enabled: true, Port: port}
	if next != l.config {
		if err := l.persist(next); err != nil {
			return err
		}
	}
	l.config = next
	origin := "https://" + listener.Addr().String()
	requests := &drainingHandler{handler: lanHTTPHandler(origin, l.handler)}
	server := &http.Server{Handler: requests, ReadHeaderTimeout: 10 * time.Second, ReadTimeout: 30 * time.Second,
		WriteTimeout: 120 * time.Second, IdleTimeout: 60 * time.Second,
		TLSConfig: &tls.Config{Certificates: []tls.Certificate{certificate}, MinVersion: tls.VersionTLS12}}
	done := make(chan struct{})
	l.sessions.setLANOrigin(origin)
	l.listener = &lanServer{server, requests, done, address.String(), port, origin, ca.fingerprint, now.AddDate(1, 0, 0)}
	opened = true
	go func() {
		defer close(done)
		_ = server.ServeTLS(listener, "", "")
	}()
	return nil
}

func lanHTTPHandler(origin string, next http.Handler) http.Handler {
	return http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		if r.TLS == nil || "https://"+r.Host != origin || hasProxyHeaders(r.Header) {
			http.NotFound(w, r)
			return
		}
		if r.URL.Path == "/health/live" && r.Method == http.MethodGet {
			next.ServeHTTP(w, r)
			return
		}
		if r.URL.Path == "/api/app/v1/pairing/exchange" || isLANClientPath(r.URL.Path, r.Method) {
			next.ServeHTTP(w, r.WithContext(context.WithValue(r.Context(), lanOriginKey{}, origin)))
			return
		}
		http.NotFound(w, r)
	})
}
