package wireguard

import (
	"context"
	"net"
	"net/netip"
	"sync"
	"sync/atomic"
	"time"

	"github.com/sagernet/sing/common"
	"github.com/sagernet/sing/common/bufio"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/wireguard-go/conn"
)

var _ conn.Bind = (*ClientBind)(nil)

type ClientBind struct {
	ctx                 context.Context
	logger              logger.Logger
	bindCtx             context.Context
	bindDone            context.CancelFunc
	dialer              N.Dialer
	reservedAccess      sync.RWMutex
	reservedForEndpoint map[netip.AddrPort][3]uint8
	bindAccess          sync.Mutex
	connAccess          sync.Mutex
	conn                atomic.Pointer[wireConn]
	connReady           chan struct{}
	readFailures        atomic.Int32
	done                chan struct{}
	destination         M.Socksaddr
	reserved            [3]uint8
}

const (
	clientBindRetryBase = time.Second
	clientBindRetryMax  = 30 * time.Second
)

func clientBindBackoff(failures int32) time.Duration {
	if failures <= 1 {
		return clientBindRetryBase
	}
	shift := failures - 1
	if shift > 5 {
		shift = 5
	}
	delay := clientBindRetryBase << shift
	if delay > clientBindRetryMax {
		return clientBindRetryMax
	}
	return delay
}

func NewClientBind(ctx context.Context, logger logger.Logger, dialer N.Dialer, destination M.Socksaddr, reserved [3]uint8) *ClientBind {
	return &ClientBind{
		ctx:                 ctx,
		logger:              logger,
		dialer:              dialer,
		reservedForEndpoint: make(map[netip.AddrPort][3]uint8),
		connReady:           make(chan struct{}, 1),
		done:                make(chan struct{}),
		destination:         destination,
		reserved:            reserved,
	}
}

func (c *ClientBind) connect() (*wireConn, error) {
	c.bindAccess.Lock()
	bindCtx, done := c.bindCtx, c.done
	c.bindAccess.Unlock()
	select {
	case <-done:
		return nil, net.ErrClosed
	default:
	}
	serverConn := c.conn.Load()
	if serverConn != nil {
		select {
		case <-serverConn.done:
		default:
			return serverConn, nil
		}
	}
	c.connAccess.Lock()
	defer c.connAccess.Unlock()
	select {
	case <-done:
		return nil, net.ErrClosed
	default:
	}
	if bindCtx == nil {
		return nil, net.ErrClosed
	}
	serverConn = c.conn.Load()
	if serverConn != nil {
		select {
		case <-serverConn.done:
		default:
			return serverConn, nil
		}
	}
	udpConn, err := c.dialer.ListenPacket(bindCtx, c.destination)
	if err != nil {
		return nil, err
	}
	serverConn = &wireConn{
		PacketConn: bufio.NewPacketConn(udpConn),
		done:       make(chan struct{}),
	}
	c.conn.Store(serverConn)
	c.notifyConnReady()
	return serverConn, nil
}

func (c *ClientBind) currentConn() *wireConn {
	serverConn := c.conn.Load()
	if serverConn == nil {
		return nil
	}
	select {
	case <-serverConn.done:
		return nil
	default:
		return serverConn
	}
}

func (c *ClientBind) notifyConnReady() {
	c.bindAccess.Lock()
	ch := c.connReady
	c.bindAccess.Unlock()
	if ch == nil {
		return
	}
	select {
	case ch <- struct{}{}:
	default:
	}
}

func (c *ClientBind) channels() (<-chan struct{}, <-chan struct{}) {
	c.bindAccess.Lock()
	defer c.bindAccess.Unlock()
	if c.connReady == nil {
		c.connReady = make(chan struct{}, 1)
	}
	return c.done, c.connReady
}

func (c *ClientBind) Open(port uint16) (fns []conn.ReceiveFunc, actualPort uint16, err error) {
	c.bindAccess.Lock()
	defer c.bindAccess.Unlock()
	if c.bindDone != nil {
		c.bindDone()
	}
	select {
	case <-c.done:
		c.done = make(chan struct{})
	default:
	}
	if c.connReady == nil {
		c.connReady = make(chan struct{}, 1)
	}
	c.readFailures.Store(0)
	c.bindCtx, c.bindDone = context.WithCancel(c.ctx)
	return []conn.ReceiveFunc{c.receive}, 0, nil
}

