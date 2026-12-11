//go:build with_gvisor

package tun

import (
	"bytes"
	"context"
	"errors"
	"io"
	"net"
	"net/netip"
	"os"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/gvisor/pkg/buffer"
	"github.com/sagernet/gvisor/pkg/tcpip"
	"github.com/sagernet/gvisor/pkg/tcpip/checksum"
	"github.com/sagernet/gvisor/pkg/tcpip/header"
	"github.com/sagernet/gvisor/pkg/tcpip/link/channel"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv4"
	"github.com/sagernet/gvisor/pkg/tcpip/network/ipv6"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/udp"
	"github.com/sagernet/gvisor/pkg/waiter"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/bufio"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type fakeTCPEndpoint struct {
	tcpip.Endpoint
	mu             sync.Mutex
	written        bytes.Buffer
	scratch        [4096]byte
	discard        bool
	maxPerWrite    int
	wouldBlockOnce atomic.Bool
	closed         atomic.Bool
	readData       []byte
	wq             *waiter.Queue
}

func (e *fakeTCPEndpoint) Write(p tcpip.Payloader, _ tcpip.WriteOptions) (int64, tcpip.Error) {
	if e.closed.Load() {
		return 0, &tcpip.ErrClosedForSend{}
	}
	if e.wouldBlockOnce.Swap(false) {
		if e.wq != nil {
			go func() {
				time.Sleep(2 * time.Millisecond)
				e.wq.Notify(waiter.WritableEvents)
			}()
		}
		return 0, &tcpip.ErrWouldBlock{}
	}
	rem := p.Len()
	if rem == 0 {
		return 0, nil
	}
	limit := rem
	if e.maxPerWrite > 0 && limit > e.maxPerWrite {
		limit = e.maxPerWrite
	}
	var total int64
	e.mu.Lock()
	defer e.mu.Unlock()
	for int(total) < limit {
		chunk := limit - int(total)
		if chunk > len(e.scratch) {
			chunk = len(e.scratch)
		}
		n, err := p.Read(e.scratch[:chunk])
		if n > 0 {
			if !e.discard {
				e.written.Write(e.scratch[:n])
			}
			total += int64(n)
		}
		if err != nil {
			if err == io.EOF {
				break
			}
			return total, &tcpip.ErrBadBuffer{}
		}
	}
	return total, nil
}

func (e *fakeTCPEndpoint) Read(w io.Writer, _ tcpip.ReadOptions) (tcpip.ReadResult, tcpip.Error) {
	e.mu.Lock()
	defer e.mu.Unlock()
	if len(e.readData) == 0 {
		return tcpip.ReadResult{}, &tcpip.ErrClosedForReceive{}
	}
	n, err := w.Write(e.readData)
	e.readData = e.readData[n:]
	if err != nil {
		return tcpip.ReadResult{Count: n}, &tcpip.ErrBadBuffer{}
	}
	return tcpip.ReadResult{Count: n}, nil
}

func (e *fakeTCPEndpoint) Readiness(mask waiter.EventMask) waiter.EventMask {
	return mask
}

func (e *fakeTCPEndpoint) ModerateRecvBuf(int) {}

func (e *fakeTCPEndpoint) Close() {
	e.closed.Store(true)
	if e.wq != nil {
		e.wq.Notify(waiter.EventIn | waiter.EventOut | waiter.EventHUp)
	}
}

func TestGTCPConnCloseStopsDeadlineTimers(t *testing.T) {
	var wq waiter.Queue
	ep := &fakeTCPEndpoint{wq: &wq}
	conn := newGTCPConn(&wq, ep, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1000}, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 2000})

	if err := conn.SetDeadline(time.Now().Add(10 * time.Minute)); err != nil {
		t.Fatalf("SetDeadline failed: %v", err)
	}
	conn.gTCPDeadline.mu.Lock()
	hasTimers := conn.gTCPDeadline.readTimer != nil && conn.gTCPDeadline.writeTimer != nil
	conn.gTCPDeadline.mu.Unlock()
	if !hasTimers {
		t.Fatal("expected read and write timers to be armed before Close")
	}

	if err := conn.Close(); err != nil {
		t.Fatalf("Close failed: %v", err)
	}
	conn.gTCPDeadline.mu.Lock()
	closed := conn.gTCPDeadline.closed
	readTimer := conn.gTCPDeadline.readTimer
	writeTimer := conn.gTCPDeadline.writeTimer
	conn.gTCPDeadline.mu.Unlock()
	if !closed || readTimer != nil || writeTimer != nil {
		t.Fatalf("expected timers cleared on Close: closed=%v readTimer=%v writeTimer=%v", closed, readTimer, writeTimer)
	}

	// Setting deadlines after Close must not re-arm timers.
	_ = conn.SetDeadline(time.Now().Add(5 * time.Minute))
	conn.gTCPDeadline.mu.Lock()
	rearmed := conn.gTCPDeadline.readTimer != nil || conn.gTCPDeadline.writeTimer != nil
	conn.gTCPDeadline.mu.Unlock()
	if rearmed {
		t.Fatal("SetDeadline after Close must not spawn new timers")
	}
}

