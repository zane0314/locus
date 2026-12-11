package engines

import (
	"bytes"
	"io"
	"net"
	"testing"
	"time"
)

func TestNormalizeAssociateRFC1929AndDomainConnect(t *testing.T) {
	c1, s1 := net.Pipe()
	c2, s2 := net.Pipe()
	defer c1.Close()
	defer s1.Close()
	defer c2.Close()
	defer s2.Close()

	domain := "example.com"
	connectReq := append([]byte{0x05, 0x01, 0x00, 0x03, byte(len(domain))}, []byte(domain)...)
	connectReq = append(connectReq, 0x01, 0xbb) // port 443

	go func() {
		_, _ = c1.Write([]byte{0x05, 0x02, 0x00, 0x02})
		var rep [2]byte
		_, _ = io.ReadFull(c1, rep[:])
		// RFC 1929 auth: ver=1, ulen=4 "user", plen=4 "pass"
		_, _ = c1.Write([]byte{0x01, 0x04, 'u', 's', 'e', 'r', 0x04, 'p', 'a', 's', 's'})
		_, _ = io.ReadFull(c1, rep[:])
		_, _ = c1.Write(connectReq)
		_ = c1.Close()
	}()

	done := make(chan error, 1)
	go func() {
		done <- normalizeAssociate(s1, c2)
	}()

	var greet [4]byte
	if _, err := io.ReadFull(s2, greet[:]); err != nil {
		t.Fatalf("read greeting: %v", err)
	}
	if !bytes.Equal(greet[:], []byte{0x05, 0x02, 0x00, 0x02}) {
		t.Fatalf("unexpected greeting: %x", greet)
	}
	if _, err := s2.Write([]byte{0x05, 0x02}); err != nil {
		t.Fatalf("write method reply: %v", err)
	}

	var auth [11]byte
	if _, err := io.ReadFull(s2, auth[:]); err != nil {
		t.Fatalf("read auth: %v", err)
	}
	if !bytes.Equal(auth[:], []byte{0x01, 0x04, 'u', 's', 'e', 'r', 0x04, 'p', 'a', 's', 's'}) {
		t.Fatalf("unexpected auth payload: %x", auth)
	}
	if _, err := s2.Write([]byte{0x01, 0x00}); err != nil {
		t.Fatalf("write auth reply: %v", err)
	}

	gotReq := make([]byte, len(connectReq))
	if _, err := io.ReadFull(s2, gotReq); err != nil {
		t.Fatalf("read connect req: %v", err)
	}
	if err := <-done; err != nil {
		t.Fatalf("normalizeAssociate failed: %v", err)
	}
	if !bytes.Equal(gotReq, connectReq) {
		t.Fatalf("domain CONNECT was altered: got %x want %x", gotReq, connectReq)
	}
}

func TestNormalizeAssociateIPv6UDPAssociateAndErrors(t *testing.T) {
	// IPv6 UDP ASSOCIATE must still be rewritten to 0.0.0.0:0.
	c1, s1 := net.Pipe()
	c2, s2 := net.Pipe()
	defer c1.Close()
	defer s1.Close()
	defer c2.Close()
	defer s2.Close()

	go func() {
		_, _ = c1.Write([]byte{0x05, 0x01, 0x00})
		var rep [2]byte
		_, _ = io.ReadFull(c1, rep[:])
		req := make([]byte, 4+16+2)
		req[0], req[1], req[2], req[3] = 0x05, 0x03, 0x00, 0x04
		req[19] = 1
		req[20], req[21] = 0x1f, 0x90
		_, _ = c1.Write(req)
		_ = c1.Close()
	}()

	done := make(chan error, 1)
	go func() {
		done <- normalizeAssociate(s1, c2)
	}()

	var greet [3]byte
	if _, err := io.ReadFull(s2, greet[:]); err != nil {
		t.Fatal(err)
	}
	if _, err := s2.Write([]byte{0x05, 0x00}); err != nil {
		t.Fatal(err)
	}
	var got [10]byte
	if _, err := io.ReadFull(s2, got[:]); err != nil {
		t.Fatal(err)
	}
	if err := <-done; err != nil {
		t.Fatalf("normalizeAssociate IPv6 UDP failed: %v", err)
	}
	want := []byte{0x05, 0x03, 0x00, 0x01, 0, 0, 0, 0, 0, 0}
	if !bytes.Equal(got[:], want) {
		t.Fatalf("unexpected rewritten IPv6 UDP request: got %x want %x", got, want)
	}

	// Non-SOCKS5 greeting must be rejected.
	badC, badS := net.Pipe()
	upC, upS := net.Pipe()
	defer badC.Close()
	defer badS.Close()
	defer upC.Close()
	defer upS.Close()
	go func() {
		_, _ = badC.Write([]byte{0x04, 0x01})
		_ = badC.Close()
	}()
	if err := normalizeAssociate(badS, upC); err == nil {
		t.Fatal("expected non-SOCKS5 greeting error")
	}
}

