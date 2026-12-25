package libcore

import (
	"context"
	"errors"
	"io"
	"net"
	"strings"
	"sync/atomic"
	"testing"
	"time"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/option"
	wgtransport "github.com/sagernet/sing-box/transport/wireguard"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
	wgconn "github.com/sagernet/wireguard-go/conn"
)

const wireGuardEndpointConfig = `{
  "log": { "disabled": true },
  "endpoints": [
    {
      "type": "wireguard",
      "tag": "wireguard-main",
      "address": ["10.0.0.2/32", "fd00::2/128"],
      "private_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
      "peers": [
        {
          "address": "198.51.100.10",
          "port": 51820,
          "public_key": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
          "allowed_ips": ["0.0.0.0/0", "::/0"]
        }
      ]
    }
  ],
  "outbounds": [
    { "type": "direct", "tag": "direct" }
  ],
  "route": { "final": "wireguard-main" }
}`

const wireGuardSelectorConfig = `{
  "log": { "disabled": true },
  "endpoints": [
    {
      "type": "wireguard",
      "tag": "wireguard-main",
      "address": ["10.0.0.2/32", "fd00::2/128"],
      "private_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
      "peers": [
        {
          "address": "198.51.100.10",
          "port": 51820,
          "public_key": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
          "allowed_ips": ["0.0.0.0/0", "::/0"]
        }
      ]
    }
  ],
  "outbounds": [
    {
      "type": "selector",
      "tag": "proxy",
      "default": "wireguard-main",
      "outbounds": ["wireguard-main", "next-hop"]
    },
    { "type": "socks", "tag": "next-hop", "server": "192.0.2.20", "server_port": 1080 },
    { "type": "direct", "tag": "direct" }
  ],
  "route": { "final": "proxy" }
}`

const wireGuardApplicationFacingChainConfig = `{
  "log": { "disabled": true },
  "endpoints": [
    {
      "type": "wireguard",
      "tag": "wireguard-main",
      "detour": "next-hop",
      "address": ["10.0.0.2/32", "fd00::2/128"],
      "private_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
      "peers": [
        {
          "address": "198.51.100.10",
          "port": 51820,
          "public_key": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
          "allowed_ips": ["0.0.0.0/0", "::/0"]
        }
      ]
    }
  ],
  "outbounds": [
    { "type": "socks", "tag": "next-hop", "server": "192.0.2.20", "server_port": 1080 },
    { "type": "direct", "tag": "direct" }
  ],
  "route": { "final": "wireguard-main" }
}`

const wireGuardEgressFacingChainConfig = `{
  "log": { "disabled": true },
  "endpoints": [
    {
      "type": "wireguard",
      "tag": "wireguard-main",
      "address": ["10.0.0.2/32", "fd00::2/128"],
      "private_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
      "peers": [
        {
          "address": "198.51.100.10",
          "port": 51820,
          "public_key": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
          "allowed_ips": ["0.0.0.0/0", "::/0"]
        }
      ]
    }
  ],
  "outbounds": [
    {
      "type": "socks",
      "tag": "next-hop",
      "server": "192.0.2.20",
      "server_port": 1080,
      "detour": "wireguard-main"
    },
    { "type": "direct", "tag": "direct" }
  ],
  "route": { "final": "next-hop" }
}`

func checkConfig(config string) (*box.Box, error) {
	ctx := box.Context(
		context.Background(),
		nekoboxAndroidInboundRegistry(),
		nekoboxAndroidOutboundRegistry(),
		nekoboxAndroidEndpointRegistry(),
		nekoboxAndroidDNSTransportRegistry(nil),
		nekoboxAndroidServiceRegistry(),
		nekoboxAndroidCertificateProviderRegistry(),
	)
	ctx = service.ContextWithDefaultRegistry(ctx)
	var options option.Options
	if err := options.UnmarshalJSONContext(ctx, []byte(config)); err != nil {
		return nil, err
	}
	return box.New(box.Options{Options: options, Context: ctx})
}

func TestWireGuardSingleEndpointConfig(t *testing.T) {
	instance, err := checkConfig(wireGuardEndpointConfig)
	if err != nil {
		t.Fatalf("WireGuard endpoint config check failed: %v", err)
	}
	if err := instance.Close(); err != nil {
		t.Fatalf("close checked instance: %v", err)
	}
}

