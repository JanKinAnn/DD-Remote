// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"net"
	"net/http"
	"net/http/httptest"
	"net/netip"
	"strings"
	"testing"

	"golang.org/x/net/dns/dnsmessage"
)

func TestParseDeviceInviteV2(t *testing.T) {
	key := strings.Repeat("a1", 32)
	invite, err := parseDeviceInvite("ddremote://lan?v=2&ip=192.168.1.23&port=47821&key="+key, "lan")
	if err != nil || invite.ip != "192.168.1.23" || invite.port != 47821 || invite.pin != key || invite.source != "qr" {
		t.Fatalf("explicit port invite = %+v, err=%v", invite, err)
	}
	invite, err = parseDeviceInvite("ddremote://lan?v=2&ip=192.168.1.23&key="+key, "lan")
	if err != nil || invite.port != defaultPhonePort {
		t.Fatalf("default port invite = %+v, err=%v", invite, err)
	}
	if _, err := parseDeviceInvite("ddremote://lan?v=2&ip=192.168.1.23&port=&key="+key, "lan"); err == nil {
		t.Fatal("empty port accepted")
	}
	if _, err := parseDeviceInvite("ddremote://lan?v=1&ip=192.168.1.23&key="+key+"&code=123456", "lan"); !errors.Is(err, errLegacyPairingCode) {
		t.Fatalf("legacy v1 err = %v, want errLegacyPairingCode", err)
	}
	for _, raw := range []string{
		"ddremote://lan?v=2&ip=127.0.0.1&key=" + key,
		"ddremote://lan?v=2&ip=169.254.1.2&key=" + key,
		"ddremote://lan?v=2&ip=192.168.1.23&port=0&key=" + key,
		"ddremote://lan?v=2&ip=192.168.1.23&port=65536&key=" + key,
		"ddremote://lan?v=2&ip=192.168.1.23&key=" + strings.ToUpper(key),
		"ddremote://lan?v=2&ip=192.168.1.23&key=" + key + "&extra=1",
		"ddremote://tailscale?v=2&ip=192.168.1.23&key=" + key,
		"https://lan?v=2&ip=192.168.1.23&key=" + key,
	} {
		if _, err := parseDeviceInvite(raw, "lan"); err == nil {
			t.Fatalf("parseDeviceInvite(%q) succeeded", raw)
		}
	}
}

func TestLanAnswerUsesSRVPort(t *testing.T) {
	service := dnsmessage.MustNewName(lanService)
	instance := dnsmessage.MustNewName("dd-phone." + lanService)
	msg := dnsmessage.Message{
		Header:  dnsmessage.Header{Response: true},
		Answers: []dnsmessage.Resource{{Header: dnsmessage.ResourceHeader{Name: service, Type: dnsmessage.TypePTR, Class: dnsmessage.ClassINET, TTL: 120}, Body: &dnsmessage.PTRResource{PTR: instance}}},
		Additionals: []dnsmessage.Resource{{
			Header: dnsmessage.ResourceHeader{Name: instance, Type: dnsmessage.TypeSRV, Class: dnsmessage.ClassINET, TTL: 120},
			Body:   &dnsmessage.SRVResource{Port: 47831, Target: instance},
		}},
	}
	packet, err := msg.Pack()
	if err != nil {
		t.Fatal(err)
	}
	name, port, ok := lanAnswer(packet)
	if !ok || name != "dd-phone" || port != 47831 {
		t.Fatalf("lanAnswer = %q %d %v", name, port, ok)
	}
	msg.Additionals = nil
	packet, _ = msg.Pack()
	if _, _, ok := lanAnswer(packet); ok {
		t.Fatal("PTR without SRV accepted")
	}
}

func TestPairedDevicePortPersistsAndUpdatesTarget(t *testing.T) {
	ps := &proxySet{dir: t.TempDir(), byIP: map[netip.Addr]*proxy{}}
	ip := "192.168.1.23"
	if port := ps.portFor(ip); port != defaultPhonePort {
		t.Fatalf("initial port = %d", port)
	}
	_, target, err := ps.targetFor(ip, 0)
	if err != nil || target.Host != "192.168.1.23:47820" {
		t.Fatalf("initial target = %v, %v", target, err)
	}
	if err := ps.updateStoredPort(ip, 47822); err != nil {
		t.Fatal(err)
	}
	_, target, err = ps.targetFor(ip, 0)
	if err != nil || target.Host != "192.168.1.23:47822" {
		t.Fatalf("updated target = %v, %v", target, err)
	}
	_, explicit, err := ps.targetFor(ip, 47899)
	if err != nil || explicit.Host != "192.168.1.23:47899" {
		t.Fatalf("explicit target = %v, %v", explicit, err)
	}
	restarted := &proxySet{dir: ps.dir, byIP: map[netip.Addr]*proxy{}}
	if port := restarted.portFor(ip); port != 47822 {
		t.Fatalf("persisted port = %d, want 47822", port)
	}
}

func TestPairHTTPPinnedTLSAndErrors(t *testing.T) {
	var lastPassword string
	srv := httptest.NewTLSServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		var body map[string]any
		_ = json.NewDecoder(r.Body).Decode(&body)
		if body["action"] == "wrong" {
			w.WriteHeader(http.StatusTooManyRequests)
			_ = json.NewEncoder(w).Encode(map[string]any{"error": "password_throttled", "retryAfterMs": 30000})
			return
		}
		lastPassword, _ = body["password"].(string)
		_ = json.NewEncoder(w).Encode(map[string]any{"ok": true})
	}))
	defer srv.Close()
	sum := sha256.Sum256(srv.Certificate().RawSubjectPublicKeyInfo)
	pin := hex.EncodeToString(sum[:])
	addr := srv.Listener.Addr().(*net.TCPAddr)
	ps := &proxySet{
		dir: t.TempDir(),
		dialFn: func(ctx context.Context, network, _ string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, "tcp", addr.String())
		},
	}
	invite := lanInvite{ip: "192.168.1.23", port: 47821, pin: pin, channel: "lan"}
	if _, perr := ps.pairHTTP(context.Background(), invite, map[string]any{"action": "probe"}); perr != nil {
		t.Fatalf("valid pinned request failed: %+v", perr)
	}
	bad := invite
	bad.pin = strings.Repeat("00", 32)
	if _, perr := ps.pairHTTP(context.Background(), bad, map[string]any{"action": "probe"}); perr == nil || perr.Code != "key_mismatch" {
		t.Fatalf("bad pin error = %+v", perr)
	}
	if _, perr := ps.pairHTTP(context.Background(), invite, map[string]any{"action": "wrong"}); perr == nil || perr.Code != "password_throttled" || perr.RetryAfterMs != 30000 {
		t.Fatalf("throttle error = %+v", perr)
	}
	if _, perr := ps.pairHTTP(context.Background(), invite, map[string]any{"action": "pair", "password": "secret"}); perr != nil || lastPassword != "secret" {
		t.Fatalf("pair request failed: %+v, password seen=%q", perr, lastPassword)
	}
}