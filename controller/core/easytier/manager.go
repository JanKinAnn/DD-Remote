// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

// Package easytier manages the controller's bundled EasyTier core process. EasyTier is a separate upstream
// program (LGPL-3.0); this package only validates its configuration, keeps the network secret sealed, writes a
// private temporary TOML file and runs the binary without TUN, exposing a loopback SOCKS5 proxy.
package easytier

import (
	"bufio"
	"context"
	"crypto/rand"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"os/exec"
	"path/filepath"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"time"
	"unicode/utf8"
)

const (
	DefaultPeerPort = 11010
	DefaultState    = "stopped"
)

// Config is the user-visible EasyTier configuration. Secret is never returned by View.
type Config struct {
	Enabled       bool     `json:"enabled"`
	NetworkName   string   `json:"networkName"`
	NetworkSecret string   `json:"networkSecret,omitempty"`
	Peers         []string `json:"peers"`
}

type View struct {
	Enabled     bool     `json:"enabled"`
	NetworkName string   `json:"networkName"`
	HasSecret   bool     `json:"hasSecret"`
	Peers       []string `json:"peers"`
}

type Status struct {
	State       string   `json:"state"` // stopped, starting, running, error, unavailable
	LastError   string   `json:"lastError,omitempty"`
	Enabled     bool     `json:"enabled"`
	HasSecret   bool     `json:"hasSecret"`
	NetworkName string   `json:"networkName"`
	Peers       []string `json:"peers"`
}

// Options are supplied by the core. Seal and Open are the core's sealing functions for easytier.sealed.
type Options struct {
	Dir        string
	Binary     string
	Mode       string // "controller" or "host"
	Seal       func([]byte) []byte
	Open       func([]byte) ([]byte, error)
	ProxyCIDR  string // host mode: local Wi-Fi IPv4/32 to publish; controller ignores
	ListenPort int    // host mode: node listen port, default 11010
}

type persisted struct {
	Enabled       bool     `json:"enabled"`
	NetworkName   string   `json:"networkName"`
	NetworkSecret string   `json:"networkSecret"`
	Peers         []string `json:"peers"`
}

type Manager struct {
	mu      sync.Mutex
	opts    Options
	cfg     persisted
	loaded  bool
	view    *Status
	cmd     *exec.Cmd
	config  string
	tmpPath string
	socks   string
	stopCh  chan struct{}
	waitCh  chan struct{}
	restart int
	closed  bool
}

func New(opts Options) *Manager {
	if opts.Mode == "" {
		opts.Mode = "controller"
	}
	if opts.ListenPort == 0 {
		opts.ListenPort = DefaultPeerPort
	}
	m := &Manager{opts: opts, view: &Status{State: DefaultState}}
	m.load()
	return m
}

func (m *Manager) sealedFile() string { return filepath.Join(m.opts.Dir, "easytier.sealed") }

func (m *Manager) load() {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.loaded {
		return
	}
	m.loaded = true
	data, err := os.ReadFile(m.sealedFile())
	if err != nil || m.opts.Open == nil {
		return
	}
	plain, err := m.opts.Open(data)
	if err != nil {
		return
	}
	defer clear(plain)
	_ = json.Unmarshal(plain, &m.cfg)
	m.syncViewLocked()
}

func (m *Manager) syncViewLocked() {
	if m.view == nil {
		m.view = &Status{}
	}
	m.view.Enabled = m.cfg.Enabled
	m.view.HasSecret = m.cfg.NetworkSecret != ""
	m.view.NetworkName = m.cfg.NetworkName
	m.view.Peers = append([]string{}, m.cfg.Peers...)
}

// View returns the non-secret configuration.
func (m *Manager) View() View {
	m.mu.Lock()
	defer m.mu.Unlock()
	return View{Enabled: m.cfg.Enabled, NetworkName: m.cfg.NetworkName, HasSecret: m.cfg.NetworkSecret != "", Peers: append([]string{}, m.cfg.Peers...)}
}

func (m *Manager) Status() Status {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.view == nil {
		m.syncViewLocked()
	}
	return *m.view
}