func TestGTCPConnWriteBufferAndVectorisedPartialAndConcurrent(t *testing.T) {
	var wq waiter.Queue
	ep := &fakeTCPEndpoint{wq: &wq, maxPerWrite: 7}
	conn := newGTCPConn(&wq, ep, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1001}, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 2001})
	defer conn.Close()

	// Verify interface detection by sing/common/bufio.
	if ext := bufio.NewExtendedWriter(conn); ext != conn {
		t.Fatalf("expected NewExtendedWriter to return *gTCPConn directly, got %T", ext)
	}
	vecWriter, ok := bufio.CreateVectorisedWriter(conn)
	if !ok || vecWriter != conn {
		t.Fatalf("expected CreateVectorisedWriter to return *gTCPConn directly, ok=%v got=%T", ok, vecWriter)
	}

	// 1. WriteBuffer
	b0 := buf.NewSize(32)
	_, _ = b0.Write([]byte("hello-buffer:"))
	if err := conn.WriteBuffer(b0); err != nil {
		t.Fatalf("WriteBuffer failed: %v", err)
	}

	// 2. WriteVectorised across multiple chunks with partial writes + ErrWouldBlock
	ep.wouldBlockOnce.Store(true)
	b1 := buf.NewSize(16)
	_, _ = b1.Write([]byte("chunk1-"))
	b2 := buf.NewSize(16)
	_, _ = b2.Write([]byte("chunk2-"))
	b3 := buf.NewSize(16)
	_, _ = b3.Write([]byte("chunk3!"))
	if err := conn.WriteVectorised([]*buf.Buffer{b1, b2, b3}); err != nil {
		t.Fatalf("WriteVectorised failed: %v", err)
	}

	want := "hello-buffer:chunk1-chunk2-chunk3!"
	if got := ep.written.String(); got != want {
		t.Fatalf("unexpected written bytes: got %q want %q", got, want)
	}
	if conn.writeReader.Len() != 0 || conn.writeVec.buffers != nil {
		t.Fatal("expected zero retained write buffer references when idle")
	}

	// 3. Concurrent writes under -race
	ep2 := &fakeTCPEndpoint{wq: &wq, discard: true, maxPerWrite: 13}
	conn2 := newGTCPConn(&wq, ep2, conn.localAddr, conn.remoteAddr)
	defer conn2.Close()
	var wg sync.WaitGroup
	for g := 0; g < 4; g++ {
		wg.Add(1)
		go func() {
			defer wg.Done()
			payload := bytes.Repeat([]byte("a"), 64)
			for i := 0; i < 50; i++ {
				if _, err := conn2.Write(payload); err != nil {
					t.Errorf("concurrent Write failed: %v", err)
					return
				}
				c1 := buf.As(payload[:20])
				c2 := buf.As(payload[20:])
				if err := conn2.WriteVectorised([]*buf.Buffer{c1, c2}); err != nil {
					t.Errorf("concurrent WriteVectorised failed: %v", err)
					return
				}
			}
		}()
	}
	wg.Wait()
}

func TestGTCPConnHotPathZeroAllocs(t *testing.T) {
	var wq waiter.Queue
	ep := &fakeTCPEndpoint{wq: &wq, discard: true}
	conn := newGTCPConn(&wq, ep, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1002}, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 2002})
	defer conn.Close()

	payload := bytes.Repeat([]byte("x"), 1024)
	allocsWrite := testing.AllocsPerRun(200, func() {
		n, err := conn.Write(payload)
		if err != nil || n != len(payload) {
			t.Fatalf("Write failed: n=%d err=%v", n, err)
		}
	})
	if allocsWrite != 0 {
		t.Fatalf("expected 0 allocs/op on gTCPConn.Write hot path, got %.2f", allocsWrite)
	}
}

