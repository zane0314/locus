package engines

import (
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"net"
	"strconv"
	"sync"
	"time"
)

const (
	socksCopyBufSize   = 64 << 10
	loopbackTCPBufSize = 256 << 10
)

var socksCopyBufPool = sync.Pool{
	New: func() any {
		b := make([]byte, socksCopyBufSize)
		return &b
	},
}

func copyPooled(dst io.Writer, src io.Reader) (int64, error) {
	// Fast path: let *net.TCPConn (ReaderFrom/splice) and WriterTo run directly
	// without leasing a 64 KiB buffer for the lifetime of an idle connection.
	if _, ok := dst.(io.ReaderFrom); ok {
		return io.Copy(dst, src)
	}
	if _, ok := src.(io.WriterTo); ok {
		return io.Copy(dst, src)
	}
	bp := socksCopyBufPool.Get().(*[]byte)
	defer socksCopyBufPool.Put(bp)
	return io.CopyBuffer(dst, src, *bp)
}

func tuneLoopbackTCP(conn net.Conn) {
	tc, ok := conn.(*net.TCPConn)
	if !ok {
		return
	}
	_ = tc.SetNoDelay(true)
	_ = tc.SetReadBuffer(loopbackTCPBufSize)
	_ = tc.SetWriteBuffer(loopbackTCPBufSize)
}

type socksBridge struct {
	listener net.Listener
	upstream string
}

type socksAdapter struct {
	bridges []socksBridge
	mu      sync.Mutex
	closed  bool
	conns   map[net.Conn]struct{}
	wg      sync.WaitGroup
}

func prepareSocksAdapter(raw json.RawMessage) ([]byte, *socksAdapter, error) {
	var root map[string]json.RawMessage
	if err := json.Unmarshal(raw, &root); err != nil {
		return nil, nil, err
	}
	var inbounds []map[string]json.RawMessage
	if err := json.Unmarshal(root["inbounds"], &inbounds); err != nil {
		return nil, nil, err
	}

	adapter := &socksAdapter{
		conns: make(map[net.Conn]struct{}),
	}
	cleanup := func() {
		adapter.close()
	}

	reserved := make([]net.Listener, 0, len(inbounds))
	releaseReserved := func() {
		for _, ln := range reserved {
			_ = ln.Close()
		}
	}

	for i := range inbounds {
		var port int
		if err := json.Unmarshal(inbounds[i]["port"], &port); err != nil {
			releaseReserved()
			cleanup()
			return nil, nil, err
		}
		extAddr := net.JoinHostPort("127.0.0.1", strconv.Itoa(port))
		extLn, err := net.Listen("tcp4", extAddr)
		if err != nil {
			releaseReserved()
			cleanup()
			return nil, nil, fmt.Errorf("bind SOCKS adapter: %w", err)
		}

		resLn, err := net.Listen("tcp4", "127.0.0.1:0")
		if err != nil {
			_ = extLn.Close()
			releaseReserved()
			cleanup()
			return nil, nil, fmt.Errorf("reserve Xray listener: %w", err)
		}
		reserved = append(reserved, resLn)
		intPort := resLn.Addr().(*net.TCPAddr).Port
		portJSON, err := json.Marshal(intPort)
		if err != nil {
			_ = extLn.Close()
			releaseReserved()
			cleanup()
			return nil, nil, err
		}
		inbounds[i]["port"] = portJSON
		adapter.bridges = append(adapter.bridges, socksBridge{
			listener: extLn,
			upstream: net.JoinHostPort("127.0.0.1", strconv.Itoa(intPort)),
		})
	}

	// Release reserved internal ports immediately before Xray binds them.
	releaseReserved()

	inboundsJSON, err := json.Marshal(inbounds)
	if err != nil {
		cleanup()
		return nil, nil, err
	}
	root["inbounds"] = inboundsJSON
	adapted, err := json.Marshal(root)
	if err != nil {
		cleanup()
		return nil, nil, err
	}
	return adapted, adapter, nil
}

func (a *socksAdapter) start() {
	for _, b := range a.bridges {
		a.wg.Add(1)
		go a.accept(b)
	}
}

func (a *socksAdapter) accept(b socksBridge) {
	defer a.wg.Done()
	for {
		client, err := b.listener.Accept()
		if err != nil {
			return
		}
		a.mu.Lock()
		if a.closed {
			a.mu.Unlock()
			_ = client.Close()
			return
		}
		a.conns[client] = struct{}{}
		a.wg.Add(1)
		a.mu.Unlock()
		go a.handle(client, b.upstream)
	}
}

func (a *socksAdapter) forget(c net.Conn) {
	a.mu.Lock()
	delete(a.conns, c)
	a.mu.Unlock()
}

