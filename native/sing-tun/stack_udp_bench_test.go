//go:build with_gvisor

package tun

import (
	"bytes"
	"context"
	"net"
	"net/netip"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/gvisor/pkg/tcpip/link/channel"
	"github.com/sagernet/gvisor/pkg/tcpip/stack"
	"github.com/sagernet/gvisor/pkg/tcpip/transport/udp"
	"github.com/sagernet/sing-tun/gtcpip/checksum"
	"github.com/sagernet/sing-tun/gtcpip/header"
	"github.com/sagernet/sing/common/buf"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"golang.org/x/sys/unix"
)

type gvisorSocketDrainTUN struct {
	*socketDrainTUN
}

func (g *gvisorSocketDrainTUN) NewEndpoint() (stack.LinkEndpoint, stack.NICOptions, error) {
	return nil, stack.NICOptions{}, nil
}
func (g *gvisorSocketDrainTUN) WritePacket(_ *stack.PacketBuffer) (int, error) { return 0, nil }
func (g *gvisorSocketDrainTUN) BatchSize() int                          { return 1 }

func TestMixedDrainLoopSingleFlushAndCleanClose(t *testing.T) {
	baseTUN, writeFd := newSocketDrainTUN(t, defaultDrainBatchSize)
	drainTUN := &gvisorSocketDrainTUN{socketDrainTUN: baseTUN}
	wb := &countingWriteback{}
	dispatcher := NewForwardDispatcher(nopFlowHandler{}, wb, logger.NOP(), 5*time.Second, 5*time.Second)
	defer dispatcher.Close()

	baseTUN.onWrite = func() {
		dispatcher.writebackBatch = append(dispatcher.writebackBatch, []byte{1})
	}

	mixed := &Mixed{
		System: &System{
			ctx:           context.Background(),
			tun:           drainTUN,
			mtu:           9000,
			logger:        logger.NOP(),
			broadcastAddr: netip.MustParseAddr("172.19.0.3"),
			dispatcher:    dispatcher,
		},
		tun: drainTUN,
	}

	const burst = 12
	for i := 0; i < burst; i++ {
		if _, err := unix.Write(writeFd, buildTestICMPv4EchoPacket(uint16(i+1))); err != nil {
			t.Fatalf("write burst packet %d: %v", i, err)
		}
	}

	loopDone := make(chan struct{})
	go func() {
		defer close(loopDone)
		mixed.tunLoop()
	}()

	deadline := time.Now().Add(time.Second)
	for baseTUN.writeCalls.Load() < burst && time.Now().Before(deadline) {
		time.Sleep(2 * time.Millisecond)
	}
	if got := baseTUN.writeCalls.Load(); got != burst {
		t.Fatalf("expected %d writebacks in Mixed.drainLoop, got %d", burst, got)
	}
	if got := wb.flushCalls.Load(); got != 1 {
		t.Fatalf("expected exactly 1 Flush() call in Mixed.drainLoop for %d-packet burst, got %d", burst, got)
	}
	if got := wb.packetTotal.Load(); got != burst {
		t.Fatalf("expected %d flushed batch items, got %d", burst, got)
	}

	_ = drainTUN.Close()
	select {
	case <-loopDone:
	case <-time.After(time.Second):
		t.Fatal("Mixed.tunLoop did not exit cleanly after TUN close")
	}
}

type udpTestRecord struct {
	source      M.Socksaddr
	destination M.Socksaddr
	payload     []byte
}

type udpTestHandler struct {
	discard     bool
	received    chan udpTestRecord
	packetCount atomic.Int64
	batchTarget atomic.Int64
	batchDone   chan struct{}
	wg          sync.WaitGroup
}

func (h *udpTestHandler) recordDelivered() {
	n := h.packetCount.Add(1)
	if h.batchDone != nil && n == h.batchTarget.Load() {
		select {
		case h.batchDone <- struct{}{}:
		default:
		}
	}
}

func (h *udpTestHandler) JudgeFlow(uint8, netip.AddrPort, netip.AddrPort, []byte) FlowVerdict {
	return FlowVerdict{}
}
func (h *udpTestHandler) NewDNSPacket([]byte, M.Socksaddr, M.Socksaddr, N.PacketWriter) {}
func (h *udpTestHandler) NewConnectionEx(context.Context, net.Conn, M.Socksaddr, M.Socksaddr, N.CloseHandlerFunc) {
}