func TestGTCPConnWriteDeadlineRecheckedAfterAcquiringWriteLock(t *testing.T) {
	for _, tc := range []struct {
		name string
		vec  bool
	}{
		{name: "Write", vec: false},
		{name: "WriteVectorised", vec: true},
	} {
		t.Run(tc.name, func(t *testing.T) {
			var wq waiter.Queue
			ep := &fakeTCPEndpoint{wq: &wq}
			conn := newGTCPConn(&wq, ep, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1010}, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 2010})
			defer conn.Close()

			// Hold writeMu to simulate a concurrent writer blocking the queued caller.
			conn.writeMu.Lock()

			started := make(chan struct{})
			type writeRes struct {
				n   int
				err error
			}
			done := make(chan writeRes, 1)
			go func() {
				close(started)
				if tc.vec {
					b1 := buf.NewSize(16)
					_, _ = b1.Write([]byte("part1-"))
					b2 := buf.NewSize(16)
					_, _ = b2.Write([]byte("part2"))
					err := conn.WriteVectorised([]*buf.Buffer{b1, b2})
					done <- writeRes{n: 0, err: err}
				} else {
					n, err := conn.Write([]byte("should-not-be-written"))
					done <- writeRes{n: n, err: err}
				}
			}()

			<-started
			// Give the goroutine time to pass the pre-lock check and queue on c.writeMu.Lock().
			time.Sleep(15 * time.Millisecond)

			// Expire write deadline while the caller is still queued on writeMu.
			if err := conn.SetWriteDeadline(time.Now().Add(-time.Second)); err != nil {
				conn.writeMu.Unlock()
				t.Fatalf("SetWriteDeadline failed: %v", err)
			}
			conn.writeMu.Unlock()

			select {
			case res := <-done:
				if !errors.Is(res.err, os.ErrDeadlineExceeded) {
					t.Fatalf("expected os.ErrDeadlineExceeded, got %v", res.err)
				}
				if res.n != 0 {
					t.Fatalf("expected 0 bytes reported written, got %d", res.n)
				}
			case <-time.After(2 * time.Second):
				t.Fatal("timed out waiting for queued writer")
			}

			ep.mu.Lock()
			writtenLen := ep.written.Len()
			ep.mu.Unlock()
			if writtenLen != 0 {
				t.Fatalf("expected 0 bytes written to endpoint after deadline expired while waiting for lock, got %d", writtenLen)
			}
		})
	}
}

type noopHandler struct {
	Handler
	conns chan N.PacketConn
}

func (h *noopHandler) JudgeFlow(uint8, netip.AddrPort, netip.AddrPort, []byte) FlowVerdict {
	return FlowVerdict{Action: ActionAccept}
}

func (h *noopHandler) NewPacketConnectionEx(_ context.Context, conn N.PacketConn, _ M.Socksaddr, _ M.Socksaddr, _ N.CloseHandlerFunc) {
	h.conns <- conn
}

func newTestGVisorStack(t testing.TB) (*stack.Stack, *channel.Endpoint) {
	t.Helper()
	linkEP := channel.New(64, 1500, "")
	s := stack.New(stack.Options{
		NetworkProtocols:   []stack.NetworkProtocolFactory{ipv4.NewProtocol, ipv6.NewProtocol},
		TransportProtocols: []stack.TransportProtocolFactory{udp.NewProtocol},
	})
	if err := s.CreateNIC(DefaultNIC, linkEP); err != nil {
		t.Fatalf("CreateNIC failed: %v", err)
	}
	_ = s.SetPromiscuousMode(DefaultNIC, true)
	_ = s.SetSpoofing(DefaultNIC, true)
	s.SetRouteTable([]tcpip.Route{
		{Destination: header.IPv4EmptySubnet, NIC: DefaultNIC},
		{Destination: header.IPv6EmptySubnet, NIC: DefaultNIC},
	})
	return s, linkEP
}

