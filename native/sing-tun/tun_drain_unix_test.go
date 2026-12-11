//go:build unix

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
	"syscall"
	"testing"
	"time"

	"github.com/sagernet/sing-tun/gtcpip/header"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"golang.org/x/sys/unix"
)

type nopFlowHandler struct{}

func (nopFlowHandler) JudgeFlow(uint8, netip.AddrPort, netip.AddrPort, []byte) FlowVerdict {
	return FlowVerdict{}
}
func (nopFlowHandler) NewDNSPacket([]byte, M.Socksaddr, M.Socksaddr, N.PacketWriter) {}
func (nopFlowHandler) NewConnectionEx(context.Context, net.Conn, M.Socksaddr, M.Socksaddr, N.CloseHandlerFunc) {
}
func (nopFlowHandler) NewPacketConnectionEx(context.Context, N.PacketConn, M.Socksaddr, M.Socksaddr, N.CloseHandlerFunc) {
}

func newNonblockDgramSocketPair(t testing.TB) (*os.File, int) {
	t.Helper()
	fds, err := unix.Socketpair(unix.AF_UNIX, unix.SOCK_DGRAM, 0)
	if err != nil {
		t.Fatalf("socketpair: %v", err)
	}
	for _, fd := range fds {
		_ = unix.SetsockoptInt(fd, unix.SOL_SOCKET, unix.SO_RCVBUF, 256*1024)
		_ = unix.SetsockoptInt(fd, unix.SOL_SOCKET, unix.SO_SNDBUF, 256*1024)
	}
	if err := unix.SetNonblock(fds[0], true); err != nil {
		_ = unix.Close(fds[0])
		_ = unix.Close(fds[1])
		t.Fatalf("set nonblock: %v", err)
	}
	readFile := os.NewFile(uintptr(fds[0]), "test-tun-dgram")
	t.Cleanup(func() {
		_ = readFile.Close()
		_ = unix.Close(fds[1])
	})
	return readFile, fds[1]
}

func TestDrainReadRawConnDrainsBatchAndCapsAt32(t *testing.T) {
	readFile, writeFd := newNonblockDgramSocketPair(t)
	rawConn, err := readFile.SyscallConn()
	if err != nil {
		t.Fatalf("SyscallConn: %v", err)
	}
	drainer := newRawConnDrainer(rawConn)

	const totalPackets = 50
	for i := 0; i < totalPackets; i++ {
		payload := make([]byte, 64)
		payload[0] = byte(i)
		payload[63] = byte(255 - i)
		if _, err := unix.Write(writeFd, payload); err != nil {
			t.Fatalf("write packet %d: %v", i, err)
		}
	}

	buffers := make([][]byte, defaultDrainBatchSize)
	for i := range buffers {
		buffers[i] = make([]byte, 256)
	}
	readN := make([]int, defaultDrainBatchSize)

	n1, err := drainer.Drain(buffers, readN)
	if err != nil {
		t.Fatalf("first drain failed: %v", err)
	}
	if n1 != defaultDrainBatchSize {
		t.Fatalf("expected first drain to cap at %d packets, got %d", defaultDrainBatchSize, n1)
	}
	for i := 0; i < n1; i++ {
		if readN[i] != 64 || buffers[i][0] != byte(i) || buffers[i][63] != byte(255-i) {
			t.Fatalf("packet %d corrupted: len=%d first=%d last=%d", i, readN[i], buffers[i][0], buffers[i][63])
		}
	}

	n2, err := drainer.Drain(buffers, readN)
	if err != nil {
		t.Fatalf("second drain failed: %v", err)
	}
	if n2 != totalPackets-defaultDrainBatchSize {
		t.Fatalf("expected remaining %d packets, got %d", totalPackets-defaultDrainBatchSize, n2)
	}
	for i := 0; i < n2; i++ {
		idx := defaultDrainBatchSize + i
		if readN[i] != 64 || buffers[i][0] != byte(idx) || buffers[i][63] != byte(255-idx) {
			t.Fatalf("packet %d corrupted: len=%d first=%d last=%d", idx, readN[i], buffers[i][0], buffers[i][63])
		}
	}
}