// SocksAddr returns the loopback SOCKS5 proxy address while running.
func (m *Manager) SocksAddr() (string, bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.view == nil || m.view.State != "running" || m.socks == "" {
		return "", false
	}
	return m.socks, true
}

// Update validates and persists cfg. An empty NetworkSecret keeps the existing secret when one is saved.
func (m *Manager) Update(cfg Config) (Status, error) {
	m.mu.Lock()
	if m.loaded == false {
		m.mu.Unlock()
		m.load()
		m.mu.Lock()
	}
	secret := cfg.NetworkSecret
	if secret == "" {
		secret = m.cfg.NetworkSecret
	}
	next := persisted{Enabled: cfg.Enabled, NetworkName: strings.TrimSpace(cfg.NetworkName), NetworkSecret: secret}
	peers, err := normalizePeers(cfg.Peers)
	if err != nil {
		st := *m.view
		m.mu.Unlock()
		return st, err
	}
	next.Peers = peers
	// A disabled configuration may be saved incomplete; enabling requires a complete config.
	if err := validate(next, next.Enabled); err != nil {
		st := *m.view
		m.mu.Unlock()
		return st, err
	}
	blob, err := json.Marshal(next)
	if err != nil {
		m.mu.Unlock()
		return *m.view, errors.New("invalid_config")
	}
	if m.opts.Seal == nil {
		clear(blob)
		m.mu.Unlock()
		return *m.view, errors.New("unavailable")
	}
	sealed := m.opts.Seal(blob)
	clear(blob)
	if err := writeAtomic(m.sealedFile(), sealed); err != nil {
		m.mu.Unlock()
		return *m.view, errors.New("save_failed")
	}
	restart := m.cfg.Enabled != next.Enabled || m.cfg.NetworkName != next.NetworkName ||
		m.cfg.NetworkSecret != next.NetworkSecret || strings.Join(m.cfg.Peers, ",") != strings.Join(next.Peers, ",") ||
		(next.Enabled && m.view.State != "running" && m.view.State != "starting")
	m.cfg = next
	m.syncViewLocked()
	if m.view.State != "running" && m.view.State != "starting" {
		if next.Enabled {
			m.view.State = "stopped"
		}
	}
	m.mu.Unlock()
	if restart {
		if next.Enabled {
			m.Start()
		} else {
			m.Stop()
		}
	}
	return m.Status(), nil
}

// ValidateConfig exposes validation to unit tests and callers before saving.
func ValidateConfig(cfg Config) error {
	peers, err := normalizePeers(cfg.Peers)
	if err != nil {
		return err
	}
	return validate(persisted{Enabled: cfg.Enabled, NetworkName: strings.TrimSpace(cfg.NetworkName), NetworkSecret: cfg.NetworkSecret, Peers: peers}, true)
}

func validate(p persisted, requireSecret bool) error {
	n := utf8.RuneCountInString(p.NetworkName)
	if n > 64 || strings.ContainsAny(p.NetworkName, "\r\n\x00") || (requireSecret && n < 1) {
		return errors.New("invalid_network_name")
	}
	if p.NetworkSecret != "" {
		s := utf8.RuneCountInString(p.NetworkSecret)
		if s < 1 || s > 128 || strings.ContainsAny(p.NetworkSecret, "\r\n\x00") {
			return errors.New("invalid_network_secret")
		}
	}
	if len(p.Peers) > 16 || (requireSecret && len(p.Peers) == 0) {
		return errors.New("invalid_peers")
	}
	if requireSecret && p.NetworkSecret == "" {
		return errors.New("invalid_network_secret")
	}
	return nil
}

func normalizePeers(peers []string) ([]string, error) {
	out := []string{}
	seen := map[string]bool{}
	for _, raw := range peers {
		// A textarea may put one peer per line; the UI also accepts comma-separated lists.
		for _, piece := range strings.FieldsFunc(raw, func(r rune) bool { return r == '\n' || r == '\r' || r == ',' }) {
			p, err := normalizePeer(strings.TrimSpace(piece))
			if err != nil {
				return nil, err
			}
			if p == "" {
				continue
			}
			if !seen[p] {
				seen[p] = true
				out = append(out, p)
			}
		}
	}
	if len(out) > 16 {
		return nil, errors.New("invalid_peers")
	}
	return out, nil
}

