// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"net"
	"net/http"
	"net/netip"
	"strconv"
	"sync"
	"time"

	"tailscale.com/net/tsaddr"
)

const presenceLease = 15 * time.Second
const presenceRefreshWait = 10 * time.Second

type presenceResult uint8

const (
	presenceUnconfirmed presenceResult = iota
	presenceConfirmed
	presenceRejected
	presenceUnpaired
)

var errPresenceKey = errors.New("presence host key did not match")

// markPresent counts a phone as online now, as one that just answered pairing, without waiting for the next round.
func (h *hub) markPresent(ip string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.markPresentLocked(ip, time.Now())
}

func (h *hub) markPresentLocked(ip string, now time.Time) {
	wasOnline := now.Before(h.presence[ip])
	h.presence[ip] = now.Add(presenceLease)
	if !wasOnline {
		h.publishSnapshotLocked()
	}
}

// clearPresence drops cached online leases immediately (e.g. when the owner forgets a device).
func (h *hub) clearPresence(ips ...string) {
	h.mu.Lock()
	defer h.mu.Unlock()
	h.presenceGeneration++
	changed := false
	for _, ip := range ips {
		if h.presenceChecking[ip] {
			delete(h.presenceChecking, ip)
			changed = true
		}
		delete(h.presenceChecked, ip)
		if _, ok := h.presence[ip]; ok {
			delete(h.presence, ip)
			changed = true
		}
	}
	if changed {
		h.publishSnapshotLocked()
	}
	h.wakePresence()
}

func (h *hub) wakePresence() {
	select {
	case h.presenceWake <- struct{}{}:
	default:
	}
}

func (h *hub) watchPresence(ctx context.Context, targets func() []string, check func(context.Context, string) presenceResult) {
	var refresh chan struct{}
	for ctx.Err() == nil {
		addresses := targets()
		h.mu.Lock()
		now := time.Now()
		generation := h.presenceGeneration
		changed := h.expireLANLocked(now)
		for ip, until := range h.presence {
			if !now.Before(until) {
				delete(h.presence, ip)
				changed = true
			}
		}
		for _, ip := range addresses {
			if refresh != nil || !h.presenceChecked[ip] {
				h.presenceChecking[ip] = true
				changed = true
			}
		}
		if changed {
			h.publishSnapshotLocked()
		}
		h.mu.Unlock()

		var checks sync.WaitGroup
		for _, ip := range addresses {
			checks.Go(func() {
				probe, cancel := context.WithTimeout(ctx, presenceTimeout(ip))
				defer cancel()
				result := check(probe, ip)
				h.mu.Lock()
				defer h.mu.Unlock()
				checking := h.presenceChecking[ip]
				delete(h.presenceChecking, ip)
				if h.presenceGeneration != generation || ctx.Err() != nil {
					if checking {
						h.publishSnapshotLocked()
					}
					return
				}
				h.presenceChecked[ip] = true
				// Publish each answer as it arrives. A timeout keeps the last confirmed lease; an identity
				// or authorization rejection invalidates it immediately.
				switch result {
				case presenceConfirmed:
					now := time.Now()
					checking = checking || !now.Before(h.presence[ip])
					h.presence[ip] = now.Add(presenceLease)
				case presenceRejected, presenceUnpaired:
					if _, ok := h.presence[ip]; ok {
						delete(h.presence, ip)
						checking = true
					}
				}
				if checking {
					h.publishSnapshotLocked()
				}
			})
		}
		checks.Wait()

		if refresh != nil {
			close(refresh)
			refresh = nil
		}

		timer := time.NewTimer(5 * time.Second)
		select {
		case refresh = <-h.presenceChecks:
		case <-h.presenceWake:
		case <-timer.C:
		case <-ctx.Done():
		}
		timer.Stop()
	}
}

func presenceTimeout(ip string) time.Duration {
	addr, _ := netip.ParseAddr(ip)
	if accountlessPrefix.Contains(addr) {
		// The first attempt includes relay registration, a WireGuard handshake, and HTTPS.
		return 9 * time.Second
	}
	return 6 * time.Second
}