func TestWireGuardTopologyConfigs(t *testing.T) {
	testCases := []struct {
		name   string
		config string
	}{
		{name: "selector-member", config: wireGuardSelectorConfig},
		// T4A URL tests build an isolated box whose final target is the tested profile.
		{name: "urltest-main-target", config: wireGuardEndpointConfig},
		{name: "application-facing-chain", config: wireGuardApplicationFacingChainConfig},
		{name: "egress-facing-chain", config: wireGuardEgressFacingChainConfig},
	}

	for _, testCase := range testCases {
		t.Run(testCase.name, func(t *testing.T) {
			instance, err := checkConfig(testCase.config)
			if err != nil {
				t.Fatalf("WireGuard topology config check failed: %v", err)
			}
			if err := instance.Close(); err != nil {
				t.Fatalf("close checked instance: %v", err)
			}
		})
	}
}

func TestWireGuardListenPortDetourConflictRejected(t *testing.T) {
	const invalidConfig = `{
  "log": { "disabled": true },
  "endpoints": [
    {
      "type": "wireguard",
      "tag": "wireguard-main",
      "detour": "next-hop",
      "listen_port": 51820,
      "address": ["10.0.0.2/32"],
      "private_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
      "peers": [
        {
          "address": "198.51.100.10",
          "port": 51820,
          "public_key": "BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB=",
          "allowed_ips": ["0.0.0.0/0", "::/0"]
        }
      ]
    }
  ],
  "outbounds": [
    { "type": "direct", "tag": "next-hop" }
  ],
  "route": { "final": "wireguard-main" }
}`

	instance, err := checkConfig(invalidConfig)
	if instance != nil {
		_ = instance.Close()
	}
	if err == nil || !strings.Contains(err.Error(), "`listen_port` is conflict with `detour`") {
		t.Fatalf("expected the WireGuard listen_port/detour diagnostic, got: %v", err)
	}
}

func TestWireGuardLegacyOutboundRejected(t *testing.T) {
	const legacyConfig = `{
  "outbounds": [
    { "type": "wireguard", "tag": "wireguard-main" }
  ],
  "route": { "final": "wireguard-main" }
}`
	instance, err := checkConfig(legacyConfig)
	if instance != nil {
		_ = instance.Close()
	}
	if err == nil || !strings.Contains(err.Error(), "WireGuard outbound is deprecated") {
		t.Fatalf("expected the legacy WireGuard outbound removal diagnostic, got: %v", err)
	}
}

type failingReadPacketConn struct {
	reads atomic.Int32
}

func (c *failingReadPacketConn) ReadFrom(_ []byte) (int, net.Addr, error) {
	c.reads.Add(1)
	return 0, nil, io.EOF
}
func (c *failingReadPacketConn) WriteTo(p []byte, _ net.Addr) (int, error) { return len(p), nil }
func (c *failingReadPacketConn) Close() error                              { return nil }
func (c *failingReadPacketConn) LocalAddr() net.Addr                       { return &net.UDPAddr{} }
func (c *failingReadPacketConn) SetDeadline(time.Time) error               { return nil }
func (c *failingReadPacketConn) SetReadDeadline(time.Time) error           { return nil }
func (c *failingReadPacketConn) SetWriteDeadline(time.Time) error          { return nil }

type stubPacketDialer struct {
	dials atomic.Int32
	conn  *failingReadPacketConn
}

func (d *stubPacketDialer) DialContext(_ context.Context, _ string, _ M.Socksaddr) (net.Conn, error) {
	return nil, errors.New("unexpected tcp dial")
}

func (d *stubPacketDialer) ListenPacket(_ context.Context, _ M.Socksaddr) (net.PacketConn, error) {
	d.dials.Add(1)
	return d.conn, nil
}