func normalizePeer(raw string) (string, error) {
	if raw == "" {
		return "", nil
	}
	for _, r := range raw {
		if r < 0x20 || r == 0x7f || r == ' ' {
			return "", errors.New("invalid_peers")
		}
	}
	scheme := "tcp"
	hostport := raw
	if i := strings.Index(raw, "://"); i >= 0 {
		scheme = strings.ToLower(raw[:i])
		hostport = raw[i+3:]
	}
	switch scheme {
	case "tcp", "udp", "ws", "wss", "quic", "wg":
	default:
		return "", errors.New("invalid_peers")
	}
	hostport = strings.TrimSuffix(hostport, "/")
	if strings.Contains(hostport, "/") || hostport == "" {
		return "", errors.New("invalid_peers")
	}
	host, port := hostport, ""
	if strings.HasPrefix(hostport, "[") {
		end := strings.Index(hostport, "]")
		if end < 0 {
			return "", errors.New("invalid_peers")
		}
		host = hostport[:end+1]
		rest := hostport[end+1:]
		if rest != "" {
			if !strings.HasPrefix(rest, ":") {
				return "", errors.New("invalid_peers")
			}
			port = rest[1:]
		}
	} else if i := strings.LastIndex(hostport, ":"); i >= 0 {
		host = hostport[:i]
		port = hostport[i+1:]
	}
	if host == "" || strings.Count(host, "%") > 0 {
		return "", errors.New("invalid_peers")
	}
	if port == "" {
		port = strconv.Itoa(DefaultPeerPort)
	}
	n, err := strconv.Atoi(port)
	if err != nil || n < 1 || n > 65535 {
		return "", errors.New("invalid_peers")
	}
	return scheme + "://" + host + ":" + strconv.Itoa(n), nil
}

func writeAtomic(path string, data []byte) error {
	dir := filepath.Dir(path)
	tmp, err := os.CreateTemp(dir, ".tmp-*")
	if err != nil {
		return err
	}
	name := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			os.Remove(name)
		}
	}()
	if err := tmp.Chmod(0o600); err != nil {
		tmp.Close()
		return err
	}
	if _, err := tmp.Write(data); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Sync(); err != nil {
		tmp.Close()
		return err
	}
	if err := tmp.Close(); err != nil {
		return err
	}
	if err := os.Rename(name, path); err != nil {
		return err
	}
	cleanup = false
	return nil
}

func (m *Manager) binary() (string, error) {
	if m.opts.Binary != "" {
		if st, err := os.Stat(m.opts.Binary); err == nil && !st.IsDir() {
			return m.opts.Binary, nil
		}
		return "", errors.New("easytier_missing")
	}
	exe, err := os.Executable()
	if err != nil {
		return "", errors.New("easytier_missing")
	}
	dir := filepath.Dir(exe)
	names := []string{"easytier-core"}
	if runtime.GOOS == "windows" {
		names = []string{"easytier-core.exe"}
	}
	for _, name := range names {
		p := filepath.Join(dir, name)
		if st, err := os.Stat(p); err == nil && !st.IsDir() {
			return p, nil
		}
	}
	return "", errors.New("easytier_missing")
}

// Start applies the saved configuration if enabled. Missing binary is reported as unavailable and never affects
// LAN or Tailscale connectivity.
func (m *Manager) Start() {
	m.load()
	m.mu.Lock()
	if m.closed {
		m.mu.Unlock()
		return
	}
	if !m.cfg.Enabled {
		m.mu.Unlock()
		m.Stop()
		return
	}
	if m.view.State == "running" || m.view.State == "starting" {
		m.mu.Unlock()
		return
	}
	m.mu.Unlock()
	m.startProcess()
}