func (a *socksAdapter) close() {
	a.mu.Lock()
	if a.closed {
		a.mu.Unlock()
		return
	}
	a.closed = true
	for _, b := range a.bridges {
		_ = b.listener.Close()
	}
	for c := range a.conns {
		_ = c.Close()
	}
	a.mu.Unlock()
	a.wg.Wait()
}

func (a *socksAdapter) handle(client net.Conn, upstreamAddr string) {
	defer a.wg.Done()
	defer func() {
		a.forget(client)
		_ = client.Close()
	}()

	upstream, err := net.DialTimeout("tcp4", upstreamAddr, 5*time.Second)
	if err != nil {
		return
	}
	a.mu.Lock()
	if a.closed {
		a.mu.Unlock()
		_ = upstream.Close()
		return
	}
	a.conns[upstream] = struct{}{}
	a.mu.Unlock()
	defer func() {
		a.forget(upstream)
		_ = upstream.Close()
	}()

	tuneLoopbackTCP(client)
	tuneLoopbackTCP(upstream)

	deadline := time.Now().Add(10 * time.Second)
	_ = client.SetDeadline(deadline)
	_ = upstream.SetDeadline(deadline)
	if err := normalizeAssociate(client, upstream); err != nil {
		return
	}
	_ = client.SetDeadline(time.Time{})
	_ = upstream.SetDeadline(time.Time{})

	done := make(chan struct{})
	go func() {
		defer close(done)
		_, _ = copyPooled(client, upstream)
		if tc, ok := client.(*net.TCPConn); ok {
			_ = tc.CloseWrite()
		}
	}()
	_, _ = copyPooled(upstream, client)
	if tc, ok := upstream.(*net.TCPConn); ok {
		_ = tc.CloseWrite()
	}
	<-done
}

// normalizeAssociate proxies the SOCKS5 handshake to Xray and rewrites UDP ASSOCIATE
// requests (CMD=0x03) to ATYP=0x01 with 0.0.0.0:0 so Xray accepts sing-box UDP associations.
func normalizeAssociate(client, upstream net.Conn) error {
	var buf [264]byte
	if _, err := io.ReadFull(client, buf[:2]); err != nil {
		return err
	}
	if buf[0] != 0x05 {
		return errors.New("SOCKS5 required")
	}
	nMethods := int(buf[1])
	if _, err := io.ReadFull(client, buf[2:2+nMethods]); err != nil {
		return err
	}
	if _, err := upstream.Write(buf[:2+nMethods]); err != nil {
		return err
	}

	if _, err := io.ReadFull(upstream, buf[:2]); err != nil {
		return err
	}
	if _, err := client.Write(buf[:2]); err != nil {
		return err
	}
	switch buf[1] {
	case 0x00:
		// No authentication
	case 0x02:
		// RFC 1929 username/password subnegotiation
		var authBuf [516]byte
		if _, err := io.ReadFull(client, authBuf[:2]); err != nil {
			return err
		}
		uLen := int(authBuf[1])
		if _, err := io.ReadFull(client, authBuf[2:2+uLen]); err != nil {
			return err
		}
		pLenOffset := 2 + uLen
		if _, err := io.ReadFull(client, authBuf[pLenOffset:pLenOffset+1]); err != nil {
			return err
		}
		pLen := int(authBuf[pLenOffset])
		totalAuth := pLenOffset + 1 + pLen
		if _, err := io.ReadFull(client, authBuf[pLenOffset+1:totalAuth]); err != nil {
			return err
		}
		if _, err := upstream.Write(authBuf[:totalAuth]); err != nil {
			return err
		}
		if _, err := io.ReadFull(upstream, authBuf[:2]); err != nil {
			return err
		}
		if _, err := client.Write(authBuf[:2]); err != nil {
			return err
		}
		if authBuf[1] != 0x00 {
			return errors.New("SOCKS authentication failed")
		}
	default:
		return errors.New("unsupported SOCKS authentication method")
	}

	if _, err := io.ReadFull(client, buf[:4]); err != nil {
		return err
	}
	var reqLen int
	switch buf[3] {
	case 0x01:
		reqLen = 4 + 4 + 2
		if _, err := io.ReadFull(client, buf[4:reqLen]); err != nil {
			return err
		}
	case 0x03:
		if _, err := io.ReadFull(client, buf[4:5]); err != nil {
			return err
		}
		domLen := int(buf[4])
		reqLen = 4 + 1 + domLen + 2
		if _, err := io.ReadFull(client, buf[5:reqLen]); err != nil {
			return err
		}
	case 0x04:
		reqLen = 4 + 16 + 2
		if _, err := io.ReadFull(client, buf[4:reqLen]); err != nil {
			return err
		}
	default:
		return errors.New("invalid SOCKS address type")
	}

	if buf[1] == 0x03 {
		buf[3] = 0x01
		clear(buf[4:10])
		reqLen = 10
	}
	_, err := upstream.Write(buf[:reqLen])
	return err
}
