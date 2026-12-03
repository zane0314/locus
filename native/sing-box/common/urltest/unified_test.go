package urltest

import (
	"context"
	"net"
	"net/http"
	"net/http/httptest"
	"sync/atomic"
	"testing"
	"time"

	M "github.com/sagernet/sing/common/metadata"
)

type delayedTestDialer struct {
	dials atomic.Int32
}

func (d *delayedTestDialer) DialContext(ctx context.Context, network string, address M.Socksaddr) (net.Conn, error) {
	d.dials.Add(1)
	select {
	case <-time.After(120 * time.Millisecond):
	case <-ctx.Done():
		return nil, ctx.Err()
	}
	return (&net.Dialer{}).DialContext(ctx, network, address.String())
}

func (*delayedTestDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	panic("not used")
}

func TestUnifiedDelayActuallyReusesConnectionAndExcludesDial(t *testing.T) {
	for _, enabled := range []bool{false, true} {
		t.Run(map[bool]string{false: "cold", true: "unified"}[enabled], func(t *testing.T) {
			var requests atomic.Int32
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				requests.Add(1)
				time.Sleep(20 * time.Millisecond)
				w.WriteHeader(http.StatusNoContent)
			}))
			defer server.Close()
			dialer := new(delayedTestDialer)
			ctx, cancel := context.WithTimeout(WithUnifiedDelay(context.Background(), enabled), time.Second)
			defer cancel()
			delay, err := URLTest(ctx, server.URL, dialer)
			if err != nil {
				t.Fatal(err)
			}
			wantRequests := int32(1)
			if enabled {
				wantRequests = 4 // 1 warm-up + 3 reused median samples
				if delay >= 100 {
					t.Fatalf("unified delay includes the 120ms dial: %dms", delay)
				}
			} else if delay < 120 {
				t.Fatalf("cold delay omitted dial: %dms", delay)
			}
			if requests.Load() != wantRequests || dialer.dials.Load() != 1 {
				t.Fatalf("requests/dials = %d/%d, want %d/1", requests.Load(), dialer.dials.Load(), wantRequests)
			}
			t.Logf("unified=%t requests=%d connections=%d measured=%dms", enabled, requests.Load(), dialer.dials.Load(), delay)
		})
	}
}

func TestUnifiedDelayRejectsColdFallbackAndKeepsDeadline(t *testing.T) {
	t.Run("second_timeout", func(t *testing.T) {
		var requests atomic.Int32
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if requests.Add(1) == 1 {
				w.WriteHeader(http.StatusNoContent)
				return
			}
			<-r.Context().Done()
		}))
		defer server.Close()
		dialer := new(delayedTestDialer)
		ctx, cancel := context.WithTimeout(WithUnifiedDelay(context.Background(), true), 300*time.Millisecond)
		started := time.Now()
		delay, err := URLTest(ctx, server.URL, dialer)
		cancel()
		if err == nil || delay != 0 {
			t.Fatalf("unified mode must fail on 2nd timeout instead of falling back: got %dms err=%v", delay, err)
		}
		if elapsed := time.Since(started); elapsed > 400*time.Millisecond {
			t.Fatalf("deadline extended: %s", elapsed)
		}
	})

	t.Run("dropped_keepalive_redial", func(t *testing.T) {
		var requests atomic.Int32
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			if requests.Add(1) == 1 {
				// Advertise keep-alive but drop the TCP connection immediately afterwards
				// to simulate a proxy/NAT breaking idle keep-alive and forcing a cold redial.
				hj, ok := w.(http.Hijacker)
				if !ok {
					t.Fatal("hijacker unsupported")
				}
				conn, rw, err := hj.Hijack()
				if err != nil {
					t.Fatal(err)
				}
				_, _ = rw.WriteString("HTTP/1.1 204 No Content\r\nContent-Length: 0\r\nConnection: keep-alive\r\n\r\n")
				_ = rw.Flush()
				_ = conn.Close()
				return
			}
			w.WriteHeader(http.StatusNoContent)
		}))
		defer server.Close()
		dialer := new(delayedTestDialer)
		ctx, cancel := context.WithTimeout(WithUnifiedDelay(context.Background(), true), 600*time.Millisecond)
		delay, err := URLTest(ctx, server.URL, dialer)
		cancel()
		if err == nil || delay != 0 {
			t.Fatalf("dropped keep-alive redial must fail with ErrUnifiedConnectionNotReused, got %dms err=%v", delay, err)
		}
	})

	t.Run("explicit_connection_close", func(t *testing.T) {
		var requests atomic.Int32
		server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
			requests.Add(1)
			w.Header().Set("Connection", "close")
			w.WriteHeader(http.StatusNoContent)
		}))
		defer server.Close()
		dialer := new(delayedTestDialer)
		ctx, cancel := context.WithTimeout(WithUnifiedDelay(context.Background(), true), 600*time.Millisecond)
		delay, err := URLTest(ctx, server.URL, dialer)
		cancel()
		if err != nil || delay < 120 {
			t.Fatalf("explicit Connection: close endpoint must return 1st probe latency without failing: got %dms err=%v", delay, err)
		}
		if requests.Load() != 1 || dialer.dials.Load() != 1 {
			t.Fatalf("explicit Connection: close should skip wasteful 2nd dial: requests=%d dials=%d", requests.Load(), dialer.dials.Load())
		}
	})
}

type directTestDialer struct{}

func (*directTestDialer) DialContext(ctx context.Context, network string, address M.Socksaddr) (net.Conn, error) {
	return (&net.Dialer{}).DialContext(ctx, network, address.String())
}

func (*directTestDialer) ListenPacket(context.Context, M.Socksaddr) (net.PacketConn, error) {
	panic("not used")
}

func TestUnifiedDelayMedianAccuracyAndDispersion(t *testing.T) {
	for _, targetMs := range []int32{50, 150, 300} {
		t.Run(time.Duration(targetMs).String(), func(t *testing.T) {
			var seq atomic.Int32
			server := httptest.NewServer(http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
				n := seq.Add(1)
				sleep := time.Duration(targetMs) * time.Millisecond
				// Inject a single +120ms outlier spike on the 2nd request of each round (sample 1).
				if n%4 == 2 {
					sleep += 120 * time.Millisecond
				}
				time.Sleep(sleep)
				w.WriteHeader(http.StatusNoContent)
			}))
			defer server.Close()

			var results []int32
			dialer := new(directTestDialer)
			for round := 0; round < 5; round++ {
				ctx, cancel := context.WithTimeout(WithUnifiedDelay(context.Background(), true), 4*time.Second)
				delay, err := URLTest(ctx, server.URL, dialer)
				cancel()
				if err != nil {
					t.Fatalf("round %d failed: %v", round, err)
				}
				diff := int32(delay) - targetMs
				if diff < 0 {
					diff = -diff
				}
				if diff > 25 {
					t.Fatalf("target=%dms round=%d got %dms (diff=%dms > 25ms, spike not filtered)", targetMs, round, delay, diff)
				}
				results = append(results, int32(delay))
			}
			minVal, maxVal := results[0], results[0]
			for _, v := range results[1:] {
				if v < minVal {
					minVal = v
				}
				if v > maxVal {
					maxVal = v
				}
			}
			if spread := maxVal - minVal; spread > 25 {
				t.Fatalf("target=%dms dispersion too high: spread=%dms results=%v", targetMs, spread, results)
			}
			t.Logf("target=%dms results=%v spread=%dms", targetMs, results, maxVal-minVal)
		})
	}
}