func (m *Manager) startProcess() {
	m.mu.Lock()
	if m.closed || !m.cfg.Enabled {
		m.mu.Unlock()
		return
	}
	if m.cmd != nil {
		m.mu.Unlock()
		return
	}
	bin, err := m.binary()
	if err != nil {
		m.view.State = "unavailable"
		m.view.LastError = "easytier_missing"
		m.mu.Unlock()
		return
	}
	cfg := m.cfg
	m.view.State = "starting"
	m.view.LastError = ""
	m.mu.Unlock()

	socksAddr := ""
	if m.opts.Mode == "controller" {
		ln, err := net.Listen("tcp", "127.0.0.1:0")
		if err != nil {
			m.fail("proxy_port_unavailable", 0)
			return
		}
		socksAddr = ln.Addr().String()
		_ = ln.Close()
	}
	if m.opts.Mode == "host" {
		if strings.TrimSpace(m.opts.ProxyCIDR) == "" {
			m.fail("wifi_unavailable", 0)
			return
		}
	}
	tmpPath, err := m.writeTempConfig(cfg)
	if err != nil {
		m.fail("config_write_failed", 0)
		return
	}
	args := []string{"-c", tmpPath, "--no-tun", "--private-mode", "true", "--enable-kcp-proxy", "--enable-quic-proxy", "--multi-thread", "--disable-ipv6", "--rpc-portal", "127.0.0.1:0", "--console-log-level", "off"}
	if m.opts.Mode == "controller" {
		args = append(args, "--no-listener", "--socks5", portOf(socksAddr))
	} else {
		listen := strconv.Itoa(m.opts.ListenPort)
		args = append(args, "-n", strings.TrimSpace(m.opts.ProxyCIDR),
			"-l", "tcp://0.0.0.0:"+listen, "-l", "udp://0.0.0.0:"+listen)
	}
	cmd := exec.Command(bin, args...)
	cmd.Env = minimalEnv()
	configureProcess(cmd)
	stdout, err := cmd.StdoutPipe()
	if err != nil {
		m.removeTemp(tmpPath)
		m.fail("start_failed", 0)
		return
	}
	stderr, err := cmd.StderrPipe()
	if err != nil {
		m.removeTemp(tmpPath)
		m.fail("start_failed", 0)
		return
	}
	if err := cmd.Start(); err != nil {
		m.removeTemp(tmpPath)
		m.fail("start_failed", 0)
		return
	}
	stopCh := make(chan struct{})
	waitCh := make(chan struct{})
	m.mu.Lock()
	m.cmd = cmd
	m.tmpPath = tmpPath
	m.socks = socksAddr
	m.stopCh = stopCh
	m.waitCh = waitCh
	m.mu.Unlock()

	// Output is drained and discarded; only short mapped error codes reach the UI, never raw stderr or secrets.
	go drain(stdout, cfg.NetworkSecret)
	go drain(stderr, cfg.NetworkSecret)
	go func() {
		err := cmd.Wait()
		m.mu.Lock()
		if m.cmd == cmd {
			m.cmd = nil
			m.socks = ""
			close(stopCh)
			close(waitCh)
			m.removeTempLocked()
			if !m.closed && m.cfg.Enabled {
				if err != nil {
					m.view.State = "error"
					m.view.LastError = "process_exited"
				} else {
					m.view.State = "error"
					m.view.LastError = "process_exited"
				}
			} else {
				m.view.State = "stopped"
				m.view.LastError = ""
			}
			shouldRestart := !m.closed && m.cfg.Enabled && m.restart < 3
			if shouldRestart {
				m.restart++
			}
			m.mu.Unlock()
			if shouldRestart {
				time.Sleep(time.Duration(1<<uint(m.restart-1)) * time.Second)
				m.startProcess()
			}
		} else {
			m.mu.Unlock()
		}
	}()

	if m.opts.Mode == "controller" {
		go func() {
			deadline := time.Now().Add(12 * time.Second)
			for time.Now().Before(deadline) {
				select {
				case <-stopCh:
					return
				default:
				}
				if socksReady(socksAddr) {
					m.mu.Lock()
					if m.cmd == cmd && m.view.State == "starting" {
						m.view.State = "running"
						m.view.LastError = ""
						m.restart = 0
					}
					m.mu.Unlock()
					return
				}
				time.Sleep(150 * time.Millisecond)
			}
			select {
			case <-stopCh:
			default:
				_ = killProcess(cmd)
			}
		}()
	} else {
		// Host mode readiness: the core process staying alive past the startup window is the signal.
		go func() {
			select {
			case <-stopCh:
				return
			case <-time.After(900 * time.Millisecond):
			}
			m.mu.Lock()
			if m.cmd == cmd && m.view.State == "starting" {
				m.view.State = "running"
				m.restart = 0
			}
			m.mu.Unlock()
		}()
	}
}

