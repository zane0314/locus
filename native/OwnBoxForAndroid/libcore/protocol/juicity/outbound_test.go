package juicity

import (
	"context"
	"errors"
	"net"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/log"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

type stubPacketConn struct {
	net.PacketConn
	closed atomic.Bool
}

func (c *stubPacketConn) Close() error {
	c.closed.Store(true)
	return nil
}

type stubJuicityClient struct {
	dialStarted chan struct{}
	dialRelease chan struct{}
	dialErr     error
	closes      atomic.Int32
	inHandshake atomic.Int32
	closedWhile atomic.Int32
}

func (c *stubJuicityClient) DialConn(ctx context.Context, destination M.Socksaddr) (net.Conn, error) {
	c.inHandshake.Add(1)
	defer c.inHandshake.Add(-1)
	if c.dialStarted != nil {
		select {
		case c.dialStarted <- struct{}{}:
		default:
		}
	}
	if c.dialRelease != nil {
		<-c.dialRelease
	}
	if c.dialErr != nil {
		return nil, c.dialErr
	}
	a, b := net.Pipe()
	_ = b.Close()
	return a, nil
}

func (c *stubJuicityClient) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	c.inHandshake.Add(1)
	defer c.inHandshake.Add(-1)
	if c.dialStarted != nil {
		select {
		case c.dialStarted <- struct{}{}:
		default:
		}
	}
	if c.dialRelease != nil {
		<-c.dialRelease
	}
	if c.dialErr != nil {
		return nil, c.dialErr
	}
	return &stubPacketConn{}, nil
}

func (c *stubJuicityClient) CloseWithError(err error) error {
	if c.inHandshake.Load() > 0 {
		c.closedWhile.Add(1)
	}
	c.closes.Add(1)
	return nil
}

func newTestJuicityOutbound(client juicityClient) *Outbound {
	return &Outbound{
		Adapter:  outbound.NewAdapter(TypeJuicity, "juicity-test", []string{N.NetworkTCP, N.NetworkUDP}, nil),
		logger:   log.NewNOPFactory().Logger(),
		client:   client,
		keepIdle: true,
	}
}

func TestJuicityOutboundPreReservesSlotDuringHandshakeAndReleasesOnFailure(t *testing.T) {
	// 1. TCP handshake in progress: CloseIdleConnections and SetKeepIdleConnections(false) must NOT close client.
	tcpClient := &stubJuicityClient{
		dialStarted: make(chan struct{}, 1),
		dialRelease: make(chan struct{}),
		dialErr:     errors.New("handshake failed"),
	}
	tcpOut := newTestJuicityOutbound(tcpClient)

	dialDone := make(chan error, 1)
	go func() {
		_, err := tcpOut.DialContext(context.Background(), N.NetworkTCP, M.ParseSocksaddrHostPort("1.1.1.1", 443))
		dialDone <- err
	}()

	select {
	case <-tcpClient.dialStarted:
	case <-time.After(time.Second):
		t.Fatal("TCP dial did not start")
	}

	tcpOut.CloseIdleConnections()
	tcpOut.SetKeepIdleConnections(false)
	if tcpClient.closes.Load() != 0 {
		t.Fatalf("CloseWithError called during in-flight TCP handshake: closes=%d", tcpClient.closes.Load())
	}

	// Once handshake fails, slot is released and keepIdle=false immediately triggers idle close.
	close(tcpClient.dialRelease)
	if err := <-dialDone; err == nil {
		t.Fatal("expected TCP dial error")
	}
	if tcpClient.closes.Load() != 1 {
		t.Fatalf("expected 1 CloseWithError after failed TCP handshake released slot with keepIdle=false, got %d", tcpClient.closes.Load())
	}

	// 2. UDP ListenPacket handshake in progress -> succeeds -> stays open until PacketConn.Close().
	udpClient := &stubJuicityClient{
		dialStarted: make(chan struct{}, 1),
		dialRelease: make(chan struct{}),
	}
	udpOut := newTestJuicityOutbound(udpClient)

	udpDone := make(chan net.PacketConn, 1)
	go func() {
		pc, err := udpOut.ListenPacket(context.Background(), M.ParseSocksaddrHostPort("1.1.1.1", 53))
		if err != nil {
			t.Errorf("ListenPacket failed: %v", err)
			udpDone <- nil
			return
		}
		udpDone <- pc
	}()

	select {
	case <-udpClient.dialStarted:
	case <-time.After(time.Second):
		t.Fatal("UDP ListenPacket did not start")
	}

	udpOut.CloseIdleConnections()
	udpOut.SetKeepIdleConnections(false)
	if udpClient.closes.Load() != 0 {
		t.Fatalf("CloseWithError called during in-flight UDP handshake: closes=%d", udpClient.closes.Load())
	}

	close(udpClient.dialRelease)
	pc := <-udpDone
	if pc == nil {
		t.Fatal("missing PacketConn")
	}
	udpOut.CloseIdleConnections()
	if udpClient.closes.Load() != 0 {
		t.Fatalf("CloseWithError called while UDP PacketConn is still active: closes=%d", udpClient.closes.Load())
	}
	_ = pc.Close()
	if udpClient.closes.Load() != 1 {
		t.Fatalf("expected CloseWithError once UDP PacketConn closed with keepIdle=false, got %d", udpClient.closes.Load())
	}
}

func TestJuicityOutboundConcurrentDialAndCloseIdleNeverInterruptsHandshake(t *testing.T) {
	client := &stubJuicityClient{}
	out := newTestJuicityOutbound(client)

	var wg sync.WaitGroup
	stop := make(chan struct{})

	for i := 0; i < 4; i++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for n := 0; n < 50; n++ {
				if id%2 == 0 {
					c, err := out.DialContext(context.Background(), N.NetworkTCP, M.ParseSocksaddrHostPort("1.1.1.1", 443))
					if err == nil {
						_ = c.Close()
					}
				} else {
					pc, err := out.ListenPacket(context.Background(), M.ParseSocksaddrHostPort("1.1.1.1", 53))
					if err == nil {
						_ = pc.Close()
					}
				}
			}
		}(i)
	}

	closerDone := make(chan struct{})
	go func() {
		defer close(closerDone)
		keep := false
		for {
			select {
			case <-stop:
				return
			default:
				out.CloseIdleConnections()
				out.SetKeepIdleConnections(keep)
				keep = !keep
			}
		}
	}()

	wg.Wait()
	close(stop)
	<-closerDone

	if got := client.closedWhile.Load(); got != 0 {
		t.Fatalf("CloseWithError interrupted %d in-flight handshakes", got)
	}
}