func TestSocksAdapterEndToEndBidirectionalCopy(t *testing.T) {
	// Fake upstream SOCKS5 echo server on loopback TCP.
	upLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer upLn.Close()

	go func() {
		for {
			conn, err := upLn.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				var buf [16]byte
				if _, err := io.ReadFull(c, buf[:3]); err != nil {
					return
				}
				_, _ = c.Write([]byte{0x05, 0x00})
				if _, err := io.ReadFull(c, buf[:10]); err != nil {
					return
				}
				_, _ = c.Write([]byte{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0})
				_, _ = io.Copy(c, c)
			}(conn)
		}
	}()

	extLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	adapter := &socksAdapter{
		bridges: []socksBridge{{listener: extLn, upstream: upLn.Addr().String()}},
		conns:   make(map[net.Conn]struct{}),
	}
	adapter.start()
	defer adapter.close()

	conn, err := net.DialTimeout("tcp4", extLn.Addr().String(), 2*time.Second)
	if err != nil {
		t.Fatal(err)
	}
	defer conn.Close()

	if _, err := conn.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		t.Fatal(err)
	}
	var rep [2]byte
	if _, err := io.ReadFull(conn, rep[:]); err != nil {
		t.Fatal(err)
	}
	if _, err := conn.Write([]byte{0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, 0x00, 0x50}); err != nil {
		t.Fatal(err)
	}
	var bindRep [10]byte
	if _, err := io.ReadFull(conn, bindRep[:]); err != nil {
		t.Fatal(err)
	}

	payload := bytes.Repeat([]byte("locus-socks-adapter-payload-"), 4096) // ~112 KiB
	errCh := make(chan error, 1)
	go func() {
		_, err := conn.Write(payload)
		if tc, ok := conn.(*net.TCPConn); ok {
			_ = tc.CloseWrite()
		}
		errCh <- err
	}()
	echoed, err := io.ReadAll(conn)
	if err != nil {
		t.Fatalf("read echoed payload: %v", err)
	}
	if werr := <-errCh; werr != nil {
		t.Fatalf("write payload: %v", werr)
	}
	if !bytes.Equal(echoed, payload) {
		t.Fatalf("echo mismatch: got %d bytes want %d bytes", len(echoed), len(payload))
	}
}

func TestTuneLoopbackTCPHandlesNonTCPConn(t *testing.T) {
	c1, c2 := net.Pipe()
	defer c1.Close()
	defer c2.Close()
	// Must be a safe no-op for non-*net.TCPConn.
	tuneLoopbackTCP(c1)

	ln, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer ln.Close()
	accepted := make(chan net.Conn, 1)
	go func() {
		c, _ := ln.Accept()
		accepted <- c
	}()
	dialed, err := net.Dial("tcp4", ln.Addr().String())
	if err != nil {
		t.Fatal(err)
	}
	defer dialed.Close()
	srv := <-accepted
	if srv != nil {
		defer srv.Close()
		tuneLoopbackTCP(srv)
	}
	tuneLoopbackTCP(dialed)
}

type plainReader struct {
	data []byte
	pos  int
}

func (r *plainReader) Read(p []byte) (int, error) {
	if r.pos >= len(r.data) {
		return 0, io.EOF
	}
	n := copy(p, r.data[r.pos:])
	r.pos += n
	return n, nil
}

type plainWriter struct {
	buf []byte
}

func (w *plainWriter) Write(p []byte) (int, error) {
	w.buf = append(w.buf, p...)
	return len(p), nil
}

type readerFromRecorder struct {
	usedReaderFrom bool
	out            bytes.Buffer
}

func (w *readerFromRecorder) Write(p []byte) (int, error) {
	return w.out.Write(p)
}

func (w *readerFromRecorder) ReadFrom(r io.Reader) (int64, error) {
	w.usedReaderFrom = true
	return w.out.ReadFrom(r)
}

