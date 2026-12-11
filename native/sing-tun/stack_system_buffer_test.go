package tun

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-tun/gtcpip/header"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
)

type fakeLinuxTUN struct {
	Tun
	batches [][]byte
	offset  int
}

var _ LinuxTUN = (*fakeLinuxTUN)(nil)

func (f *fakeLinuxTUN) FrontHeadroom() int                           { return 10 }
func (f *fakeLinuxTUN) BatchSize() int                               { return 64 }
func (f *fakeLinuxTUN) TXChecksumOffload() bool                      { return false }
func (f *fakeLinuxTUN) FlushDNSCache()                               {}
func (f *fakeLinuxTUN) BatchRead([][]byte, int, []int) (int, error)  { return 0, nil }
func (f *fakeLinuxTUN) BatchWrite(buffers [][]byte, offset int) (int, error) {
	f.offset = offset
	f.batches = f.batches[:0]
	for _, b := range buffers {
		cp := make([]byte, len(b))
		copy(cp, b)
		f.batches = append(f.batches, cp)
	}
	return len(buffers), nil
}

func TestSystemUDPPacketWriter4And6BatchPool(t *testing.T) {
	// Verify pool reuses and clears references on put.
	ptr, s := getSystemPacketBatch(4)
	s[0] = []byte("hello")
	putSystemPacketBatch(ptr, s)
	if len(*ptr) != 0 {
		t.Fatalf("expected pooled slice length 0 after put, got %d", len(*ptr))
	}
	if cap(*ptr) < 4 {
		t.Fatalf("expected pooled slice capacity >= 4, got %d", cap(*ptr))
	}
	raw := (*ptr)[:cap(*ptr)]
	if raw[0] != nil {
		t.Fatal("expected pooled slice element references to be cleared")
	}

	// Verify IPv4 LinuxTUN WritePacketBatch end-to-end.
	hdr4 := make([]byte, header.IPv4MinimumSize+header.UDPMinimumSize)
	ip4 := header.IPv4(hdr4)
	ip4.Encode(&header.IPv4Fields{
		TotalLength: header.IPv4MinimumSize + header.UDPMinimumSize,
		TTL:         64,
		Protocol:    uint8(header.UDPProtocolNumber),
		SrcAddr:     netip.MustParseAddr("10.0.0.2"),
		DstAddr:     netip.MustParseAddr("1.1.1.1"),
	})
	udp4 := header.UDP(hdr4[header.IPv4MinimumSize:])
	udp4.Encode(&header.UDPFields{SrcPort: 12345, DstPort: 53, Length: header.UDPMinimumSize})

	tun4 := &fakeLinuxTUN{}
	w4 := &systemUDPPacketWriter4{
		tun:           tun4,
		frontHeadroom: 10,
		header:        hdr4,
		source:        netip.MustParseAddrPort("10.0.0.2:12345"),
	}
	b1 := buf.NewSize(w4.FrontHeadroom() + 16)
	b1.Resize(w4.FrontHeadroom(), 0)
	_, _ = b1.Write([]byte("ping4"))
	dest4 := M.SocksaddrFrom(netip.MustParseAddr("8.8.8.8"), 53)
	if err := w4.WritePacketBatch([]*buf.Buffer{b1}, []M.Socksaddr{dest4}); err != nil {
		t.Fatalf("WritePacketBatch v4 failed: %v", err)
	}
	if len(tun4.batches) != 1 || tun4.offset != 10 {
		t.Fatalf("unexpected v4 batch result: len=%d offset=%d", len(tun4.batches), tun4.offset)
	}
	gotIP4 := header.IPv4(tun4.batches[0][10:])
	if gotIP4.SourceAddr() != netip.MustParseAddr("8.8.8.8") || gotIP4.DestinationAddr() != netip.MustParseAddr("10.0.0.2") {
		t.Fatalf("unexpected v4 rewritten addresses: %v -> %v", gotIP4.SourceAddr(), gotIP4.DestinationAddr())
	}
	if string(header.UDP(gotIP4.Payload()).Payload()) != "ping4" {
		t.Fatalf("unexpected v4 payload: %q", string(header.UDP(gotIP4.Payload()).Payload()))
	}

	// Verify IPv6 LinuxTUN WritePacketBatch end-to-end.
	hdr6 := make([]byte, header.IPv6MinimumSize+header.UDPMinimumSize)
	ip6 := header.IPv6(hdr6)
	ip6.Encode(&header.IPv6Fields{
		PayloadLength:     header.UDPMinimumSize,
		TransportProtocol: header.UDPProtocolNumber,
		HopLimit:          64,
		SrcAddr:           netip.MustParseAddr("fd00::2"),
		DstAddr:           netip.MustParseAddr("2606:4700:4700::1111"),
	})
	udp6 := header.UDP(hdr6[header.IPv6MinimumSize:])
	udp6.Encode(&header.UDPFields{SrcPort: 23456, DstPort: 53, Length: header.UDPMinimumSize})

	tun6 := &fakeLinuxTUN{}
	w6 := &systemUDPPacketWriter6{
		tun:           tun6,
		frontHeadroom: 10,
		header:        hdr6,
		source:        netip.MustParseAddrPort("[fd00::2]:23456"),
	}
	b2 := buf.NewSize(w6.FrontHeadroom() + 16)
	b2.Resize(w6.FrontHeadroom(), 0)
	_, _ = b2.Write([]byte("ping6"))
	dest6 := M.SocksaddrFrom(netip.MustParseAddr("2001:4860:4860::8888"), 53)
	if err := w6.WritePacketBatch([]*buf.Buffer{b2}, []M.Socksaddr{dest6}); err != nil {
		t.Fatalf("WritePacketBatch v6 failed: %v", err)
	}
	if len(tun6.batches) != 1 || tun6.offset != 10 {
		t.Fatalf("unexpected v6 batch result: len=%d offset=%d", len(tun6.batches), tun6.offset)
	}
	gotIP6 := header.IPv6(tun6.batches[0][10:])
	if gotIP6.SourceAddr() != netip.MustParseAddr("2001:4860:4860::8888") || gotIP6.DestinationAddr() != netip.MustParseAddr("fd00::2") {
		t.Fatalf("unexpected v6 rewritten addresses: %v -> %v", gotIP6.SourceAddr(), gotIP6.DestinationAddr())
	}
	if string(header.UDP(gotIP6.Payload()).Payload()) != "ping6" {
		t.Fatalf("unexpected v6 payload: %q", string(header.UDP(gotIP6.Payload()).Payload()))
	}
}

