package tun

import (
	"context"
	"net/netip"
	"testing"
	"time"

	"github.com/sagernet/sing-tun/gtcpip/header"
)

func TestTCPNatZeroWakeupWhenEmptyAndSweepsWhenActive(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	nat := newNatWithInterval(ctx, 15*time.Millisecond)
	if !nat.isEmpty() {
		t.Fatal("new TCPNat should start empty")
	}

	// Wait across multiple sweep intervals while empty: table stays empty cleanly.
	time.Sleep(50 * time.Millisecond)
	if !nat.isEmpty() {
		t.Fatal("empty TCPNat unexpectedly gained entries")
	}

	src := netip.MustParseAddrPort("172.19.0.1:41000")
	dst := netip.MustParseAddrPort("1.1.1.1:443")
	port := nat.Lookup(src, dst, header.TCPFlagSyn)
	if port == 0 {
		t.Fatal("Lookup failed to allocate NAT port")
	}
	if nat.isEmpty() {
		t.Fatal("TCPNat should be non-empty after Lookup")
	}

	// Mark session closed and backdate LastActive so the active sweep removes it and returns to idle.
	nat.portAccess.RLock()
	sess := nat.portMap[port]
	nat.portAccess.RUnlock()
	if sess == nil {
		t.Fatal("missing session for allocated port")
	}
	sess.Lock()
	sess.closed = true
	sess.LastActive = time.Now().Add(-tcpClosingTimeout - time.Second)
	sess.Unlock()

	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		if nat.isEmpty() {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("expired TCPNat session was not swept once active")
}
