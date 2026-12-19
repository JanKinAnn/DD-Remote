// SPDX-FileCopyrightText: 2026 ybblab
// SPDX-License-Identifier: Apache-2.0

package core

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"testing"
)

var errDialStub = errors.New("dial stub reached")

func TestDialLanEndpointRejectsInvalidAddress(t *testing.T) {
	routed := 0
	routedDial := func(context.Context, string) (net.Conn, error) {
		routed++
		return nil, errDialStub
	}
	for _, address := range []string{
		"192.168.1.23:0",
		"192.168.1.23:65536",
		"192.168.1.23",
		"127.0.0.1:47820",
		"8.8.8.8:47820",
		"[fd00::1]:47820",
		"not-an-address",
	} {
		if _, err := dialLanEndpoint(context.Background(), nil, address, nil, routedDial); err == nil {
			t.Fatalf("dialLanEndpoint(%q) succeeded, want an error", address)
		}
	}
	if routed != 0 {
		t.Fatalf("invalid addresses reached the routed dialer %d times", routed)
	}
}

func TestDialLanEndpointAcceptsDynamicLocalPort(t *testing.T) {
	networks := []lanNetwork{{prefix: netip.MustParsePrefix("192.168.1.10/24")}}
	directCalls := 0
	directDial := func(_ context.Context, _ net.TCPAddr, address string) (net.Conn, error) {
		directCalls++
		if address != "192.168.1.23:47821" {
			t.Fatalf("direct dial address = %s, want 192.168.1.23:47821", address)
		}
		return nil, errDialStub
	}
	routedDial := func(context.Context, string) (net.Conn, error) {
		t.Fatal("unexpected routed fallback")
		return nil, errDialStub
	}
	_, err := dialLanEndpoint(context.Background(), networks, "192.168.1.23:47821", directDial, routedDial)
	if !errors.Is(err, errDialStub) || directCalls != 1 {
		t.Fatalf("dynamic port: err=%v direct=%d", err, directCalls)
	}
}

func TestDialLanEndpointUsesDirectDialerOnLocalSubnet(t *testing.T) {
	networks := []lanNetwork{{prefix: netip.MustParsePrefix("192.168.1.10/24")}}
	directCalls := 0
	directDial := func(_ context.Context, local net.TCPAddr, address string) (net.Conn, error) {
		directCalls++
		if got := local.IP.String(); got != "192.168.1.10" {
			t.Fatalf("direct dial local address = %s, want 192.168.1.10", got)
		}
		if address != "192.168.1.23:47820" {
			t.Fatalf("direct dial address = %s, want 192.168.1.23:47820", address)
		}
		return nil, errDialStub
	}
	routed := 0
	routedDial := func(context.Context, string) (net.Conn, error) {
		routed++
		return nil, errDialStub
	}
	_, err := dialLanEndpoint(context.Background(), networks, "192.168.1.23:47820", directDial, routedDial)
	if !errors.Is(err, errDialStub) || directCalls != 1 || routed != 0 {
		t.Fatalf("on-link target: err=%v direct=%d routed=%d", err, directCalls, routed)
	}
}

func TestDialLanEndpointFallsBackToSystemRoute(t *testing.T) {
	networks := []lanNetwork{{prefix: netip.MustParsePrefix("192.168.31.10/24")}}
	direct := 0
	directDial := func(context.Context, net.TCPAddr, string) (net.Conn, error) {
		direct++
		return nil, errDialStub
	}
	routed := 0
	routedDial := func(_ context.Context, address string) (net.Conn, error) {
		routed++
		if address != "192.168.1.23:47820" {
			t.Fatalf("routed dial address = %s, want 192.168.1.23:47820", address)
		}
		return nil, errDialStub
	}
	_, err := dialLanEndpoint(context.Background(), networks, "192.168.1.23:47820", directDial, routedDial)
	if !errors.Is(err, errDialStub) || direct != 0 || routed != 1 {
		t.Fatalf("off-link target: err=%v direct=%d routed=%d", err, direct, routed)
	}
}