func (h *udpTestHandler) NewPacketConnectionEx(ctx context.Context, conn N.PacketConn, source M.Socksaddr, destination M.Socksaddr, onClose N.CloseHandlerFunc) {
	h.wg.Add(1)
	go func() {
		defer h.wg.Done()
		defer func() {
			if onClose != nil {
				onClose(nil)
			}
		}()
		if h.discard {
			readWaiter, ok := conn.(N.PacketReadWaiter)
			if ok {
				for {
					b, _, err := readWaiter.WaitReadPacket()
					if err != nil {
						return
					}
					h.recordDelivered()
					b.Release()
				}
			}
		}
		buffer := buf.NewPacket()
		defer buffer.Release()
		for {
			buffer.Reset()
			dest, err := conn.ReadPacket(buffer)
			if err != nil {
				return
			}
			h.recordDelivered()
			if !h.discard && h.received != nil {
				cp := make([]byte, buffer.Len())
				copy(cp, buffer.Bytes())
				select {
				case h.received <- udpTestRecord{source: source, destination: dest, payload: cp}:
				case <-ctx.Done():
					return
				}
			}
		}
	}()
}

type nopTun struct{}

func (nopTun) Read([]byte) (int, error)          { return 0, nil }
func (nopTun) Write(p []byte) (int, error)       { return len(p), nil }
func (nopTun) Name() (string, error)             { return "nop0", nil }
func (nopTun) Start() error                      { return nil }
func (nopTun) Close() error                      { return nil }
func (nopTun) UpdateRouteOptions(Options) error { return nil }
func (nopTun) NewEndpoint() (stack.LinkEndpoint, stack.NICOptions, error) {
	return nil, stack.NICOptions{}, nil
}
func (nopTun) WritePacket(*stack.PacketBuffer) (int, error) { return 0, nil }

func buildIPv4UDPPacket(src, dst netip.Addr, srcPort, dstPort uint16, payload []byte, flags uint8, fragOffset uint16) []byte {
	udpLen := header.UDPMinimumSize + len(payload)
	totalLen := header.IPv4MinimumSize + udpLen
	raw := make([]byte, totalLen)
	ipHdr := header.IPv4(raw)
	ipHdr.Encode(&header.IPv4Fields{
		TotalLength:    uint16(totalLen),
		ID:             0x4242,
		Flags:          flags,
		FragmentOffset: fragOffset,
		TTL:            64,
		Protocol:       uint8(header.UDPProtocolNumber),
		SrcAddr:        src,
		DstAddr:        dst,
	})
	udpHdr := header.UDP(raw[header.IPv4MinimumSize:])
	udpHdr.Encode(&header.UDPFields{
		SrcPort: srcPort,
		DstPort: dstPort,
		Length:  uint16(udpLen),
	})
	copy(raw[header.IPv4MinimumSize+header.UDPMinimumSize:], payload)
	xsum := header.PseudoHeaderChecksum(header.UDPProtocolNumber, ipHdr.SourceAddressSlice(), ipHdr.DestinationAddressSlice(), uint16(udpLen))
	xsum = checksum.Checksum(payload, xsum)
	udpHdr.SetChecksum(^udpHdr.CalculateChecksum(xsum))
	ipHdr.SetChecksum(^ipHdr.CalculateChecksum())
	return raw
}

func buildIPv6UDPPacket(src, dst netip.Addr, srcPort, dstPort uint16, payload []byte) []byte {
	udpLen := header.UDPMinimumSize + len(payload)
	raw := make([]byte, header.IPv6MinimumSize+udpLen)
	ipHdr := header.IPv6(raw)
	ipHdr.Encode(&header.IPv6Fields{
		PayloadLength:     uint16(udpLen),
		TransportProtocol: header.UDPProtocolNumber,
		HopLimit:          64,
		SrcAddr:           src,
		DstAddr:           dst,
	})
	udpHdr := header.UDP(raw[header.IPv6MinimumSize:])
	udpHdr.Encode(&header.UDPFields{
		SrcPort: srcPort,
		DstPort: dstPort,
		Length:  uint16(udpLen),
	})
	copy(raw[header.IPv6MinimumSize+header.UDPMinimumSize:], payload)
	xsum := header.PseudoHeaderChecksum(header.UDPProtocolNumber, ipHdr.SourceAddressSlice(), ipHdr.DestinationAddressSlice(), uint16(udpLen))
	xsum = checksum.Checksum(payload, xsum)
	udpHdr.SetChecksum(^udpHdr.CalculateChecksum(xsum))
	return raw
}

