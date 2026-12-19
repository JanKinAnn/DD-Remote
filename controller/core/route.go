// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"context"
	"net/netip"
	"net/url"
	"slices"
	"time"
)

func (ps *proxySet) endpoint(address string) string {
	addr, err := netip.ParseAddr(address)
	if err != nil {
		return ""
	}
	ps.mu.Lock()
	p := ps.byIP[addr]
	ps.mu.Unlock()
	if p == nil {
		return ""
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	return p.target.Host
}

func (ps *proxySet) reroute(ctx context.Context, address string) (string, bool) {
	anchor, err := netip.ParseAddr(address)
	if err != nil || ps.hub == nil {
		return "", false
	}
	expected := ps.pinFor(address)
	ps.mu.Lock()
	p := ps.byIP[anchor]
	ps.mu.Unlock()
	if p == nil || expected == "" || !p.routeMu.TryLock() {
		return "", false
	}
	defer p.routeMu.Unlock()
	p.mu.Lock()
	currentIP := p.target.Hostname()
	currentPort := 0
	if endpoint, err := netip.ParseAddrPort(p.target.Host); err == nil {
		currentIP = endpoint.Addr().String()
		currentPort = int(endpoint.Port())
	}
	p.mu.Unlock()
	target := ps.findRoute(ctx, anchor, currentIP, currentPort, expected, false)
	if target != nil {
		return ps.setRoute(anchor, p, target)
	}
	if accountlessPrefix.Contains(anchor) {
		_, target, err := ps.targetFor(address, 0)
		if err == nil {
			return ps.setRoute(anchor, p, target)
		}
	}
	return "", false
}

// A viewer is opened only after a reachable endpoint has proved the phone's identity. hintPort is an
// explicit LAN port supplied by /api/connect; when zero the stored paired port (or 47820) is used.
func (ps *proxySet) findRoute(ctx context.Context, anchor netip.Addr, current string, hintPort int, expected string, connecting bool) *url.URL {
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	allPins := ps.allPins()
	pins := make(map[string]string)
	for _, entry := range allPins {
		pins[entry.IP] = entry.Pin
	}

	ps.hub.mu.Lock()
	phones := ps.hub.phonesLocked()
	ps.hub.mu.Unlock()
	if connecting {
		// A paired address can answer before LAN discovery or before Tailscale publishes a peer list.
		for ip, pin := range pins {
			if pin != expected || slices.ContainsFunc(phones, func(p phone) bool { return p.IP == ip }) {
				continue
			}
			addr, _ := netip.ParseAddr(ip)
			p := phone{IP: ip}
			if lanAddress(addr) {
				p.Route = "lan"
			} else if accountlessPrefix.Contains(addr) {
				p.Route = "accountless"
			}
			phones = append(phones, p)
		}
	}
	// Discovery can expire while a session over the same Wi-Fi still works.
	// Probe the current LAN address before switching away from it.
	if addr, err := netip.ParseAddr(current); !connecting && err == nil && lanAddress(addr) &&
		!slices.ContainsFunc(phones, func(p phone) bool { return p.IP == current && p.Online && p.Route == "lan" }) {
		phones = append(phones, phone{IP: current, Online: true, Route: "lan"})
	}
	// Prefer an available LAN route. On the same transport, keep a working endpoint.
	slices.SortStableFunc(phones, func(a, b phone) int {
		rank := func(p phone) int {
			if p.Route == "lan" {
				if p.IP == current {
					return 0
				}
				if pins[p.IP] == expected {
					return 1
				}
				return 2
			}
			if p.IP == current {
				return 3
			}
			if pins[p.IP] == expected {
				return 4
			}
			return 5
		}
		return rank(a) - rank(b)
	})
	type probeResult struct {
		index int
		ok    bool
	}
	results := make(chan probeResult, len(phones))
	type candidate struct {
		target *url.URL
		ip     string
		port   int
	}
	var targets []candidate
	var token string
	if connecting && ps.tokens != nil {
		token = ps.tokens.get(expected)
	}
	for _, phone := range phones {
		if !phone.Online && phone.Route != "accountless" && (!connecting || pins[phone.IP] != expected) {
			continue
		}
		if !connecting && accountlessPrefix.Contains(anchor) && phone.Route != "lan" {
			continue
		}
		if known := pins[phone.IP]; known != "" && known != expected {
			continue
		}
		addr, err := netip.ParseAddr(phone.IP)
		if err != nil || addr.Zone() != "" || !phoneEndpoint(addr) {
			continue
		}
		port := defaultPhonePort
		if lanAddress(addr) {
			switch {
			case phone.IP == anchor.String() && hintPort != 0:
				port = hintPort
			case pins[phone.IP] != "":
				port = ps.portFor(phone.IP)
			case validPort(phone.Port):
				port = phone.Port
			default:
				port = ps.portFor(phone.IP)
			}
		}
		if !validPort(port) {
			continue
		}
		target := makePhoneTarget(addr, port)
		idx := len(targets)
		targets = append(targets, candidate{target: target, ip: phone.IP, port: port})
		go func(i int, ip string, port int) {
			// Allow dialLan's 3s wake window to finish for a locked phone on Wi-Fi; any faster route still wins after the 400ms grace period.
			timeout := 3500 * time.Millisecond
			if connecting {
				timeout = max(presenceTimeout(ip), 8*time.Second)
			}
			pctx, pcancel := context.WithTimeout(ctx, timeout)
			defer pcancel()
			if token != "" {
				answer := ps.awaitPresence(pctx, ip, port, expected, token)
				if answer == presenceConfirmed && ctx.Err() == nil && ps.pinFor(ip) == expected && ps.tokens.get(expected) == token {
					ps.hub.markPresent(ip)
				}
				// A host with the right key can also answer that it needs to pair again.
				results <- probeResult{index: i, ok: answer == presenceConfirmed || answer == presenceUnpaired}
				return
			}
			pin, err := ps.probeKeyAt(pctx, ip, port)
			results <- probeResult{index: i, ok: err == nil && pin == expected}
		}(idx, phone.IP, port)
		if len(targets) == 12 {
			break
		}
	}
	// Pick the highest-ranked candidate that responds. If a lower-ranked route (e.g., Tailscale) is already ready
	// while a higher-ranked route (e.g., a blackholed LAN IP) has not answered, wait only a brief grace window
	// before switching to the ready route instead of stalling for the full 1600ms timeout.
	done := make([]bool, len(targets))
	remaining := len(targets)
	bestOK := -1
	var grace <-chan time.Time
	var graceTimer *time.Timer
	defer func() {
		if graceTimer != nil {
			graceTimer.Stop()
		}
	}()
	for remaining > 0 {
		// Check whether every candidate ranked ahead of bestOK has already finished.
		if bestOK >= 0 {
			higherPending := false
			for i := 0; i < bestOK; i++ {
				if !done[i] {
					higherPending = true
					break
				}
			}
			if !higherPending {
				return targets[bestOK].target
			}
			if graceTimer == nil {
				graceTimer = time.NewTimer(400 * time.Millisecond)
				grace = graceTimer.C
			}
		}
		select {
		case <-ctx.Done():
			return nil
		case <-grace:
			if bestOK >= 0 {
				return targets[bestOK].target
			}
		case r := <-results:
			remaining--
			done[r.index] = true
			if r.ok && (bestOK < 0 || r.index < bestOK) {
				bestOK = r.index
			}
		}
	}
	if bestOK >= 0 {
		return targets[bestOK].target
	}
	return nil
}

func (ps *proxySet) setRoute(anchor netip.Addr, p *proxy, target *url.URL) (string, bool) {
	ps.mu.Lock()
	if ps.byIP[anchor] != p {
		ps.mu.Unlock()
		return "", false
	}
	p.mu.Lock()
	changed := p.target.Host != target.Host
	p.target = target
	p.mu.Unlock()
	ps.mu.Unlock()
	if changed {
		p.transport.CloseIdleConnections()
	}
	if endpoint, err := netip.ParseAddrPort(target.Host); err == nil {
		ip := endpoint.Addr().String()
		port := int(endpoint.Port())
		if lanAddress(endpoint.Addr()) && validPort(port) && ps.pinFor(ip) != "" && ps.portFor(ip) != port {
			_ = ps.updateStoredPort(ip, port)
		}
	}
	return target.Host, changed
}