func TestUDPForwarderHandlePacketAndBackpressure(t *testing.T) {
	s, _ := newTestGVisorStack(t)
	defer s.Destroy()

	h := &noopHandler{conns: make(chan N.PacketConn, 4)}
	fwd := NewUDPForwarder(context.Background(), s, h, UDPNatOptions{
		Timeout: 30 * time.Second,
	})
	if err := fwd.Start(); err != nil {
		t.Fatalf("UDPForwarder.Start failed: %v", err)
	}
	defer fwd.Close()

	id := stack.TransportEndpointID{
		RemoteAddress: AddressFromAddr(netip.MustParseAddr("10.0.0.2")),
		RemotePort:    40000,
		LocalAddress:  AddressFromAddr(netip.MustParseAddr("8.8.8.8")),
		LocalPort:     53,
	}
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData([]byte("udp-hello")),
	})
	fwd.HandlePacket(id, pkt)
	pkt.DecRef()

	var conn N.PacketConn
	select {
	case conn = <-h.conns:
	case <-time.After(2 * time.Second):
		t.Fatal("timed out waiting for UDP packet connection")
	}
	defer conn.Close()

	readBuf := buf.NewSize(64)
	defer readBuf.Release()
	dest, err := conn.ReadPacket(readBuf)
	if err != nil {
		t.Fatalf("ReadPacket failed: %v", err)
	}
	if string(readBuf.Bytes()) != "udp-hello" || dest.Port != 53 {
		t.Fatalf("unexpected packet: payload=%q dest=%v", string(readBuf.Bytes()), dest)
	}

	// Fill channel to capacity (64) and push extra packets to verify fast-path backpressure drop without blocking or racing.
	for i := 0; i < 80; i++ {
		p := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData([]byte("burst-packet")),
		})
		fwd.HandlePacket(id, p)
		p.DecRef()
	}
}

func TestUDPBackWriterReleasesBufferOnErrorAndValidatesIPv6Checksum(t *testing.T) {
	s, linkEP := newTestGVisorStack(t)
	defer s.Destroy()

	// 1. Verify early error paths do not leak packetBuffer (safe to call Release via defer).
	w4 := &UDPBackWriter{
		stack:         s,
		source:        AddressFromAddr(netip.MustParseAddr("10.0.0.2")),
		sourcePort:    50000,
		sourceNetwork: header.IPv4ProtocolNumber,
	}
	bInvalid := buf.NewSize(32)
	_, _ = bInvalid.Write([]byte("bad-dest"))
	if err := w4.WritePacket(bInvalid, M.ParseSocksaddrHostPort("example.com", 53)); err == nil {
		t.Fatal("expected error for non-IP destination")
	}

	bV6ToV4 := buf.NewSize(32)
	_, _ = bV6ToV4.Write([]byte("v6-to-v4"))
	if err := w4.WritePacket(bV6ToV4, M.SocksaddrFrom(netip.MustParseAddr("2001:4860:4860::8888"), 53)); err == nil {
		t.Fatal("expected error for IPv6 destination on IPv4 writer")
	}

	// 2. Verify IPv6 writeback emits a valid UDP packet with valid RFC 1071 checksum.
	w6 := &UDPBackWriter{
		stack:         s,
		source:        AddressFromAddr(netip.MustParseAddr("fd00::2")),
		sourcePort:    50001,
		sourceNetwork: header.IPv6ProtocolNumber,
	}
	payload := []byte("ipv6-udp-checksum-check")
	b6 := buf.NewSize(64)
	_, _ = b6.Write(payload)
	if err := w6.WritePacket(b6, M.SocksaddrFrom(netip.MustParseAddr("2001:4860:4860::8888"), 443)); err != nil {
		t.Fatalf("IPv6 WritePacket failed: %v", err)
	}

	outPkt := linkEP.Read()
	if outPkt == nil {
		t.Fatal("expected IPv6 packet on loopback link endpoint")
	}
	defer outPkt.DecRef()

	ipHdr := header.IPv6(outPkt.NetworkHeader().Slice())
	udpHdr := header.UDP(outPkt.TransportHeader().Slice())
	dataView := outPkt.Data().AsRange().ToView()
	defer dataView.Release()
	if !bytes.Equal(dataView.AsSlice(), payload) {
		t.Fatalf("unexpected IPv6 payload: got %q want %q", dataView.AsSlice(), payload)
	}
	if udpHdr.Checksum() == 0 {
		t.Fatal("expected non-zero IPv6 UDP checksum")
	}
	pseudo := header.PseudoHeaderChecksum(header.UDPProtocolNumber, ipHdr.SourceAddress(), ipHdr.DestinationAddress(), udpHdr.Length())
	if !udpHdr.IsChecksumValid(ipHdr.SourceAddress(), ipHdr.DestinationAddress(), checksum.Checksum(dataView.AsSlice(), 0)) {
		t.Fatalf("invalid IPv6 UDP checksum: got 0x%x pseudo=0x%x", udpHdr.Checksum(), pseudo)
	}
}