func TestSystemStackUDPForwardIPv4IPv6AndFragmentDrop(t *testing.T) {
	ctx, cancel := context.WithCancel(context.Background())
	defer cancel()

	handler := &udpTestHandler{received: make(chan udpTestRecord, 8)}
	sys := &System{
		ctx:           ctx,
		tun:           nopTun{},
		mtu:           9000,
		handler:       handler,
		logger:        logger.NOP(),
		broadcastAddr: netip.MustParseAddr("172.19.0.3"),
	}
	sys.udpNat = NewUDPNat(UDPNatOptions{
		Timeout: 5 * time.Second,
		Handler: handler,
		Prepare: sys.preparePacketConnection,
	})
	if err := sys.udpNat.Start(); err != nil {
		t.Fatalf("udpNat.Start: %v", err)
	}
	defer func() {
		sys.udpNat.Close()
		cancel()
		handler.wg.Wait()
	}()

	// 1. Valid IPv4 UDP packet forwards cleanly.
	v4Src := netip.MustParseAddr("172.19.0.1")
	v4Dst := netip.MustParseAddr("1.1.1.1")
	v4Pkt := buildIPv4UDPPacket(v4Src, v4Dst, 41000, 443, []byte("quic-v4-hello"), 0, 0)
	if wb, err := sys.processIPv4(header.IPv4(v4Pkt)); err != nil || wb {
		t.Fatalf("processIPv4 valid UDP failed: wb=%v err=%v", wb, err)
	}
	select {
	case rec := <-handler.received:
		if rec.source.Addr != v4Src || rec.source.Port != 41000 || rec.destination.Addr != v4Dst || rec.destination.Port != 443 || string(rec.payload) != "quic-v4-hello" {
			t.Fatalf("unexpected v4 UDP record: %+v", rec)
		}
	case <-time.After(time.Second):
		t.Fatal("timed out waiting for IPv4 UDP packet")
	}

	// 2. Valid IPv6 UDP packet forwards cleanly.
	v6Src := netip.MustParseAddr("fdfe:dcba:9876::1")
	v6Dst := netip.MustParseAddr("2606:4700:4700::1111")
	v6Pkt := buildIPv6UDPPacket(v6Src, v6Dst, 42000, 443, []byte("quic-v6-hello"))
	if wb, err := sys.processIPv6(header.IPv6(v6Pkt)); err != nil || wb {
		t.Fatalf("processIPv6 valid UDP failed: wb=%v err=%v", wb, err)
	}
	select {
	case rec := <-handler.received:
		if rec.source.Addr != v6Src || rec.source.Port != 42000 || rec.destination.Addr != v6Dst || rec.destination.Port != 443 || string(rec.payload) != "quic-v6-hello" {
			t.Fatalf("unexpected v6 UDP record: %+v", rec)
		}
	case <-time.After(time.Second):
		t.Fatal("timed out waiting for IPv6 UDP packet")
	}

	// 3. Fragmented IPv4 UDP packets (MF=1 and FragmentOffset>0) explicitly return drop error without crashing.
	fragFirst := buildIPv4UDPPacket(v4Src, v4Dst, 41001, 443, []byte("frag-part-1"), header.IPv4FlagMoreFragments, 0)
	if wb, err := sys.processIPv4(header.IPv4(fragFirst)); err == nil || !strings.Contains(err.Error(), "fragment dropped") || wb {
		t.Fatalf("expected fragment dropped error for MF=1 packet, got wb=%v err=%v", wb, err)
	}
	fragNext := buildIPv4UDPPacket(v4Src, v4Dst, 41001, 443, []byte("frag-part-2"), 0, 185)
	if wb, err := sys.processIPv4(header.IPv4(fragNext)); err == nil || !strings.Contains(err.Error(), "fragment dropped") || wb {
		t.Fatalf("expected fragment dropped error for offset>0 packet, got wb=%v err=%v", wb, err)
	}

	// Confirm no fragmented packet leaked to handler.
	select {
	case rec := <-handler.received:
		t.Fatalf("unexpected UDP delivery for fragmented packet: %+v", rec)
	case <-time.After(30 * time.Millisecond):
	}
}

