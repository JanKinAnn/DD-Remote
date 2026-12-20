// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"encoding/json"
	"testing"
	"time"
)

func TestLANTransportOverridesRouteInSnapshot(t *testing.T) {
	h := newHub("test")
	const ip = "192.168.1.23"
	h.rememberLAN(phone{Name: "Tablet", IP: ip, Port: 47820, Route: "lan", Online: true})
	h.mu.Lock()
	h.presence[ip] = time.Now().Add(time.Minute)
	h.mu.Unlock()

	routeOf := func() string {
		var snapshot struct {
			Phones []phone `json:"phones"`
		}
		if err := json.Unmarshal(h.snapshot(), &snapshot); err != nil {
			t.Fatalf("snapshot JSON: %v", err)
		}
		for _, p := range snapshot.Phones {
			if p.IP == ip {
				return p.Route
			}
		}
		t.Fatalf("phone %s missing from snapshot", ip)
		return ""
	}

	if got := routeOf(); got != "lan" {
		t.Fatalf("initial route = %q, want lan", got)
	}
	h.setLANTransport(ip, "easytier")
	if got := routeOf(); got != "easytier" {
		t.Fatalf("EasyTier route = %q, want easytier", got)
	}
	h.setLANTransport(ip, "lan")
	if got := routeOf(); got != "lan" {
		t.Fatalf("restored route = %q, want lan", got)
	}
	// Public addresses are not LAN routes and must not be marked as EasyTier LAN transports.
	h.setLANTransport("8.8.8.8", "easytier")
	h.mu.Lock()
	_, marked := h.lanTransport["8.8.8.8"]
	h.mu.Unlock()
	if marked {
		t.Fatal("public address recorded as LAN transport")
	}
}