func (m *Manager) writeTempConfig(cfg persisted) (string, error) {
	dir := filepath.Join(m.opts.Dir, "easytier-run")
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return "", err
	}
	var b [12]byte
	if _, err := rand.Read(b[:]); err != nil {
		return "", err
	}
	path := filepath.Join(dir, "et-"+hex.EncodeToString(b[:])+".toml")
	if st, err := os.Lstat(path); err == nil {
		if st.Mode()&os.ModeSymlink != 0 || st.IsDir() {
			return "", errors.New("unsafe_config_path")
		}
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_EXCL|os.O_WRONLY, 0o600)
	if err != nil {
		return "", err
	}
	var text strings.Builder
	text.WriteString("instance_name = \"dd-remote\"\n")
	text.WriteString("hostname = \"dd-remote\"\n")
	text.WriteString("dhcp = true\n")
	text.WriteString("rpc_portal = \"127.0.0.1:0\"\n")
	text.WriteString("[network_identity]\n")
	text.WriteString("network_name = \"" + tomlEscape(cfg.NetworkName) + "\"\n")
	text.WriteString("network_secret = \"" + tomlEscape(cfg.NetworkSecret) + "\"\n")
	for _, peer := range cfg.Peers {
		text.WriteString("[[peer]]\nuri = \"" + tomlEscape(peer) + "\"\n")
	}
	_, werr := io.WriteString(f, text.String())
	cerr := f.Close()
	if werr != nil || cerr != nil {
		os.Remove(path)
		return "", errors.New("config_write_failed")
	}
	return path, nil
}

func tomlEscape(s string) string {
	var b strings.Builder
	for _, r := range s {
		switch r {
		case '\\':
			b.WriteString("\\\\")
		case '"':
			b.WriteString("\\\"")
		case '\n':
			b.WriteString("\\n")
		case '\r':
			b.WriteString("\\r")
		case '\t':
			b.WriteString("\\t")
		default:
			if r < 0x20 {
				b.WriteString(fmt.Sprintf("\\u%04x", r))
			} else {
				b.WriteRune(r)
			}
		}
	}
	return b.String()
}

func drain(r io.ReadCloser, secret string) {
	defer r.Close()
	sc := bufio.NewReaderSize(r, 4096)
	for {
		line, err := sc.ReadString('\n')
		_ = line // discard, never persist unredacted output
		if err != nil {
			return
		}
	}
}

func minimalEnv() []string {
	keep := []string{"PATH", "HOME", "TMPDIR", "TEMP", "TMP", "ANDROID_ROOT", "ANDROID_DATA", "LD_LIBRARY_PATH"}
	if runtime.GOOS == "windows" {
		keep = append(keep, "SYSTEMROOT", "WINDIR")
	}
	out := []string{}
	for _, k := range keep {
		if v, ok := os.LookupEnv(k); ok {
			out = append(out, k+"="+v)
		}
	}
	return out
}

func portOf(addr string) string {
	_, p, err := net.SplitHostPort(addr)
	if err != nil {
		return "0"
	}
	return p
}

func socksReady(addr string) bool {
	c, err := net.DialTimeout("tcp", addr, 300*time.Millisecond)
	if err != nil {
		return false
	}
	defer c.Close()
	_ = c.SetDeadline(time.Now().Add(600 * time.Millisecond))
	if _, err := c.Write([]byte{5, 1, 0}); err != nil {
		return false
	}
	reply := make([]byte, 2)
	if _, err := io.ReadFull(c, reply); err != nil {
		return false
	}
	return reply[0] == 5 && reply[1] == 0
}

