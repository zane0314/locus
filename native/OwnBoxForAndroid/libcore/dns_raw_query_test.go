//go:build unix

package libcore

import (
	"context"
	"errors"
	"sync/atomic"
	"testing"
	"time"

	mDNS "github.com/miekg/dns"
	"github.com/sagernet/sing-box/option"
	"golang.org/x/sys/unix"
)

func TestExecuteAndroidRawDNSQueryRejectsZeroNetworkHandle(t *testing.T) {
	var sendCalls atomic.Int32
	ops := androidRawDNSOps{
		send: func(network uint64, msg []byte) (int, error) {
			sendCalls.Add(1)
			return 10, nil
		},
		poll:   func(fds []unix.PollFd, timeoutMs int) (int, error) { return 1, nil },
		result: func(fd int, resp []byte) (int, int) { return 0, 1 },
		cancel: func(fd int) {},
	}

	for _, handle := range []int64{0, -1} {
		_, err := executeAndroidRawDNSQuery(context.Background(), handle, []byte{1, 2, 3}, ops)
		if !errors.Is(err, errLocalDNSNoUnderlyingNetwork) {
			t.Fatalf("handle=%d: expected errLocalDNSNoUnderlyingNetwork, got %v", handle, err)
		}
	}
	if sendCalls.Load() != 0 {
		t.Fatalf("send must not be called for non-positive networkHandle, got %d calls", sendCalls.Load())
	}
}

func TestExecuteAndroidRawDNSQueryRetriesEINTRAndReturnsResponse(t *testing.T) {
	const fakeFd = 42
	wantResp := []byte{0xaa, 0xbb, 0xcc, 0xdd}
	var pollCalls int
	var cancelCalls int

	ops := androidRawDNSOps{
		send: func(network uint64, msg []byte) (int, error) {
			if network != 999 {
				t.Fatalf("unexpected network handle: %d", network)
			}
			return fakeFd, nil
		},
		poll: func(fds []unix.PollFd, timeoutMs int) (int, error) {
			pollCalls++
			if len(fds) != 1 || fds[0].Fd != fakeFd {
				t.Fatalf("unexpected poll fds: %+v", fds)
			}
			if timeoutMs <= 0 {
				t.Fatalf("unexpected non-positive timeoutMs: %d", timeoutMs)
			}
			if pollCalls <= 3 {
				return -1, unix.EINTR
			}
			fds[0].Revents = unix.POLLIN
			return 1, nil
		},
		result: func(fd int, resp []byte) (int, int) {
			if fd != fakeFd {
				t.Fatalf("unexpected fd in result: %d", fd)
			}
			return 0, copy(resp, wantResp)
		},
		cancel: func(fd int) {
			cancelCalls++
		},
	}

	got, err := executeAndroidRawDNSQuery(context.Background(), 999, []byte{1, 2, 3}, ops)
	if err != nil {
		t.Fatalf("expected success after EINTR retries, got %v", err)
	}
	if string(got) != string(wantResp) {
		t.Fatalf("response mismatch: got %x, want %x", got, wantResp)
	}
	if pollCalls != 4 {
		t.Fatalf("expected 4 poll attempts (3 EINTR + 1 ready), got %d", pollCalls)
	}
	if cancelCalls != 0 {
		t.Fatalf("cancel must not run after android_res_nresult, got %d calls", cancelCalls)
	}
}

func TestExecuteAndroidRawDNSQueryRespectsContextDeadlineAndCancelsFd(t *testing.T) {
	const fakeFd = 55
	var canceledFd atomic.Int32
	var cancelCount atomic.Int32

	ctx, cancelCtx := context.WithTimeout(context.Background(), 40*time.Millisecond)
	defer cancelCtx()

	ops := androidRawDNSOps{
		send: func(network uint64, msg []byte) (int, error) {
			return fakeFd, nil
		},
		poll: func(fds []unix.PollFd, timeoutMs int) (int, error) {
			time.Sleep(10 * time.Millisecond)
			return -1, unix.EINTR
		},
		result: func(fd int, resp []byte) (int, int) {
			t.Fatal("result must not be called on timeout")
			return 0, 0
		},
		cancel: func(fd int) {
			canceledFd.Store(int32(fd))
			cancelCount.Add(1)
		},
	}

	_, err := executeAndroidRawDNSQuery(ctx, 1001, []byte{1, 2}, ops)
	if !errors.Is(err, context.DeadlineExceeded) {
		t.Fatalf("expected DeadlineExceeded, got %v", err)
	}
	if cancelCount.Load() != 1 || canceledFd.Load() != fakeFd {
		t.Fatalf("expected exactly one cancel(%d), got count=%d fd=%d", fakeFd, cancelCount.Load(), canceledFd.Load())
	}
}

