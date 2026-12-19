// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"bytes"
	"context"
	"crypto/sha256"
	"crypto/subtle"
	"crypto/tls"
	"crypto/x509"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net"
	"net/http"
	"net/netip"
	"net/url"
	"slices"
	"strconv"
	"strings"
	"sync"
	"time"

	"github.com/tailscale/tailcat"
	"golang.org/x/net/dns/dnsmessage"
	"golang.org/x/net/ipv4"
	"tailscale.com/net/netmon"
	"tailscale.com/net/tsaddr"
	"tailscale.com/types/key"
)

const lanService = "_ddremote._tcp.local."
const lanLease = 15 * time.Second

var mdnsGroup = &net.UDPAddr{IP: net.IPv4(224, 0, 0, 251), Port: 5353}

type lanNetwork struct {
	iface  *net.Interface
	prefix netip.Prefix
}

// lanAddress accepts only RFC 1918 IPv4 unicast addresses without a zone. Loopback, unspecified, multicast,
// link-local and IPv6 are rejected for LAN pairing.
func lanAddress(addr netip.Addr) bool {
	if !addr.IsValid() || addr.Zone() != "" {
		return false
	}
	addr = addr.Unmap()
	if !addr.Is4() || addr.IsLoopback() || addr.IsUnspecified() || addr.IsMulticast() || addr.IsLinkLocalUnicast() {
		return false
	}
	b := addr.As4()
	return b[0] == 10 ||
		(b[0] == 172 && b[1] >= 16 && b[1] <= 31) ||
		(b[0] == 192 && b[1] == 168)
}

func pairingEndpoint(addr netip.Addr, channel string) bool {
	if !addr.IsValid() || addr.Zone() != "" {
		return false
	}
	switch channel {
	case "lan":
		return lanAddress(addr)
	case "tailscale":
		return tsaddr.IsTailscaleIP(addr)
	default:
		return false
	}
}

func lanNetworks() []lanNetwork {
	var networks []lanNetwork
	netmon.ForeachInterfaceAddress(func(iface netmon.Interface, prefix netip.Prefix) {
		flags := iface.Flags
		if len(networks) < 12 && flags&net.FlagUp != 0 && flags&net.FlagMulticast != 0 &&
			flags&(net.FlagLoopback|net.FlagPointToPoint) == 0 && lanAddress(prefix.Addr()) &&
			prefix.Bits() >= 1 && prefix.Bits() <= 30 {
			networks = append(networks, lanNetwork{iface.Interface, prefix})
		}
	})
	return networks
}

func (n lanNetwork) contains(peer netip.Addr) bool {
	if !lanAddress(peer) || peer == n.prefix.Addr() || !n.prefix.Contains(peer) {
		return false
	}
	host := peer.As4()
	mask := net.CIDRMask(n.prefix.Bits(), 32)
	var bits, all byte
	for i := range host {
		bits |= host[i] &^ mask[i]
		all |= ^host[i] &^ mask[i]
	}
	return bits != 0 && all != 0
}

func onLAN(addr netip.Addr) bool {
	return slices.ContainsFunc(lanNetworks(), func(n lanNetwork) bool { return n.contains(addr) })
}

func dialLan(ctx context.Context, _, address string) (net.Conn, error) {
	return dialLanEndpoint(ctx, lanNetworks(), address, dialDirectLan, dialRoutedLan)
}

func dialLanEndpoint(ctx context.Context, networks []lanNetwork, address string,
	direct func(context.Context, net.TCPAddr, string) (net.Conn, error),
	routed func(context.Context, string) (net.Conn, error)) (net.Conn, error) {
	endpoint, err := netip.ParseAddrPort(address)
	if err != nil || endpoint.Port() < 1 || !lanAddress(endpoint.Addr()) {
		return nil, errors.New("invalid local endpoint")
	}
	for _, n := range networks {
		if n.contains(endpoint.Addr()) {
			return direct(ctx, net.TCPAddr{IP: n.prefix.Addr().AsSlice()}, address)
		}
	}
	// A private address outside every directly attached subnet can still be reachable through the
	// system routing table, for example a phone subnet proxied by an EasyTier node on the LAN.
	return routed(ctx, address)
}

func dialDirectLan(ctx context.Context, local net.TCPAddr, address string) (net.Conn, error) {
	dialer := net.Dialer{LocalAddr: &local, Timeout: 3 * time.Second}
	return dialer.DialContext(ctx, "tcp4", address)
}