func TestDrainReadRawConnEOFAndCloseCleanExit(t *testing.T) {
	// Case 1: EOF on pipe returns io.EOF immediately without spinning.
	rPipe, wPipe, err := os.Pipe()
	if err != nil {
		t.Fatalf("os.Pipe: %v", err)
	}
	defer rPipe.Close()
	if err := unix.SetNonblock(int(rPipe.Fd()), true); err != nil {
		_ = wPipe.Close()
		t.Fatalf("set nonblock on pipe: %v", err)
	}
	pipeRawConn, err := rPipe.SyscallConn()
	if err != nil {
		_ = wPipe.Close()
		t.Fatalf("pipe SyscallConn: %v", err)
	}
	_ = wPipe.Close()

	buffers := [][]byte{make([]byte, 64)}
	readN := []int{0}
	pipeDrainer := newRawConnDrainer(pipeRawConn)
	n, err := pipeDrainer.Drain(buffers, readN)
	if n != 0 || !errors.Is(err, io.EOF) {
		t.Fatalf("expected (0, io.EOF) on closed pipe, got (%d, %v)", n, err)
	}

	// Case 2: Closing a blocked socketpair fd wakes rawConnDrainer cleanly.
	readFile, _ := newNonblockDgramSocketPair(t)
	rawConn, err := readFile.SyscallConn()
	if err != nil {
		t.Fatalf("SyscallConn: %v", err)
	}
	drainer := newRawConnDrainer(rawConn)
	done := make(chan error, 1)
	go func() {
		_, readErr := drainer.Drain(buffers, readN)
		done <- readErr
	}()

	select {
	case err := <-done:
		t.Fatalf("drainReadRawConn returned prematurely before close: %v", err)
	case <-time.After(20 * time.Millisecond):
	}

	_ = readFile.Close()
	select {
	case err := <-done:
		if err == nil {
			t.Fatal("expected non-nil error after closing read fd")
		}
	case <-time.After(500 * time.Millisecond):
		t.Fatal("drainReadRawConn did not exit promptly after fd close")
	}
}

type countingWriteback struct {
	flushCalls  atomic.Int64
	packetTotal atomic.Int64
}

func (c *countingWriteback) ReturnHeadroom() int { return PacketOffset }
func (c *countingWriteback) WriteReturnPackets(packets [][]byte) error {
	c.flushCalls.Add(1)
	c.packetTotal.Add(int64(len(packets)))
	return nil
}

type socketDrainTUN struct {
	readFile       *os.File
	drainer        *rawConnDrainer
	batchCap       int
	drainCalls     atomic.Int64
	writeCalls     atomic.Int64
	injectErrOnce  atomic.Pointer[error]
	onWrite        func()
	closeOnce      sync.Once
}

var _ DrainReadTUN = (*socketDrainTUN)(nil)

func newSocketDrainTUN(t testing.TB, batchCap int) (*socketDrainTUN, int) {
	t.Helper()
	readFile, writeFd := newNonblockDgramSocketPair(t)
	rawConn, err := readFile.SyscallConn()
	if err != nil {
		t.Fatalf("SyscallConn: %v", err)
	}
	return &socketDrainTUN{
		readFile: readFile,
		drainer:  newRawConnDrainer(rawConn),
		batchCap: batchCap,
	}, writeFd
}

func (d *socketDrainTUN) Read(p []byte) (int, error) { return d.readFile.Read(p) }
func (d *socketDrainTUN) Write(p []byte) (int, error) {
	d.writeCalls.Add(1)
	if d.onWrite != nil {
		d.onWrite()
	}
	return len(p), nil
}
func (d *socketDrainTUN) Name() (string, error)              { return "test-drain0", nil }
func (d *socketDrainTUN) Start() error                       { return nil }
func (d *socketDrainTUN) UpdateRouteOptions(_ Options) error { return nil }
func (d *socketDrainTUN) Close() error {
	var err error
	d.closeOnce.Do(func() {
		err = d.readFile.Close()
	})
	return err
}
func (d *socketDrainTUN) DrainBatchSize() int { return d.batchCap }
func (d *socketDrainTUN) ReadBatchDrain(buffers [][]byte, readN []int) (int, error) {
	d.drainCalls.Add(1)
	if errPtr := d.injectErrOnce.Swap(nil); errPtr != nil {
		return 0, *errPtr
	}
	return d.drainer.Drain(buffers, readN)
}

func buildTestICMPv4EchoPacket(seq uint16) []byte {
	const icmpLen = header.ICMPv4MinimumSize + 8
	const ipLen = header.IPv4MinimumSize + icmpLen
	raw := make([]byte, PacketOffset+ipLen)
	ipHdr := header.IPv4(raw[PacketOffset:])
	ipHdr.Encode(&header.IPv4Fields{
		TotalLength: ipLen,
		TTL:         64,
		Protocol:    uint8(header.ICMPv4ProtocolNumber),
		SrcAddr:     netip.MustParseAddr("172.19.0.1"),
		DstAddr:     netip.MustParseAddr("8.8.8.8"),
	})
	icmpHdr := header.ICMPv4(raw[PacketOffset+header.IPv4MinimumSize:])
	icmpHdr.SetType(header.ICMPv4Echo)
	icmpHdr.SetCode(0)
	icmpHdr.SetIdent(0x1234)
	icmpHdr.SetSequence(seq)
	icmpHdr.SetChecksum(header.ICMPv4Checksum(icmpHdr, 0))
	ipHdr.SetChecksum(^ipHdr.CalculateChecksum())
	return raw
}