type fakeAcceptConn struct {
	net.Conn
	remoteAddr net.Addr
	closed     atomic.Bool
}

func (c *fakeAcceptConn) RemoteAddr() net.Addr { return c.remoteAddr }
func (c *fakeAcceptConn) Close() error {
	c.closed.Store(true)
	return nil
}

type fakeAcceptListener struct {
	conns []*fakeAcceptConn
	idx   int
}

func (l *fakeAcceptListener) Accept() (net.Conn, error) {
	if l.idx >= len(l.conns) {
		return nil, errors.New("listener closed")
	}
	c := l.conns[l.idx]
	l.idx++
	return c, nil
}
func (l *fakeAcceptListener) Close() error   { return nil }
func (l *fakeAcceptListener) Addr() net.Addr { return &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1} }

func TestSystemAcceptLoopClosesUnknownSessionConn(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	unknownConn := &fakeAcceptConn{
		remoteAddr: &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 54321},
	}
	ln := &fakeAcceptListener{conns: []*fakeAcceptConn{unknownConn}}
	sys := &System{
		ctx:    ctx,
		logger: logger.NOP(),
	}
	tcpNat := NewNat(ctx, 5*time.Second)

	sys.acceptLoop(ln, tcpNat)

	if !unknownConn.closed.Load() {
		t.Fatal("expected acceptLoop to close connection when TCP NAT session is nil")
	}
}