func BenchmarkUDPPathSystemVsMixed(b *testing.B) {
	payload := bytes.Repeat([]byte{0x42}, 1200)
	v4Src := netip.MustParseAddr("172.19.0.1")
	v4Dst := netip.MustParseAddr("1.1.1.1")
	v4Pkt := buildIPv4UDPPacket(v4Src, v4Dst, 51000, 443, payload, 0, 0)

	v6Src := netip.MustParseAddr("fdfe:dcba:9876::1")
	v6Dst := netip.MustParseAddr("2606:4700:4700::1111")
	v6Pkt := buildIPv6UDPPacket(v6Src, v6Dst, 52000, 443, payload)

	newSystemFixture := func(b *testing.B) (*System, *udpTestHandler, func()) {
		ctx, cancel := context.WithCancel(context.Background())
		handler := &udpTestHandler{discard: true, batchDone: make(chan struct{}, 1)}
		sys := &System{
			ctx:           ctx,
			tun:           nopTun{},
			mtu:           9000,
			handler:       handler,
			logger:        logger.NOP(),
			broadcastAddr: netip.MustParseAddr("172.19.0.3"),
		}
		sys.udpNat = NewUDPNat(UDPNatOptions{
			Timeout: 30 * time.Second,
			Handler: handler,
			Prepare: sys.preparePacketConnection,
		})
		if err := sys.udpNat.Start(); err != nil {
			cancel()
			b.Fatalf("udpNat.Start: %v", err)
		}
		return sys, handler, func() {
			sys.udpNat.Close()
			cancel()
			handler.wg.Wait()
		}
	}

	newMixedFixture := func(b *testing.B) (*Mixed, *udpTestHandler, func()) {
		ctx, cancel := context.WithCancel(context.Background())
		handler := &udpTestHandler{discard: true, batchDone: make(chan struct{}, 1)}
		endpoint := channel.New(1024, 9000, "")
		ipStack, err := NewGVisorStack(endpoint)
		if err != nil {
			cancel()
			b.Fatalf("NewGVisorStack: %v", err)
		}
		udpForwarder := NewUDPForwarder(ctx, ipStack, handler, UDPNatOptions{Timeout: 30 * time.Second})
		if err := udpForwarder.Start(); err != nil {
			ipStack.Close()
			cancel()
			b.Fatalf("udpForwarder.Start: %v", err)
		}
		ipStack.SetTransportProtocolHandler(udp.ProtocolNumber, udpForwarder.HandlePacket)
		mixed := &Mixed{
			System: &System{
				ctx:           ctx,
				tun:           nopTun{},
				mtu:           9000,
				handler:       handler,
				logger:        logger.NOP(),
				broadcastAddr: netip.MustParseAddr("172.19.0.3"),
			},
			tun:          nopTun{},
			stack:        ipStack,
			endpoint:     endpoint,
			udpForwarder: udpForwarder,
		}
		return mixed, handler, func() {
			udpForwarder.Close()
			endpoint.Attach(nil)
			ipStack.Close()
			cancel()
			handler.wg.Wait()
		}
	}

	// Strictly smaller than udpNatConn.packetChan capacity (64) so every batch is
	// guaranteed to fit without silent drops; waiting per batch ensures 100% delivery.
	const udpBenchBatchSize = 32
	runBoundedBatch := func(b *testing.B, handler *udpTestHandler, inject func() error) {
		handler.batchTarget.Store(1)
		if err := inject(); err != nil {
			b.Fatalf("warmup: %v", err)
		}
		select {
		case <-handler.batchDone:
		case <-time.After(5 * time.Second):
			b.Fatal("timed out waiting for warmup UDP packet delivery")
		}

		startDelivered := handler.packetCount.Load()
		target := startDelivered
		expectedTotal := int64(b.N) * udpBenchBatchSize

		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			target += udpBenchBatchSize
			handler.batchTarget.Store(target)
			for p := 0; p < udpBenchBatchSize; p++ {
				if err := inject(); err != nil {
					b.Fatalf("inject: %v", err)
				}
			}
			<-handler.batchDone
		}
		b.StopTimer()

		delivered := handler.packetCount.Load() - startDelivered
		if delivered != expectedTotal {
			b.Fatalf("UDP benchmark packet drop: delivered=%d != sent=%d", delivered, expectedTotal)
		}
		b.ReportMetric(float64(b.Elapsed().Nanoseconds())/float64(delivered), "ns/pkt")
		b.ReportMetric(float64(delivered)/float64(b.N), "delivered/op")
	}

	b.Run("System_IPv4_UDP_1200B", func(b *testing.B) {
		sys, handler, cleanup := newSystemFixture(b)
		defer cleanup()
		runBoundedBatch(b, handler, func() error {
			_, err := sys.processIPv4(header.IPv4(v4Pkt))
			return err
		})
	})

	b.Run("Mixed_IPv4_UDP_1200B", func(b *testing.B) {
		mixed, handler, cleanup := newMixedFixture(b)
		defer cleanup()
		runBoundedBatch(b, handler, func() error {
			_, err := mixed.processIPv4(header.IPv4(v4Pkt))
			return err
		})
	})

	b.Run("System_IPv6_UDP_1200B", func(b *testing.B) {
		sys, handler, cleanup := newSystemFixture(b)
		defer cleanup()
		runBoundedBatch(b, handler, func() error {
			_, err := sys.processIPv6(header.IPv6(v6Pkt))
			return err
		})
	})

	b.Run("Mixed_IPv6_UDP_1200B", func(b *testing.B) {
		mixed, handler, cleanup := newMixedFixture(b)
		defer cleanup()
		runBoundedBatch(b, handler, func() error {
			_, err := mixed.processIPv6(header.IPv6(v6Pkt))
			return err
		})
	})
}