func (c *ClientBind) receive(packets [][]byte, sizes []int, eps []conn.Endpoint) (count int, err error) {
	done, ready := c.channels()
	udpConn := c.currentConn()
	if udpConn == nil {
		select {
		case <-done:
			return 0, net.ErrClosed
		case <-ready:
		}
		udpConn = c.currentConn()
		if udpConn == nil {
			return 0, nil
		}
	}
	n, addr, err := udpConn.ReadFrom(packets[0])
	if err != nil {
		udpConn.Close()
		c.conn.CompareAndSwap(udpConn, nil)
		select {
		case <-done:
			return 0, net.ErrClosed
		default:
			c.logger.Error(E.Cause(err, "read packet"))
			err = nil
		}
		delay := clientBindBackoff(c.readFailures.Add(1))
		timer := time.NewTimer(delay)
		defer timer.Stop()
		select {
		case <-done:
			return 0, net.ErrClosed
		case <-timer.C:
		}
		return 0, nil
	}
	c.readFailures.Store(0)
	sizes[0] = n
	if n > 3 {
		b := packets[0]
		clear(b[1:4])
	}
	eps[0] = remoteEndpoint(M.SocksaddrFromNet(addr).Unwrap().AddrPort())
	count = 1
	return
}

func (c *ClientBind) doneChannel() <-chan struct{} {
	c.bindAccess.Lock()
	defer c.bindAccess.Unlock()
	return c.done
}

func (c *ClientBind) Close() error {
	c.bindAccess.Lock()
	select {
	case <-c.done:
	default:
		close(c.done)
	}
	if c.bindDone != nil {
		c.bindDone()
		c.bindDone = nil
	}
	c.bindCtx = nil
	c.bindAccess.Unlock()
	c.connAccess.Lock()
	connection := c.conn.Swap(nil)
	c.connAccess.Unlock()
	return common.Close(common.PtrOrNil(connection))
}

func (c *ClientBind) SetMark(mark uint32) error {
	return nil
}

func (c *ClientBind) Send(bufs [][]byte, ep conn.Endpoint, offset int) error {
	udpConn, err := c.connect()
	if err != nil {
		done, _ := c.channels()
		timer := time.NewTimer(clientBindRetryBase)
		defer timer.Stop()
		select {
		case <-done:
		case <-timer.C:
		}
		return err
	}
	destination := netip.AddrPort(ep.(remoteEndpoint))
	for _, buf := range bufs {
		if offset > 0 {
			buf = buf[offset:]
		}
		if len(buf) > 3 {
			c.reservedAccess.RLock()
			reserved, loaded := c.reservedForEndpoint[destination]
			c.reservedAccess.RUnlock()
			if !loaded {
				reserved = c.reserved
			}
			copy(buf[1:4], reserved[:])
		}
		_, err = udpConn.WriteTo(buf, M.SocksaddrFromNetIP(destination).UDPAddr())
		if err != nil {
			udpConn.Close()
			c.conn.CompareAndSwap(udpConn, nil)
			return err
		}
	}
	return nil
}

func (c *ClientBind) ParseEndpoint(s string) (conn.Endpoint, error) {
	ap, err := netip.ParseAddrPort(s)
	if err != nil {
		return nil, err
	}
	return remoteEndpoint(ap), nil
}

func (c *ClientBind) BatchSize() int {
	return 1
}

func (c *ClientBind) SetReservedForEndpoint(destination netip.AddrPort, reserved [3]byte) {
	c.reservedAccess.Lock()
	c.reservedForEndpoint[destination] = reserved
	c.reservedAccess.Unlock()
}

type wireConn struct {
	net.PacketConn
	access sync.Mutex
	done   chan struct{}
}

func (w *wireConn) Close() error {
	w.access.Lock()
	defer w.access.Unlock()
	select {
	case <-w.done:
		return net.ErrClosed
	default:
	}
	w.PacketConn.Close()
	close(w.done)
	return nil
}

var _ conn.Endpoint = (*remoteEndpoint)(nil)

type remoteEndpoint netip.AddrPort

func (e remoteEndpoint) ClearSrc() {
}

func (e remoteEndpoint) SrcToString() string {
	return ""
}

func (e remoteEndpoint) DstToString() string {
	return netip.AddrPort(e).String()
}

func (e remoteEndpoint) DstToBytes() []byte {
	b, _ := netip.AddrPort(e).MarshalBinary()
	return b
}

func (e remoteEndpoint) DstIP() netip.Addr {
	return netip.AddrPort(e).Addr()
}

func (e remoteEndpoint) SrcIP() netip.Addr {
	return netip.Addr{}
}