func dialRoutedLan(ctx context.Context, address string) (net.Conn, error) {
	dialer := net.Dialer{Timeout: 3 * time.Second}
	return dialer.DialContext(ctx, "tcp4", address)
}

// The answer identifies only a candidate endpoint and the SRV port. The sending address is used, never an
// address supplied in a record; all HTTP traffic still requires the owner-verified TLS public key.
func lanAnswer(packet []byte) (string, int, bool) {
	var msg dnsmessage.Message
	if msg.Unpack(packet) != nil || !msg.Response || msg.RCode != dnsmessage.RCodeSuccess {
		return "", 0, false
	}
	records := append(msg.Answers, msg.Additionals...)
	for _, rr := range records {
		ptr, ok := rr.Body.(*dnsmessage.PTRResource)
		if !ok || !strings.EqualFold(rr.Header.Name.String(), lanService) || rr.Header.TTL == 0 {
			continue
		}
		instance := ptr.PTR.String()
		if len(instance) > len(lanService)+1 && !strings.HasSuffix(strings.ToLower(instance), "."+lanService) {
			continue
		}
		if len(instance) <= len(lanService)+1 {
			continue
		}
		for _, details := range records {
			srv, ok := details.Body.(*dnsmessage.SRVResource)
			if ok && details.Header.TTL > 0 && strings.EqualFold(details.Header.Name.String(), instance) && srv.Port > 0 {
				label := strings.ToValidUTF8(instance[:len(instance)-len(lanService)-1], "")
				return label, int(srv.Port), true
			}
		}
	}
	return "", 0, false
}

func browseLan(ctx context.Context, network lanNetwork, report func(phone)) {
	socket, err := net.ListenUDP("udp4", &net.UDPAddr{IP: network.prefix.Addr().AsSlice()})
	if err != nil {
		return
	}
	defer socket.Close()
	stop := context.AfterFunc(ctx, func() { _ = socket.Close() })
	defer stop()
	conn := ipv4.NewPacketConn(socket)
	if conn.SetMulticastInterface(network.iface) != nil || conn.SetMulticastTTL(1) != nil {
		return
	}
	message := dnsmessage.Message{Questions: []dnsmessage.Question{{
		Name: dnsmessage.MustNewName(lanService), Type: dnsmessage.TypePTR, Class: dnsmessage.ClassINET,
	}}}
	query, err := message.Pack()
	if err != nil {
		return
	}
	_ = socket.SetDeadline(time.Now().Add(2 * time.Second))
	if _, err = socket.WriteToUDP(query, mdnsGroup); err != nil {
		return
	}
	var buf [1500]byte
	for i := 0; i < 96; i++ {
		size, source, err := socket.ReadFromUDPAddrPort(buf[:])
		if err != nil {
			return
		}
		if source.Port() != 5353 || !network.contains(source.Addr().Unmap()) {
			continue
		}
		if label, port, ok := lanAnswer(buf[:size]); ok {
			report(phone{Name: label, IP: source.Addr().Unmap().String(), Port: port, Online: true, Route: "lan"})
		}
	}
}

func discoverLan(ctx context.Context, h *hub) {
	for ctx.Err() == nil {
		var probes sync.WaitGroup
		seen := make(map[string]phone)
		var mu sync.Mutex
		for _, network := range lanNetworks() {
			probes.Go(func() {
				browseLan(ctx, network, func(p phone) {
					mu.Lock()
					if len(seen) < 32 {
						seen[p.IP] = p
					}
					mu.Unlock()
				})
			})
		}
		probes.Wait()
		if ctx.Err() != nil {
			return
		}
		h.refreshLAN(seen)
		sleepCtx(ctx, 2500*time.Millisecond)
	}
}

type lanInvite struct {
	ip, pin       string
	port          int
	manual        bool
	localOnly     bool
	legacyQR      bool
	source        string
	channel       string
}

var errLegacyPairingCode = errors.New("this QR code uses the retired 6-digit pairing code; update the phone app")