func TestSystemDrainLoopSingleFlushRecoverableAndCleanExit(t *testing.T) {
	drainTUN, writeFd := newSocketDrainTUN(t, defaultDrainBatchSize)
	wb := &countingWriteback{}
	dispatcher := NewForwardDispatcher(nopFlowHandler{}, wb, logger.NOP(), 5*time.Second, 5*time.Second)
	defer dispatcher.Close()

	// Append a writeback marker during each packet write inside the same tunLoop goroutine
	// so every dispatcher.Flush() invokes wb.WriteReturnPackets with the exact batch count.
	drainTUN.onWrite = func() {
		dispatcher.writebackBatch = append(dispatcher.writebackBatch, []byte{1})
	}

	sys := &System{
		ctx:           context.Background(),
		tun:           drainTUN,
		mtu:           9000,
		logger:        logger.NOP(),
		broadcastAddr: netip.MustParseAddr("172.19.0.3"),
		dispatcher:    dispatcher,
	}

	// Enqueue 12 ICMP echo packets BEFORE starting tunLoop so they drain in 1 batch.
	const burst = 12
	for i := 0; i < burst; i++ {
		pkt := buildTestICMPv4EchoPacket(uint16(i + 1))
		if _, err := unix.Write(writeFd, pkt); err != nil {
			t.Fatalf("write burst packet %d: %v", i, err)
		}
	}

	loopDone := make(chan struct{})
	go func() {
		defer close(loopDone)
		sys.tunLoop()
	}()

	deadline := time.Now().Add(time.Second)
	for drainTUN.writeCalls.Load() < burst && time.Now().Before(deadline) {
		time.Sleep(2 * time.Millisecond)
	}
	if got := drainTUN.writeCalls.Load(); got != burst {
		t.Fatalf("expected %d writebacks, got %d", burst, got)
	}
	if got := wb.flushCalls.Load(); got != 1 {
		t.Fatalf("expected exactly 1 Flush() call for %d-packet burst, got %d", burst, got)
	}
	if got := wb.packetTotal.Load(); got != burst {
		t.Fatalf("expected %d flushed batch items, got %d", burst, got)
	}

	// Inject a recoverable error (ENOBUFS) and verify loop recovers and processes the next packet.
	recErr := error(syscall.ENOBUFS)
	drainTUN.injectErrOnce.Store(&recErr)
	if _, err := unix.Write(writeFd, buildTestICMPv4EchoPacket(99)); err != nil {
		t.Fatalf("write post-recovery packet: %v", err)
	}
	// First unblock any pending ReadBatchDrain if it was already waiting (send one more packet if needed).
	deadline = time.Now().Add(time.Second)
	for drainTUN.writeCalls.Load() < burst+1 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if got := drainTUN.writeCalls.Load(); got < burst+1 {
		t.Fatalf("expected loop to recover after ENOBUFS and process packet, writeCalls=%d", got)
	}

	// Close TUN and verify tunLoop exits cleanly without leaking goroutines.
	_ = drainTUN.Close()
	select {
	case <-loopDone:
	case <-time.After(time.Second):
		t.Fatal("System.tunLoop did not exit cleanly after TUN close")
	}
}

func BenchmarkTunReadLoopSingleVsDrain32(b *testing.B) {
	const batch = defaultDrainBatchSize
	payload := bytes.Repeat([]byte{0x5a}, 128)

	b.Run("SingleReadPerPacketFlush", func(b *testing.B) {
		readFile, writeFd := newNonblockDgramSocketPair(b)
		dispatcher := NewForwardDispatcher(nopFlowHandler{}, &countingWriteback{}, logger.NOP(), 5*time.Second, 5*time.Second)
		defer dispatcher.Close()
		buf := make([]byte, 256)

		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			for p := 0; p < batch; p++ {
				if _, err := unix.Write(writeFd, payload); err != nil {
					b.Fatalf("write: %v", err)
				}
			}
			for p := 0; p < batch; p++ {
				if _, err := readFile.Read(buf); err != nil {
					b.Fatalf("read: %v", err)
				}
				dispatcher.Flush()
			}
		}
	})

	b.Run("DrainBatch32SingleFlush", func(b *testing.B) {
		readFile, writeFd := newNonblockDgramSocketPair(b)
		rawConn, err := readFile.SyscallConn()
		if err != nil {
			b.Fatalf("SyscallConn: %v", err)
		}
		drainer := newRawConnDrainer(rawConn)
		dispatcher := NewForwardDispatcher(nopFlowHandler{}, &countingWriteback{}, logger.NOP(), 5*time.Second, 5*time.Second)
		defer dispatcher.Close()
		buffers := make([][]byte, batch)
		backing := make([]byte, batch*256)
		for i := range buffers {
			buffers[i] = backing[i*256 : (i+1)*256]
		}
		readN := make([]int, batch)

		b.ReportAllocs()
		b.ResetTimer()
		for i := 0; i < b.N; i++ {
			for p := 0; p < batch; p++ {
				if _, err := unix.Write(writeFd, payload); err != nil {
					b.Fatalf("write: %v", err)
				}
			}
			drained := 0
			for drained < batch {
				n, err := drainer.Drain(buffers[:batch-drained], readN[:batch-drained])
				if err != nil {
					b.Fatalf("drain: %v", err)
				}
				drained += n
				dispatcher.Flush()
			}
		}
	})
}