func (h *hub) refreshPresence(ctx context.Context) bool {
	done := make(chan struct{})
	select {
	case h.presenceChecks <- done:
	case <-ctx.Done():
		return false
	}
	select {
	case <-done:
		return true
	case <-ctx.Done():
		return false
	}
}

func (ps *proxySet) presenceTargets() []string {
	ps.mu.Lock()
	pins := ps.pinsLocked()
	ps.mu.Unlock()
	ps.hub.mu.Lock()
	phones := ps.hub.phonesLocked()
	tailnet := ps.hub.state["state"]
	ps.hub.mu.Unlock()
	active := make(map[string]bool, len(phones))
	for _, p := range phones {
		active[p.IP] = true
	}
	targets := make([]string, 0, len(pins))
	for ip, pin := range pins {
		addr, _ := netip.ParseAddr(ip)
		// A paired LAN address can answer before discovery. dialLan still requires an attached local subnet.
		if ps.tokens != nil && ps.tokens.get(pin) == "" {
			continue
		}
		if active[ip] || lanAddress(addr) || (tsaddr.IsTailscaleIP(addr) && (tailnet == "starting" || tailnet == "running")) {
			targets = append(targets, ip)
		}
	}
	return targets
}

// Ask only previously paired hosts. The response carries no device metadata and renews no remote session.
func (ps *proxySet) checkPresence(ctx context.Context, ip string) presenceResult {
	pin := ps.pinFor(ip)
	token := ps.tokens.get(pin)
	if token == "" {
		return presenceUnpaired
	}
	result := ps.awaitPresence(ctx, ip, ps.portFor(ip), pin, token)
	if ps.pinFor(ip) != pin || ps.tokens.get(pin) != token {
		return presenceUnconfirmed
	}
	return result
}

// An unavailable route can fail immediately while the phone or the local network is still waking up.
// Retry transient errors within the caller's deadline. An authorization or key failure is conclusive.
func (ps *proxySet) awaitPresence(ctx context.Context, ip string, port int, pin, token string) presenceResult {
	for ctx.Err() == nil {
		if result := ps.probePresence(ctx, ip, port, pin, token); result != presenceUnconfirmed {
			return result
		}
		sleepCtx(ctx, 750*time.Millisecond)
	}
	return presenceUnconfirmed
}

func (ps *proxySet) probePresence(ctx context.Context, ip string, port int, pin, token string) presenceResult {
	addr, err := netip.ParseAddr(ip)
	if err != nil || !phoneEndpoint(addr) || !validPort(port) {
		return presenceRejected
	}
	if tsaddr.IsTailscaleIP(addr) || accountlessPrefix.Contains(addr) {
		port = defaultPhonePort
	}
	target := makePhoneTarget(addr, port)
	target.Path = "/api/presence"
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, target.String(), nil)
	if err != nil {
		return presenceRejected
	}
	req.Header.Set("Authorization", "Bearer "+token)
	transport := &http.Transport{
		DialContext: func(dialCtx context.Context, network, address string) (net.Conn, error) {
			if ps.dialFn == nil && ps.accountless != nil && accountlessPrefix.Contains(addr) {
				port, _ := strconv.ParseUint(target.Port(), 10, 16)
				// The transport may detach a dial from its request. Keep presence retries within this probe's budget.
				return ps.accountless.dialPresence(ctx, ip, uint16(port))
			}
			return ps.dial(dialCtx, network, address)
		},
		TLSClientConfig: &tls.Config{
			MinVersion: tls.VersionTLS12, InsecureSkipVerify: true,
			VerifyPeerCertificate: func(raw [][]byte, _ [][]*x509.Certificate) error {
				if err := verifyPhoneKey(pin, raw); err != nil {
					return errPresenceKey
				}
				return nil
			},
		},
		DisableKeepAlives: true,
	}
	res, err := transport.RoundTrip(req)
	if err != nil {
		if errors.Is(err, errPresenceKey) {
			return presenceRejected
		}
		return presenceUnconfirmed
	}
	defer res.Body.Close()
	if res.StatusCode == http.StatusUnauthorized || res.StatusCode == http.StatusForbidden {
		return presenceUnpaired
	}
	if res.StatusCode == http.StatusNoContent {
		return presenceConfirmed
	}
	return presenceUnconfirmed
}
