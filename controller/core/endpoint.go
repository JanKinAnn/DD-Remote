// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"encoding/json"
	"errors"
	"net"
	"net/netip"
	"net/url"
	"os"
	"path/filepath"
	"strconv"
	"strings"

	"tailscale.com/net/tsaddr"
)

// defaultPhonePort is the default DD-Remote port on the phone. LAN devices may move to another port when
// 47820 is busy; Tailscale and accountless devices always keep this external port.
const defaultPhonePort = 47820

const devicePortsFile = "device_ports.json"

func validPort(port int) bool { return port >= 1 && port <= 65535 }

// parseIPPortInput accepts "IPv4", "IPv4:port", "IPv6" and "[IPv6]:port". A missing port uses fallback
// (or 47820). Zones and malformed or out-of-range ports are rejected.
func parseIPPortInput(text string, fallback int) (netip.Addr, int, error) {
	text = strings.TrimSpace(text)
	if text == "" {
		return netip.Addr{}, 0, errors.New("invalid device address")
	}
	var addr netip.Addr
	port := fallback
	if parsed, err := netip.ParseAddr(text); err == nil {
		addr = parsed
	} else if parsed, err := netip.ParseAddrPort(text); err == nil {
		addr = parsed.Addr()
		explicit := int(parsed.Port())
		if fallback != 0 && fallback != explicit {
			return netip.Addr{}, 0, errors.New("address and port disagree")
		}
		port = explicit
	} else {
		return netip.Addr{}, 0, errors.New("invalid device address")
	}
	if addr.Zone() != "" {
		return netip.Addr{}, 0, errors.New("invalid device address")
	}
	addr = addr.Unmap()
	if port == 0 {
		port = defaultPhonePort
	}
	if !validPort(port) {
		return netip.Addr{}, 0, errors.New("invalid port")
	}
	return addr, port, nil
}

func phoneEndpoint(addr netip.Addr) bool {
	return addr.Zone() == "" &&
		(tsaddr.IsTailscaleIP(addr) || lanAddress(addr) || accountlessPrefix.Contains(addr))
}

func makePhoneTarget(addr netip.Addr, port int) *url.URL {
	return &url.URL{Scheme: "https", Host: net.JoinHostPort(addr.String(), strconv.Itoa(port))}
}

// phoneTarget keeps the historical fixed-port helper for callers that only have an address.
func phoneTarget(ip string) (netip.Addr, *url.URL, error) {
	addr, err := netip.ParseAddr(strings.TrimSpace(ip))
	if err != nil || !phoneEndpoint(addr) {
		return netip.Addr{}, nil, errors.New("invalid device address")
	}
	return addr, makePhoneTarget(addr, defaultPhonePort), nil
}

// targetFor resolves the endpoint of a phone: an explicit hint port, otherwise the saved LAN port, otherwise
// 47820. Tailscale and accountless devices always use the fixed external port 47820.
func (ps *proxySet) targetFor(ip string, hintPort int) (netip.Addr, *url.URL, error) {
	addr, err := netip.ParseAddr(strings.TrimSpace(ip))
	if err != nil || !phoneEndpoint(addr) {
		return netip.Addr{}, nil, errors.New("invalid device address")
	}
	port := hintPort
	if port == 0 {
		ps.mu.Lock()
		port = ps.portLocked(addr.String())
		ps.mu.Unlock()
	}
	if !validPort(port) {
		return netip.Addr{}, nil, errors.New("invalid port")
	}
	if tsaddr.IsTailscaleIP(addr) || accountlessPrefix.Contains(addr) {
		port = defaultPhonePort
	}
	return addr, makePhoneTarget(addr, port), nil
}

func (ps *proxySet) devicePortsLocked() map[string]int {
	if ps.devicePorts == nil {
		ps.devicePorts = map[string]int{}
		data, err := os.ReadFile(filepath.Join(ps.dir, devicePortsFile))
		if err == nil {
			var stored map[string]int
			if json.Unmarshal(data, &stored) == nil {
				for ip, port := range stored {
					addr, err := netip.ParseAddr(ip)
					if err == nil && lanAddress(addr) && validPort(port) {
						ps.devicePorts[addr.String()] = port
					}
				}
			}
		}
	}
	return ps.devicePorts
}

// portLocked is the LAN port of a paired device, or 47820 for legacy/non-LAN endpoints.
func (ps *proxySet) portLocked(ip string) int {
	addr, err := netip.ParseAddr(ip)
	if err == nil && lanAddress(addr) {
		if port := ps.devicePortsLocked()[addr.String()]; validPort(port) {
			return port
		}
	}
	return defaultPhonePort
}

func (ps *proxySet) portFor(ip string) int {
	addr, err := netip.ParseAddr(strings.TrimSpace(ip))
	if err != nil {
		return defaultPhonePort
	}
	ps.mu.Lock()
	defer ps.mu.Unlock()
	return ps.portLocked(addr.String())
}

// saveDevicePortLocked persists a LAN device's actual port. Older records without an entry read as 47820.
func (ps *proxySet) saveDevicePortLocked(ip string, port int) error {
	addr, err := netip.ParseAddr(ip)
	if err != nil || !lanAddress(addr) || !validPort(port) {
		return nil
	}
	norm := addr.String()
	ports := ps.devicePortsLocked()
	if ports[norm] == port {
		return nil
	}
	next := make(map[string]int, len(ports)+1)
	for k, v := range ports {
		next[k] = v
	}
	next[norm] = port
	data, err := json.Marshal(next)
	if err != nil {
		return err
	}
	if err := writeFileAtomic(filepath.Join(ps.dir, devicePortsFile), data, 0o600); err != nil {
		return err
	}
	ps.devicePorts = next
	return nil
}

// updateStoredPort changes a paired LAN device's port and retargets its open proxy without repeating pairing.
func (ps *proxySet) updateStoredPort(ip string, port int) error {
	addr, err := netip.ParseAddr(ip)
	if err != nil || !lanAddress(addr) || !validPort(port) {
		return nil
	}
	norm := addr.String()
	ps.mu.Lock()
	if ps.portLocked(norm) == port {
		ps.mu.Unlock()
		return nil
	}
	if err := ps.saveDevicePortLocked(norm, port); err != nil {
		ps.mu.Unlock()
		return err
	}
	p := ps.byIP[addr]
	if p != nil {
		p.mu.Lock()
		p.target = makePhoneTarget(addr, port)
		p.mu.Unlock()
		p.transport.CloseIdleConnections()
	}
	ps.mu.Unlock()
	if ps.hub != nil {
		ps.hub.push(map[string]any{"type": "phone_endpoint", "ip": norm, "port": port})
	}
	return nil
}

// noteDiscoveredLANPort updates only an already paired device, never creating trust from mDNS alone.
func (ps *proxySet) noteDiscoveredLANPort(ip string, port int) {
	addr, err := netip.ParseAddr(ip)
	if err != nil || !lanAddress(addr) || !validPort(port) {
		return
	}
	norm := addr.String()
	ps.mu.Lock()
	_, paired := ps.pinsLocked()[norm]
	ps.mu.Unlock()
	if paired {
		_ = ps.updateStoredPort(norm, port)
	}
}

// endpointPorts returns the saved LAN port map for tests and diagnostics.
func (ps *proxySet) endpointPorts() map[string]int {
	ps.mu.Lock()
	defer ps.mu.Unlock()
	out := map[string]int{}
	for ip := range ps.devicePortsLocked() {
		out[ip] = ps.portLocked(ip)
	}
	return out
}