func TestWireGuardClientBindIdleDoesNotDialAndBacksOffOnReadError(t *testing.T) {
	pconn := &failingReadPacketConn{}
	dialer := &stubPacketDialer{conn: pconn}
	dest := M.ParseSocksaddrHostPort("198.51.100.10", 51820)
	bind := wgtransport.NewClientBind(context.Background(), logger.NOP(), dialer, dest, [3]uint8{})
	fns, _, err := bind.Open(0)
	if err != nil {
		t.Fatalf("open client bind: %v", err)
	}
	if len(fns) != 1 {
		t.Fatalf("expected 1 receive func, got %d", len(fns))
	}

	// 1. Idle receive must park without dialing upstream until Send() triggers traffic.
	idleDone := make(chan error, 1)
	go func() {
		bufs := [][]byte{make([]byte, 256)}
		sizes := []int{0}
		_, recvErr := fns[0](bufs, sizes, make([]wgconn.Endpoint, 1))
		idleDone <- recvErr
	}()
	time.Sleep(60 * time.Millisecond)
	if dials := dialer.dials.Load(); dials != 0 {
		t.Fatalf("idle ClientBind.receive dialed upstream %d times; expected 0", dials)
	}
	if err := bind.Close(); err != nil {
		t.Fatalf("close idle bind: %v", err)
	}
	select {
	case recvErr := <-idleDone:
		if !errors.Is(recvErr, net.ErrClosed) {
			t.Fatalf("expected net.ErrClosed on close, got %v", recvErr)
		}
	case <-time.After(time.Second):
		t.Fatal("idle receive did not exit on Close()")
	}

	// 2. After Send() opens a broken UDP conn whose ReadFrom immediately returns EOF,
	// receive() must enter backoff instead of hot-spinning, and Close() must cancel backoff promptly.
	fns, _, err = bind.Open(0)
	if err != nil {
		t.Fatalf("reopen client bind: %v", err)
	}
	ep, err := bind.ParseEndpoint("198.51.100.10:51820")
	if err != nil {
		t.Fatalf("parse endpoint: %v", err)
	}
	if err := bind.Send([][]byte{[]byte("handshake")}, ep, 0); err != nil {
		t.Fatalf("send failed: %v", err)
	}
	errDone := make(chan error, 1)
	go func() {
		bufs := [][]byte{make([]byte, 256)}
		sizes := []int{0}
		_, recvErr := fns[0](bufs, sizes, make([]wgconn.Endpoint, 1))
		errDone <- recvErr
	}()
	time.Sleep(100 * time.Millisecond)
	if reads := pconn.reads.Load(); reads != 1 {
		t.Fatalf("expected exactly 1 ReadFrom attempt before backoff, got %d", reads)
	}
	closeStart := time.Now()
	if err := bind.Close(); err != nil {
		t.Fatalf("close during backoff: %v", err)
	}
	select {
	case recvErr := <-errDone:
		if !errors.Is(recvErr, net.ErrClosed) {
			t.Fatalf("expected net.ErrClosed when closing during backoff, got %v", recvErr)
		}
		if elapsed := time.Since(closeStart); elapsed > 500*time.Millisecond {
			t.Fatalf("Close() did not interrupt receive backoff promptly: %s", elapsed)
		}
	case <-time.After(time.Second):
		t.Fatal("receive stuck in backoff after Close()")
	}
}

type queuedPacket struct {
	data []byte
	addr net.Addr
	err  error
}

type scriptedPacketConn struct {
	ch     chan queuedPacket
	writes chan []byte
	closed atomic.Bool
}

func newScriptedPacketConn() *scriptedPacketConn {
	return &scriptedPacketConn{
		ch:     make(chan queuedPacket, 4),
		writes: make(chan []byte, 4),
	}
}

func (c *scriptedPacketConn) ReadFrom(p []byte) (int, net.Addr, error) {
	item, ok := <-c.ch
	if !ok {
		return 0, nil, net.ErrClosed
	}
	if item.err != nil {
		return 0, nil, item.err
	}
	n := copy(p, item.data)
	return n, item.addr, nil
}

func (c *scriptedPacketConn) WriteTo(p []byte, _ net.Addr) (int, error) {
	if c.closed.Load() {
		return 0, net.ErrClosed
	}
	cp := append([]byte(nil), p...)
	c.writes <- cp
	return len(p), nil
}

func (c *scriptedPacketConn) Close() error {
	if c.closed.CompareAndSwap(false, true) {
		close(c.ch)
	}
	return nil
}

func (c *scriptedPacketConn) LocalAddr() net.Addr              { return &net.UDPAddr{} }
func (c *scriptedPacketConn) SetDeadline(time.Time) error      { return nil }
func (c *scriptedPacketConn) SetReadDeadline(time.Time) error  { return nil }
func (c *scriptedPacketConn) SetWriteDeadline(time.Time) error { return nil }

type scriptedPacketDialer struct {
	dials atomic.Int32
	conns []*scriptedPacketConn
}

func (d *scriptedPacketDialer) DialContext(_ context.Context, _ string, _ M.Socksaddr) (net.Conn, error) {
	return nil, errors.New("unexpected tcp dial")
}