func (m *Manager) fail(code string, retryAfter time.Duration) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.view.State != "unavailable" {
		m.view.State = "error"
	}
	m.view.LastError = code
}

func (m *Manager) removeTemp(path string) {
	if path != "" {
		_ = os.Remove(path)
	}
}

func (m *Manager) removeTempLocked() {
	if m.tmpPath != "" {
		_ = os.Remove(m.tmpPath)
		m.tmpPath = ""
	}
}

// Stop ends this manager's EasyTier process and removes its private config. It never kills unrelated processes.
func (m *Manager) Stop() {
	m.mu.Lock()
	if m.cmd == nil {
		if m.view.State != "unavailable" {
			if m.cfg.Enabled {
				m.view.State = "stopped"
			} else {
				m.view.State = "stopped"
			}
			m.view.LastError = ""
		}
		m.mu.Unlock()
		return
	}
	cmd := m.cmd
	wait := m.waitCh
	stop := m.stopCh
	m.socks = ""
	m.mu.Unlock()
	_ = killProcess(cmd)
	if wait != nil {
		select {
		case <-wait:
		case <-time.After(2500 * time.Millisecond):
		}
	}
	_ = stop
	m.mu.Lock()
	if m.cmd == cmd {
		m.cmd = nil
		m.removeTempLocked()
		if m.view.State != "unavailable" {
			m.view.State = "stopped"
			m.view.LastError = ""
		}
	}
	m.mu.Unlock()
}

// Close permanently stops the manager for core shutdown.
func (m *Manager) Close() {
	m.mu.Lock()
	m.closed = true
	m.mu.Unlock()
	m.Stop()
}

// OpenSocks5 performs a SOCKS5 CONNECT handshake through addr to target and returns the dialed connection.
func OpenSocks5(ctx context.Context, proxy, target string) (net.Conn, error) {
	host, portStr, err := net.SplitHostPort(target)
	if err != nil {
		return nil, err
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 1 || port > 65535 {
		return nil, errors.New("invalid target")
	}
	ip := net.ParseIP(host)
	if ip == nil || ip.To4() == nil {
		return nil, errors.New("target must be IPv4")
	}
	d := net.Dialer{Timeout: 2500 * time.Millisecond}
	c, err := d.DialContext(ctx, "tcp", proxy)
	if err != nil {
		return nil, err
	}
	deadline := time.Now().Add(3500 * time.Millisecond)
	if dl, ok := ctx.Deadline(); ok && dl.Before(deadline) {
		deadline = dl
	}
	_ = c.SetDeadline(deadline)
	if _, err := c.Write([]byte{5, 1, 0}); err != nil {
		c.Close()
		return nil, err
	}
	reply := make([]byte, 2)
	if _, err := io.ReadFull(c, reply); err != nil || reply[0] != 5 || reply[1] != 0 {
		c.Close()
		return nil, errors.New("socks handshake failed")
	}
	req := []byte{5, 1, 0, 1}
	req = append(req, ip.To4()...)
	req = append(req, byte(port>>8), byte(port))
	if _, err := c.Write(req); err != nil {
		c.Close()
		return nil, err
	}
	head := make([]byte, 4)
	if _, err := io.ReadFull(c, head); err != nil || head[0] != 5 || head[1] != 0 {
		c.Close()
		return nil, errors.New("socks connect failed")
	}
	var skip int
	switch head[3] {
	case 1:
		skip = 4 + 2
	case 4:
		skip = 16 + 2
	case 3:
		l := make([]byte, 1)
		if _, err := io.ReadFull(c, l); err != nil {
			c.Close()
			return nil, err
		}
		skip = int(l[0]) + 2
	default:
		c.Close()
		return nil, errors.New("socks reply invalid")
	}
	if _, err := io.ReadFull(c, make([]byte, skip)); err != nil {
		c.Close()
		return nil, err
	}
	_ = c.SetDeadline(time.Time{})
	return c, nil
}