func BenchmarkGTCPConnWrite4K(b *testing.B) {
	var wq waiter.Queue
	ep := &fakeTCPEndpoint{wq: &wq, discard: true}
	conn := newGTCPConn(&wq, ep, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1003}, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 2003})
	defer conn.Close()

	payload := bytes.Repeat([]byte("a"), 4096)
	b.SetBytes(int64(len(payload)))
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		if _, err := conn.Write(payload); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkGTCPConnWriteVectorised4K(b *testing.B) {
	var wq waiter.Queue
	ep := &fakeTCPEndpoint{wq: &wq, discard: true}
	conn := newGTCPConn(&wq, ep, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1004}, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 2004})
	defer conn.Close()

	c1 := bytes.Repeat([]byte("1"), 64)
	c2 := bytes.Repeat([]byte("2"), 2000)
	c3 := bytes.Repeat([]byte("3"), 2032)
	b.SetBytes(int64(len(c1) + len(c2) + len(c3)))
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		bufs := []*buf.Buffer{buf.As(c1), buf.As(c2), buf.As(c3)}
		if err := conn.WriteVectorised(bufs); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkGTCPConnBufferedVectorisedFallback4K(b *testing.B) {
	var wq waiter.Queue
	ep := &fakeTCPEndpoint{wq: &wq, discard: true}
	conn := newGTCPConn(&wq, ep, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 1005}, &net.TCPAddr{IP: net.IPv4(127, 0, 0, 1), Port: 2005})
	defer conn.Close()
	// Wrap via io.Writer to benchmark the old BufferedVectorisedWriter fallback path.
	fallback := bufio.NewVectorisedWriter(struct{ io.Writer }{conn})

	c1 := bytes.Repeat([]byte("1"), 64)
	c2 := bytes.Repeat([]byte("2"), 2000)
	c3 := bytes.Repeat([]byte("3"), 2032)
	b.SetBytes(int64(len(c1) + len(c2) + len(c3)))
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		bufs := []*buf.Buffer{buf.As(c1), buf.As(c2), buf.As(c3)}
		if err := fallback.WriteVectorised(bufs); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkUDPForwarderHandlePacketBackpressure(b *testing.B) {
	s, _ := newTestGVisorStack(b)
	defer s.Destroy()

	h := &noopHandler{conns: make(chan N.PacketConn, 4)}
	fwd := NewUDPForwarder(context.Background(), s, h, UDPNatOptions{
		Timeout: 30 * time.Second,
	})
	if err := fwd.Start(); err != nil {
		b.Fatal(err)
	}
	defer fwd.Close()

	id := stack.TransportEndpointID{
		RemoteAddress: AddressFromAddr(netip.MustParseAddr("10.0.0.2")),
		RemotePort:    41000,
		LocalAddress:  AddressFromAddr(netip.MustParseAddr("8.8.8.8")),
		LocalPort:     53,
	}
	payload := bytes.Repeat([]byte("u"), 1200)
	// Fill queue once so benchmark exercises saturated fast-path drop without allocating/copying buffers.
	for i := 0; i < 64; i++ {
		p := stack.NewPacketBuffer(stack.PacketBufferOptions{
			Payload: buffer.MakeWithData(payload),
		})
		fwd.HandlePacket(id, p)
		p.DecRef()
	}
	pkt := stack.NewPacketBuffer(stack.PacketBufferOptions{
		Payload: buffer.MakeWithData(payload),
	})
	defer pkt.DecRef()

	b.SetBytes(int64(len(payload)))
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		fwd.HandlePacket(id, pkt)
	}
}

func BenchmarkUDPBackWriterWritePacketIPv6(b *testing.B) {
	s, linkEP := newTestGVisorStack(b)
	defer s.Destroy()

	w6 := &UDPBackWriter{
		stack:         s,
		source:        AddressFromAddr(netip.MustParseAddr("fd00::2")),
		sourcePort:    50001,
		sourceNetwork: header.IPv6ProtocolNumber,
	}
	dest := M.SocksaddrFrom(netip.MustParseAddr("2001:4860:4860::8888"), 443)
	payload := bytes.Repeat([]byte("v"), 1200)
	b.SetBytes(int64(len(payload)))
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		pktBuf := buf.NewSize(len(payload))
		_, _ = pktBuf.Write(payload)
		if err := w6.WritePacket(pktBuf, dest); err != nil {
			b.Fatal(err)
		}
		if out := linkEP.Read(); out != nil {
			out.DecRef()
		}
	}
}