func (d *scriptedPacketDialer) ListenPacket(_ context.Context, _ M.Socksaddr) (net.PacketConn, error) {
	idx := int(d.dials.Add(1)) - 1
	if idx >= len(d.conns) {
		return nil, errors.New("no more scripted conns")
	}
	return d.conns[idx], nil
}

func TestWireGuardClientBindSendWakesBlockedReceiveAndRecoversAfterEOF(t *testing.T) {
	c1 := newScriptedPacketConn()
	c2 := newScriptedPacketConn()
	dialer := &scriptedPacketDialer{conns: []*scriptedPacketConn{c1, c2}}
	dest := M.ParseSocksaddrHostPort("198.51.100.10", 51820)
	reserved := [3]uint8{7, 8, 9}
	bind := wgtransport.NewClientBind(context.Background(), logger.NOP(), dialer, dest, reserved)
	defer bind.Close()

	fns, _, err := bind.Open(0)
	if err != nil {
		t.Fatalf("open client bind: %v", err)
	}
	ep, err := bind.ParseEndpoint("198.51.100.10:51820")
	if err != nil {
		t.Fatalf("parse endpoint: %v", err)
	}

	type recvResult struct {
		count   int
		payload []byte
		dst     string
		err     error
	}
	recvCh := make(chan recvResult, 4)
	recvStarted := make(chan struct{})
	go func() {
		close(recvStarted)
		for {
			buf := make([]byte, 256)
			sizes := []int{0}
			eps := make([]wgconn.Endpoint, 1)
			n, rerr := fns[0]([][]byte{buf}, sizes, eps)
			if rerr != nil {
				recvCh <- recvResult{err: rerr}
				return
			}
			if n > 0 {
				recvCh <- recvResult{
					count:   n,
					payload: append([]byte(nil), buf[:sizes[0]]...),
					dst:     eps[0].DstToString(),
				}
			}
		}
	}()
	<-recvStarted
	time.Sleep(50 * time.Millisecond)
	if dials := dialer.dials.Load(); dials != 0 {
		t.Fatalf("receive must stay blocked without dialing before Send, got %d dials", dials)
	}

	// Send establishes c1 and wakes the already-blocked receive() goroutine.
	if err := bind.Send([][]byte{{1, 0, 0, 0, 'h', 'i'}}, ep, 0); err != nil {
		t.Fatalf("first Send failed: %v", err)
	}
	sent1 := <-c1.writes
	if sent1[1] != 7 || sent1[2] != 8 || sent1[3] != 9 {
		t.Fatalf("expected reserved bytes stamped on outbound packet, got %v", sent1[:4])
	}
	c1.ch <- queuedPacket{
		data: []byte{2, 7, 8, 9, 'o', 'k'},
		addr: &net.UDPAddr{IP: net.ParseIP("198.51.100.10"), Port: 51820},
	}
	select {
	case res := <-recvCh:
		if res.err != nil || res.count != 1 {
			t.Fatalf("unexpected first receive result: %+v", res)
		}
		if res.dst != "198.51.100.10:51820" {
			t.Fatalf("unexpected remote endpoint: %s", res.dst)
		}
		if res.payload[1] != 0 || res.payload[2] != 0 || res.payload[3] != 0 || string(res.payload[4:]) != "ok" {
			t.Fatalf("unexpected inbound payload after reserved clear: %v", res.payload)
		}
	case <-time.After(time.Second):
		t.Fatal("blocked receive was not woken by Send()")
	}

	// Simulate EOF on c1 -> receive backs off (~1s) and clears conn; second Send reconnects c2 and receives cleanly.
	c1.ch <- queuedPacket{err: io.EOF}
	time.Sleep(1150 * time.Millisecond)
	if err := bind.Send([][]byte{{1, 0, 0, 0, 'r', 'e'}}, ep, 0); err != nil {
		t.Fatalf("second Send after EOF failed: %v", err)
	}
	<-c2.writes
	c2.ch <- queuedPacket{
		data: []byte{2, 9, 9, 9, 'u', 'p'},
		addr: &net.UDPAddr{IP: net.ParseIP("198.51.100.10"), Port: 51820},
	}
	select {
	case res := <-recvCh:
		if res.err != nil || res.count != 1 || string(res.payload[4:]) != "up" {
			t.Fatalf("unexpected post-reconnect receive result: %+v", res)
		}
	case <-time.After(2 * time.Second):
		t.Fatal("receive did not recover after EOF and reconnect")
	}
}