func TestCopyPooledFastPathSkipsPoolAndFallbackReusesPool(t *testing.T) {
	payload := bytes.Repeat([]byte("abcd1234"), 16384) // 128 KiB

	// 1. ReaderFrom fast path (e.g., *net.TCPConn) bypasses socksCopyBufPool entirely.
	rec := &readerFromRecorder{}
	n, err := copyPooled(rec, &plainReader{data: payload})
	if err != nil || n != int64(len(payload)) {
		t.Fatalf("fast-path copy failed: n=%d err=%v", n, err)
	}
	if !rec.usedReaderFrom {
		t.Fatal("expected ReaderFrom fast path to be invoked directly")
	}
	if !bytes.Equal(rec.out.Bytes(), payload) {
		t.Fatal("fast-path copied bytes mismatch")
	}

	// 2. Plain user-space Reader/Writer uses socksCopyBufPool with 0 heap allocs once warm.
	dst := &plainWriter{buf: make([]byte, 0, len(payload))}
	src := &plainReader{data: payload}
	if _, err := copyPooled(dst, src); err != nil {
		t.Fatalf("fallback warm-up failed: %v", err)
	}
	if !bytes.Equal(dst.buf, payload) {
		t.Fatal("fallback copied bytes mismatch")
	}

	allocs := testing.AllocsPerRun(50, func() {
		src.pos = 0
		dst.buf = dst.buf[:0]
		if _, err := copyPooled(dst, src); err != nil {
			t.Fatalf("fallback copy failed: %v", err)
		}
	})
	if allocs > 0 {
		t.Fatalf("expected 0 allocs/op on warm pooled fallback copy, got %.2f", allocs)
	}
}

type mockHandshakeConn struct {
	net.Conn
	r *bytes.Reader
	w *bytes.Buffer
}

func (m *mockHandshakeConn) Read(p []byte) (int, error)  { return m.r.Read(p) }
func (m *mockHandshakeConn) Write(p []byte) (int, error) { return m.w.Write(p) }

func BenchmarkNormalizeAssociate(b *testing.B) {
	clientInput := []byte{
		0x05, 0x01, 0x00,
		0x05, 0x03, 0x00, 0x01, 127, 0, 0, 1, 0xd4, 0x31,
	}
	upstreamInput := []byte{0x05, 0x00}

	var clientReader, upstreamReader bytes.Reader
	var clientOut, upstreamOut bytes.Buffer
	clientOut.Grow(64)
	upstreamOut.Grow(64)
	clientConn := &mockHandshakeConn{r: &clientReader, w: &clientOut}
	upstreamConn := &mockHandshakeConn{r: &upstreamReader, w: &upstreamOut}

	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		clientReader.Reset(clientInput)
		upstreamReader.Reset(upstreamInput)
		clientOut.Reset()
		upstreamOut.Reset()
		if err := normalizeAssociate(clientConn, upstreamConn); err != nil {
			b.Fatal(err)
		}
	}
}

func BenchmarkSocksAdapterThroughput(b *testing.B) {
	const chunkSize = 1 << 20 // 1 MiB per iteration
	payload := bytes.Repeat([]byte{0x5a}, chunkSize)

	upLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		b.Fatal(err)
	}
	defer upLn.Close()

	go func() {
		for {
			conn, err := upLn.Accept()
			if err != nil {
				return
			}
			go func(c net.Conn) {
				defer c.Close()
				tuneLoopbackTCP(c)
				var hdr [16]byte
				if _, err := io.ReadFull(c, hdr[:3]); err != nil {
					return
				}
				_, _ = c.Write([]byte{0x05, 0x00})
				if _, err := io.ReadFull(c, hdr[:10]); err != nil {
					return
				}
				_, _ = c.Write([]byte{0x05, 0x00, 0x00, 0x01, 127, 0, 0, 1, 0, 0})
				_, _ = copyPooled(c, c)
			}(conn)
		}
	}()

	extLn, err := net.Listen("tcp4", "127.0.0.1:0")
	if err != nil {
		b.Fatal(err)
	}
	adapter := &socksAdapter{
		bridges: []socksBridge{{listener: extLn, upstream: upLn.Addr().String()}},
		conns:   make(map[net.Conn]struct{}),
	}
	adapter.start()
	defer adapter.close()

	conn, err := net.Dial("tcp4", extLn.Addr().String())
	if err != nil {
		b.Fatal(err)
	}
	defer conn.Close()
	tuneLoopbackTCP(conn)

	if _, err := conn.Write([]byte{0x05, 0x01, 0x00}); err != nil {
		b.Fatal(err)
	}
	var rep [2]byte
	if _, err := io.ReadFull(conn, rep[:]); err != nil {
		b.Fatal(err)
	}
	if _, err := conn.Write([]byte{0x05, 0x01, 0x00, 0x01, 127, 0, 0, 1, 0, 80}); err != nil {
		b.Fatal(err)
	}
	var bindRep [10]byte
	if _, err := io.ReadFull(conn, bindRep[:]); err != nil {
		b.Fatal(err)
	}

	recvBuf := make([]byte, chunkSize)
	b.SetBytes(chunkSize * 2) // bidirectional (write + echo read)
	b.ReportAllocs()
	b.ResetTimer()
	for i := 0; i < b.N; i++ {
		errCh := make(chan error, 1)
		go func() {
			_, err := conn.Write(payload)
			errCh <- err
		}()
		if _, err := io.ReadFull(conn, recvBuf); err != nil {
			b.Fatal(err)
		}
		if err := <-errCh; err != nil {
			b.Fatal(err)
		}
	}
}