// parseDeviceInvite parses a v2 QR code: ddremote://lan?v=2&ip=<IPv4>&port=<1-65535>&key=<64 hex>.
// The port may be omitted and defaults to 47820. v1 QR codes are rejected explicitly.
func parseDeviceInvite(payload, channel string) (lanInvite, error) {
	if len(payload) > 320 {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	u, err := url.Parse(payload)
	if err != nil || u.Scheme != "ddremote" || u.User != nil || u.Path != "" || u.Fragment != "" {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	if u.Host != channel {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	query, err := url.ParseQuery(u.RawQuery)
	if err != nil {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	if len(query["v"]) != 1 {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	version := query.Get("v")
	if version == "1" {
		return lanInvite{legacyQR: true}, errLegacyPairingCode
	}
	if len(query["ip"]) != 1 || len(query["key"]) != 1 ||
		len(query["port"]) > 1 || len(query["code"]) > 0 {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	for key := range query {
		if key != "v" && key != "ip" && key != "key" && key != "port" {
			return lanInvite{}, errors.New("invalid local pairing invitation")
		}
	}
	if version != "2" {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	addr, err := netip.ParseAddr(strings.TrimSpace(query.Get("ip")))
	if err != nil || !pairingEndpoint(addr, channel) {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	port := defaultPhonePort
	if rawPort, ok := query["port"]; ok {
		parsed, parseErr := strconv.Atoi(rawPort[0])
		if parseErr != nil || !validPort(parsed) {
			return lanInvite{}, errors.New("invalid local pairing invitation")
		}
		port = parsed
	}
	if !validPort(port) {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	pin := strings.TrimSpace(query.Get("key"))
	if !isValidSha256Hex(pin) || pin != strings.ToLower(pin) {
		return lanInvite{}, errors.New("invalid local pairing invitation")
	}
	return lanInvite{
		ip: addr.Unmap().String(), port: port, pin: pin, channel: channel, source: "qr",
	}, nil
}

var errLANKeyMismatch = errors.New("local device key fingerprint differs")

// pairError is the stable structured error returned by controller pairing APIs.
type pairError struct {
	Status       int
	Code         string
	RetryAfterMs int64
}

func (e *pairError) Error() string { return e.Code }

func newPairError(status int, code string) *pairError {
	return &pairError{Status: status, Code: code}
}

func readPairError(status int, body []byte) *pairError {
	var shaped struct {
		Error        string `json:"error"`
		RetryAfterMs int64  `json:"retryAfterMs"`
	}
	_ = json.Unmarshal(body, &shaped)
	code := strings.TrimSpace(shaped.Error)
	if code == "" {
		code = "pairing_failed"
	}
	if shaped.RetryAfterMs < 0 {
		shaped.RetryAfterMs = 0
	}
	return &pairError{Status: status, Code: code, RetryAfterMs: shaped.RetryAfterMs}
}

// pairHTTP sends a pinned-TLS request to the phone's /api/pair. Certificate mismatch is always
// key_mismatch; the caller never auto-accepts a new certificate.
func (ps *proxySet) pairHTTP(ctx context.Context, invite lanInvite, payload map[string]any) ([]byte, *pairError) {
	addr, err := netip.ParseAddr(invite.ip)
	if err != nil || !pairingEndpoint(addr, invite.channel) || !validPort(invite.port) || !isValidSha256Hex(invite.pin) {
		return nil, newPairError(http.StatusBadRequest, "invalid_device")
	}
	body, err := json.Marshal(payload)
	if err != nil {
		return nil, newPairError(http.StatusBadRequest, "invalid_request")
	}
	defer clear(body)
	target := makePhoneTarget(addr, invite.port)
	target.Path = "/api/pair"
	req, err := http.NewRequestWithContext(ctx, http.MethodPost, target.String(), bytes.NewReader(body))
	if err != nil {
		return nil, newPairError(http.StatusBadRequest, "invalid_request")
	}
	req.Header.Set("Content-Type", "application/json")
	transport := &http.Transport{
		DialContext: ps.dial,
		TLSClientConfig: &tls.Config{
			MinVersion:         tls.VersionTLS12,
			InsecureSkipVerify: true, // Verify the owner's pinned key independently of DNS and CA names.
			VerifyPeerCertificate: func(raw [][]byte, _ [][]*x509.Certificate) error {
				if len(raw) != 0 {
					if cert, err := x509.ParseCertificate(raw[0]); err == nil {
						hash := sha256.Sum256(cert.RawSubjectPublicKeyInfo)
						if subtle.ConstantTimeCompare([]byte(hex.EncodeToString(hash[:])), []byte(invite.pin)) == 1 {
							return nil
						}
					}
				}
				return errLANKeyMismatch
			},
		},
	}
	defer transport.CloseIdleConnections()
	res, err := transport.RoundTrip(req)
	if err != nil {
		if errors.Is(err, errLANKeyMismatch) {
			return nil, newPairError(http.StatusPreconditionFailed, "key_mismatch")
		}
		if errors.Is(err, context.DeadlineExceeded) || errors.Is(ctx.Err(), context.DeadlineExceeded) {
			return nil, newPairError(http.StatusGatewayTimeout, "phone_timeout")
		}
		return nil, newPairError(http.StatusBadGateway, "phone_unreachable")
	}
	defer res.Body.Close()
	data, readErr := io.ReadAll(io.LimitReader(res.Body, 8192))
	if readErr != nil {
		return nil, newPairError(http.StatusBadGateway, "phone_unreachable")
	}
	if res.StatusCode != http.StatusOK {
		return nil, readPairError(res.StatusCode, data)
	}
	return data, nil
}

type pairProbe struct {
	PairingOpen        bool   `json:"pairingOpen"`
	ExpiresAtMs        int64  `json:"expiresAtMs"`
	PasswordRequired   bool   `json:"passwordRequired"`
	TrustedEnvironment bool   `json:"trustedEnvironment"`
	PhoneName          string `json:"phoneName"`
	PhoneModel         string `json:"phoneModel"`
}

// probePair asks only whether a pairing window is open and whether a password is required. It never
// creates trust or a token on the host and never counts as a password failure.
func (ps *proxySet) probePair(ctx context.Context, invite lanInvite, device Device) (pairProbe, *pairError) {
	data, perr := ps.pairHTTP(ctx, invite, map[string]any{
		"action": "probe", "expectedKey": invite.pin, "device": device,
	})
	if perr != nil {
		return pairProbe{}, perr
	}
	var probe pairProbe
	if err := json.Unmarshal(data, &probe); err != nil || !probe.PairingOpen {
		return pairProbe{}, newPairError(http.StatusBadGateway, "invalid_pairing_response")
	}
	return probe, nil
}

// pairInvite performs the formal pairing request. The password is only sent in this TLS body and is
// never stored, logged or returned. The returned phone carries its normalized IP and actual port.
func (ps *proxySet) pairInvite(ctx context.Context, invite lanInvite, device Device, password string) (phone, *pairError) {
	var private key.NodePrivate
	var controllerKey string
	if ps.accountless != nil && !invite.localOnly {
		private = key.NewNode()
		controllerKey = private.Public().String()
	}
	via := "ip"
	if invite.source == "qr" || (!invite.manual && invite.source == "") {
		via = "qr"
	}
	payload := map[string]any{
		"action": "pair", "password": password, "via": via, "expectedKey": invite.pin, "device": device,
	}
	if controllerKey != "" {
		payload["accountlessKey"] = controllerKey
	}
	data, perr := ps.pairHTTP(ctx, invite, payload)
	if perr != nil {
		return phone{}, perr
	}
	var paired struct {
		Token                 string `json:"token"`
		PhoneName             string `json:"phoneName"`
		PhoneModel            string `json:"phoneModel"`
		AccountlessConnection string `json:"accountlessConnection"`
	}
	if json.Unmarshal(data, &paired) != nil || len(paired.Token) < 32 || len(paired.Token) > 128 {
		return phone{}, newPairError(http.StatusBadGateway, "invalid_pairing_response")
	}
	p := phone{
		Name: "DD-Remote", IP: invite.ip, Port: invite.port, Online: true, Route: "lan",
		DisplayName: strings.TrimSpace(paired.PhoneName), Model: strings.TrimSpace(paired.PhoneModel),
	}
	if addr, err := netip.ParseAddr(invite.ip); err == nil && tsaddr.IsTailscaleIP(addr) {
		p.Route = ""
		p.Port = defaultPhonePort
	}
	if ps.pinFor(invite.ip) != invite.pin {
		if err := ps.resetPin(invite.ip, invite.pin, false); err != nil {
			return phone{}, newPairError(http.StatusInternalServerError, "save_failed")
		}
	}
	if addr, err := netip.ParseAddr(invite.ip); err == nil && lanAddress(addr) {
		if err := ps.updateStoredPort(invite.ip, invite.port); err != nil {
			return phone{}, newPairError(http.StatusInternalServerError, "save_failed")
		}
	}
	// The host includes cross-network access only when its owner enabled it and it was ready at pairing time.
	if controllerKey != "" && paired.AccountlessConnection != "" {
		address := tailcat.Addr(paired.AccountlessConnection)
		info, err := tailcat.ParseAddr(address)
		if err == nil && len(info.Region) > 0 && !info.PresharedKey.IsZero() {
			p.IP, p.Route, p.Port = accountlessID(invite.pin).String(), "accountless", defaultPhonePort
			if err := ps.accountless.put(p.IP, accountlessPeer{Phone: p, Addr: address, Key: private}); err != nil {
				return phone{}, newPairError(http.StatusInternalServerError, "save_failed")
			}
			if ps.pinFor(p.IP) != invite.pin {
				if err := ps.resetPin(p.IP, invite.pin, false); err != nil {
					return phone{}, newPairError(http.StatusInternalServerError, "save_failed")
				}
			}
		}
	}
	if err := ps.writeToken(invite.ip, invite.pin, paired.Token); err != nil {
		return phone{}, newPairError(http.StatusInternalServerError, "save_failed")
	}
	if p.Route == "accountless" {
		if ps.hub != nil {
			ps.hub.rememberLAN(phone{
				Name: p.Name, IP: invite.ip, Port: invite.port, Online: true, Route: "lan",
				DisplayName: p.DisplayName, Model: p.Model,
			})
		}
	}
	return p, nil
}

type lanDevice struct {
	phone
	expires time.Time
}

func (h *hub) hasDiscoveredLAN(ip string) bool {
	h.mu.Lock()
	defer h.mu.Unlock()
	entry, ok := h.lan[ip]
	return ok && time.Now().Before(entry.expires)
}

func (h *hub) hasPairingDevice(addr netip.Addr, channel string) bool {
	if channel == "tailscale" {
		return h.hasPhone(addr.String())
	}
	return onLAN(addr) || h.hasDiscoveredLAN(addr.String())
}

func (h *hub) refreshLAN(seen map[string]phone) {
	type portUpdate struct {
		ip   string
		port int
	}
	h.mu.Lock()
	now := time.Now()
	changed := h.expireLANLocked(now)
	var updates []portUpdate
	for ip, p := range seen {
		if !lanAddress(mustAddr(ip)) || !validPort(p.Port) {
			continue
		}
		prev, existed := h.lan[ip]
		if len(h.lan) < 64 || existed {
			if !existed || prev.phone != p {
				changed = true
			}
			if !existed || prev.Port != p.Port || time.Now().After(prev.expires) {
				updates = append(updates, portUpdate{ip: ip, port: p.Port})
			}
			h.lan[ip] = lanDevice{phone: p, expires: now.Add(lanLease)}
		}
	}
	if changed {
		h.publishSnapshotLocked()
		h.wakePresence()
	}
	callback := h.onLANPort
	h.mu.Unlock()
	if callback != nil {
		for _, update := range updates {
			callback(update.ip, update.port)
		}
	}
}

func mustAddr(ip string) netip.Addr {
	addr, _ := netip.ParseAddr(ip)
	return addr
}

func (h *hub) rememberLAN(p phone) {
	if p.Port == 0 {
		p.Port = defaultPhonePort
	}
	h.refreshLAN(map[string]phone{p.IP: p})
}

func (h *hub) expireLANLocked(now time.Time) bool {
	changed := false
	for ip, entry := range h.lan {
		if !now.Before(entry.expires) {
			delete(h.lan, ip)
			changed = true
		}
	}
	return changed
}

// Discovery records supply candidate routes. The shell snapshot applies confirmed presence separately.
func (h *hub) phonesLocked() []phone {
	result := slices.Clone(h.phones)
	for _, p := range h.accountless {
		if p.Port == 0 {
			p.Port = defaultPhonePort
		}
		result = append(result, p)
	}
	now := time.Now()
	for _, entry := range h.lan {
		if now.Before(entry.expires) {
			p := entry.phone
			if p.Port == 0 {
				p.Port = defaultPhonePort
			}
			result = append(result, p)
		}
	}
	slices.SortFunc(result, func(a, b phone) int {
		if c := strings.Compare(a.Name, b.Name); c != 0 {
			return c
		}
		return strings.Compare(a.IP, b.IP)
	})
	return result
}

func (ps *proxySet) adoptKnownLANKey(ip, key string) bool {
	addr, err := netip.ParseAddr(ip)
	if err != nil || !lanAddress(addr) {
		return false
	}
	for _, entry := range ps.allPins() {
		old, err := netip.ParseAddr(entry.IP)
		if err == nil && lanAddress(old) && entry.Pin == key {
			return ps.resetPin(ip, key, false) == nil
		}
	}
	return false
}