func TestExecuteAndroidRawDNSQueryRespectsContextCancellation(t *testing.T) {
	const fakeFd = 77
	var cancelCount atomic.Int32
	ctx, cancelCtx := context.WithCancel(context.Background())

	ops := androidRawDNSOps{
		send: func(network uint64, msg []byte) (int, error) {
			return fakeFd, nil
		},
		poll: func(fds []unix.PollFd, timeoutMs int) (int, error) {
			cancelCtx()
			return 0, nil
		},
		result: func(fd int, resp []byte) (int, int) {
			t.Fatal("result must not be called after context cancel")
			return 0, 0
		},
		cancel: func(fd int) {
			cancelCount.Add(1)
		},
	}

	_, err := executeAndroidRawDNSQuery(ctx, 1002, []byte{1, 2}, ops)
	if !errors.Is(err, context.Canceled) {
		t.Fatalf("expected context.Canceled, got %v", err)
	}
	if cancelCount.Load() != 1 {
		t.Fatalf("expected exactly 1 cancel call, got %d", cancelCount.Load())
	}
}

func TestExecuteAndroidRawDNSQueryCancelsOnPollError(t *testing.T) {
	const fakeFd = 88
	var cancelCount atomic.Int32

	ops := androidRawDNSOps{
		send: func(network uint64, msg []byte) (int, error) { return fakeFd, nil },
		poll: func(fds []unix.PollFd, timeoutMs int) (int, error) { return -1, unix.EBADF },
		result: func(fd int, resp []byte) (int, int) {
			t.Fatal("result must not be called on poll error")
			return 0, 0
		},
		cancel: func(fd int) { cancelCount.Add(1) },
	}

	_, err := executeAndroidRawDNSQuery(context.Background(), 1003, []byte{1, 2}, ops)
	if !errors.Is(err, unix.EBADF) {
		t.Fatalf("expected EBADF, got %v", err)
	}
	if cancelCount.Load() != 1 {
		t.Fatalf("expected 1 cancel call, got %d", cancelCount.Load())
	}
}

type stubLocalDNSTransport struct {
	handle int64
}

func (s *stubLocalDNSTransport) Raw() bool                                       { return true }
func (s *stubLocalDNSTransport) NetworkHandle() int64                            { return s.handle }
func (s *stubLocalDNSTransport) Lookup(*ExchangeContext, string, string) error   { return nil }
func (s *stubLocalDNSTransport) Exchange(*ExchangeContext, []byte) error         { return nil }

func TestPlatformLocalDNSTransportPassesContextAndRejectsZeroHandle(t *testing.T) {
	prevRaw := rawQueryFunc
	defer func() { rawQueryFunc = prevRaw }()

	var gotCtx context.Context
	rawQueryFunc = func(ctx context.Context, networkHandle int64, request []byte) ([]byte, error) {
		gotCtx = ctx
		return executeAndroidRawDNSQuery(ctx, networkHandle, request, androidRawDNSOps{
			send:   func(uint64, []byte) (int, error) { t.Fatal("send must not run"); return 0, nil },
			poll:   func([]unix.PollFd, int) (int, error) { return 0, nil },
			result: func(int, []byte) (int, int) { return 0, 0 },
			cancel: func(int) {},
		})
	}

	transport := newPlatformTransport(&stubLocalDNSTransport{handle: 0}, "dns-local", option.LocalDNSServerOptions{})
	req := new(mDNS.Msg)
	req.SetQuestion("orca.5541.cc.cd.", mDNS.TypeA)

	ctx, cancel := context.WithTimeout(context.Background(), time.Second)
	defer cancel()

	_, err := transport.Exchange(ctx, req)
	if !errors.Is(err, errLocalDNSNoUnderlyingNetwork) {
		t.Fatalf("expected errLocalDNSNoUnderlyingNetwork, got %v", err)
	}
	if gotCtx != ctx {
		t.Fatal("Exchange did not forward context to rawQueryFunc")
	}
}
