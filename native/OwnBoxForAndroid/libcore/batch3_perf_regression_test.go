package libcore

import (
	"context"
	"io"
	"net"
	"net/netip"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/dns/transport/fakeip"
	"github.com/sagernet/sing-box/experimental/cachefile"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
	"github.com/sagernet/sing-box/route"
	"github.com/sagernet/sing/common/logger"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

type panicOnFormatStringer struct {
	calls atomic.Int32
}

func (p *panicOnFormatStringer) String() string {
	p.calls.Add(1)
	return "expensive-format"
}

type levelAwareTestWriter struct {
	level    sblog.Level
	received atomic.Int32
}

func (w *levelAwareTestWriter) LogLevel() sblog.Level                  { return w.level }
func (w *levelAwareTestWriter) WriteMessage(sblog.Level, string)       { w.received.Add(1) }

func TestObservableLoggerShortCircuitsFilteredLevelBeforeFormatting(t *testing.T) {
	writer := &levelAwareTestWriter{level: sblog.LevelWarn}
	factory := sblog.NewDefaultFactory(context.Background(), sblog.Formatter{}, io.Discard, "", writer, false)
	factory.SetLevel(sblog.LevelWarn)
	if err := factory.Start(); err != nil {
		t.Fatal(err)
	}
	defer factory.Close()

	l := factory.NewLogger("test")
	arg := &panicOnFormatStringer{}
	l.Trace(arg)
	l.Debug(arg)
	l.Info(arg)
	if arg.calls.Load() != 0 {
		t.Fatalf("filtered levels formatted args %d times, want 0", arg.calls.Load())
	}
	if writer.received.Load() != 0 {
		t.Fatalf("filtered levels reached writer %d times, want 0", writer.received.Load())
	}

	l.Warn(arg)
	if arg.calls.Load() != 1 || writer.received.Load() != 1 {
		t.Fatalf("warn log expected 1 format + 1 write, got format=%d write=%d", arg.calls.Load(), writer.received.Load())
	}
}

func TestBufferedFileLogWriterFlushesAndTruncatesAtMaxSize(t *testing.T) {
	logPath := filepath.Join(t.TempDir(), "test.log")
	f, err := os.OpenFile(logPath, os.O_CREATE|os.O_APPEND|os.O_WRONLY|os.O_TRUNC, 0o644)
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()

	w := &fileLogWriter{
		file:    f,
		path:    logPath,
		maxSize: 64,
	}
	if _, err := w.Write([]byte("hello-buffered-log\n")); err != nil {
		t.Fatal(err)
	}
	w.Flush()
	data, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatal(err)
	}
	if string(data) != "hello-buffered-log\n" {
		t.Fatalf("unexpected log content after Flush: %q", string(data))
	}

	// Exceed maxSize -> truncates and keeps new entry.
	bigLine := strings.Repeat("x", 50) + "\n"
	if _, err := w.Write([]byte(bigLine)); err != nil {
		t.Fatal(err)
	}
	w.Flush()
	data2, err := os.ReadFile(logPath)
	if err != nil {
		t.Fatal(err)
	}
	if string(data2) != bigLine {
		t.Fatalf("expected truncation to keep only latest line, got len=%d content=%q", len(data2), string(data2))
	}
}

func TestFakeIPConcurrentCreateAndAsyncBatchFlushAndReset(t *testing.T) {
	path := filepath.Join(t.TempDir(), "fakeip.db")
	ctx := service.ContextWithDefaultRegistry(context.Background())
	cf := cachefile.New(ctx, logger.NOP(), option.CacheFileOptions{Path: path, StoreFakeIP: true})
	scope := adapter.NewScope(ctx, sblog.NewNOPFactory().Logger())
	defer scope.Close()
	if err := cf.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatal(err)
	}
	service.MustRegister[adapter.CacheFile](ctx, cf)

	store, err := fakeip.NewStore(ctx, logger.NOP(), netip.MustParsePrefix("198.18.0.0/16"), netip.MustParsePrefix("fc00::/18"))
	if err != nil {
		t.Fatal(err)
	}
	if err := store.Start(); err != nil {
		t.Fatal(err)
	}

	// Concurrent Store.Create runs disk persistence outside addressAccess and must produce unique addresses.
	const count = 24
	addrs := make([]netip.Addr, count)
	var wg sync.WaitGroup
	for i := 0; i < count; i++ {
		wg.Add(1)
		go func(idx int) {
			defer wg.Done()
			domain := "host-" + string(rune('a'+idx)) + ".example"
			addr, createErr := store.Create(domain, false)
			if createErr != nil {
				t.Errorf("Create(%s) failed: %v", domain, createErr)
				return
			}
			addrs[idx] = addr
		}(i)
	}
	wg.Wait()

	seen := make(map[netip.Addr]bool, count)
	for i, addr := range addrs {
		if !addr.IsValid() {
			t.Fatalf("invalid address for index %d", i)
		}
		if seen[addr] {
			t.Fatalf("duplicate FakeIP address allocated concurrently: %v", addr)
		}
		seen[addr] = true
		domain := "host-" + string(rune('a'+i)) + ".example"
		if got, ok := store.Lookup(addr); !ok || got != domain {
			t.Fatalf("Lookup(%v) = %q, %v; want %q", addr, got, ok, domain)
		}
	}

	// Exercise FakeIPStoreAsync batching + FlushFakeIP + FakeIPReset consistency.
	asyncAddr := netip.MustParseAddr("198.18.200.1")
	cf.FakeIPStoreAsync(asyncAddr, "async.example", logger.NOP())
	if err := cf.FlushFakeIP(); err != nil {
		t.Fatal(err)
	}
	if got, ok := cf.FakeIPLoad(asyncAddr); !ok || got != "async.example" {
		t.Fatalf("FakeIPLoad after FlushFakeIP = %q, %v", got, ok)
	}
	if err := store.Reset(); err != nil {
		t.Fatal(err)
	}
	if _, ok := cf.FakeIPLoad(asyncAddr); ok {
		t.Fatal("FakeIPReset did not clear persisted mapping")
	}
	if err := store.Close(); err != nil {
		t.Fatal(err)
	}
}

func TestFakeIPConcurrentSameDomainConsistencyAcrossMemoryAndCacheStorage(t *testing.T) {
	runCase := func(t *testing.T, withCache bool) {
		ctx := service.ContextWithDefaultRegistry(context.Background())
		var scope *adapter.Scope
		if withCache {
			dbPath := filepath.Join(t.TempDir(), "same-domain.db")
			cf := cachefile.New(ctx, logger.NOP(), option.CacheFileOptions{Path: dbPath, StoreFakeIP: true})
			scope = adapter.NewScope(ctx, sblog.NewNOPFactory().Logger())
			if err := cf.Start(adapter.StartStateInitialize, scope); err != nil {
				t.Fatal(err)
			}
			defer scope.Close()
			service.MustRegister[adapter.CacheFile](ctx, cf)
		}
		store, err := fakeip.NewStore(ctx, logger.NOP(), netip.MustParsePrefix("198.18.0.0/16"), netip.MustParsePrefix("fd00::/64"))
		if err != nil {
			t.Fatal(err)
		}
		if err := store.Start(); err != nil {
			t.Fatal(err)
		}
		defer store.Close()

		for _, isIPv6 := range []bool{false, true} {
			const workers = 32
			start := make(chan struct{})
			addrs := make([]netip.Addr, workers)
			var wg sync.WaitGroup
			for i := 0; i < workers; i++ {
				wg.Add(1)
				go func(idx int) {
					defer wg.Done()
					<-start
					addr, createErr := store.Create("same-domain.example", isIPv6)
					if createErr != nil {
						t.Errorf("Create(v6=%v) failed: %v", isIPv6, createErr)
						return
					}
					addrs[idx] = addr
				}(i)
			}
			close(start)
			wg.Wait()

			want := addrs[0]
			if !want.IsValid() {
				t.Fatalf("invalid allocated address for v6=%v", isIPv6)
			}
			for i, got := range addrs {
				if got != want {
					t.Fatalf("withCache=%v v6=%v worker[%d] got %v, want %v (duplicate allocation for same domain)", withCache, isIPv6, i, got, want)
				}
			}
			if gotDomain, ok := store.Lookup(want); !ok || gotDomain != "same-domain.example" {
				t.Fatalf("Lookup(%v) = %q, %v; want same-domain.example", want, gotDomain, ok)
			}
		}
	}

	t.Run("MemoryStorage", func(t *testing.T) { runCase(t, false) })
	t.Run("CacheFile", func(t *testing.T) { runCase(t, true) })
}

type concurrencyMeasuringOutbound struct {
	countingProbeOutbound
	current   *atomic.Int32
	peak      *atomic.Int32
	holdDelay time.Duration
}

func (o *concurrencyMeasuringOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	cur := o.current.Add(1)
	for {
		old := o.peak.Load()
		if cur <= old || o.peak.CompareAndSwap(old, cur) {
			break
		}
	}
	defer o.current.Add(-1)
	select {
	case <-time.After(o.holdDelay):
		return nil, context.DeadlineExceeded
	case <-ctx.Done():
		return nil, ctx.Err()
	}
}

func TestURLTestGroupHonorsConfiguredTimeoutAndConcurrency(t *testing.T) {
	ctx := pause.WithDefaultManager(service.ContextWithDefaultRegistry(context.Background()))
	history := urltest.NewHistoryStorage()
	ctx = service.ContextWithPtr(ctx, history)

	var current, peak atomic.Int32
	var outs []adapter.Outbound
	for i := 0; i < 6; i++ {
		o := &concurrencyMeasuringOutbound{
			countingProbeOutbound: *newCountingProbeOutbound("n-"+string(rune('0'+i)), nil),
			current:               &current,
			peak:                  &peak,
			holdDelay:             80 * time.Millisecond,
		}
		outs = append(outs, o)
	}

	grp, err := group.NewURLTestGroup(ctx, nil, sblog.NewNOPFactory().Logger(), outs, "http://127.0.0.1:1/generate_204", time.Minute, 50, 2*time.Minute, false)
	if err != nil {
		t.Fatal(err)
	}
	defer grp.Close()
	grp.SetProbeOptions(40*time.Millisecond, 2)

	start := time.Now()
	grp.CheckOutbounds(ctx, true)
	elapsed := time.Since(start)
	if peak.Load() > 2 {
		t.Fatalf("URLTest exceeded configured concurrency=2, observed peak=%d", peak.Load())
	}
	if elapsed > 2*time.Second {
		t.Fatalf("URLTest did not honor short probeTimeout=40ms, took %v", elapsed)
	}
}

type countingInterfacesPlatform struct {
	fixtureNetworkPlatform
	getIfacesCalls atomic.Int32
}

func (p *countingInterfacesPlatform) GetInterfaces() (NetworkInterfaceIterator, error) {
	p.getIfacesCalls.Add(1)
	return p.fixtureNetworkPlatform.GetInterfaces()
}

func TestInterfaceMonitorSkipsDuplicateLostAndInvalidUpdates(t *testing.T) {
	defer SetNetworkPlatformInterface(nil)
	p := &countingInterfacesPlatform{
		fixtureNetworkPlatform: fixtureNetworkPlatform{
			networkType: InterfaceTypeWIFI,
			address:     "192.0.2.10/24",
		},
	}
	SetNetworkPlatformInterface(p)
	ctx := pause.WithDefaultManager(service.ContextWithDefaultRegistry(context.Background()))
	w := &boxPlatformInterfaceWrapper{}
	service.MustRegister[adapter.PlatformInterface](ctx, w)
	nm, err := route.NewNetworkManager(ctx, logger.NOP(), option.RouteOptions{}, option.DNSOptions{})
	if err != nil {
		t.Fatal(err)
	}
	if err := w.Initialize(nm); err != nil {
		t.Fatal(err)
	}
	scope := adapter.NewScope(ctx, sblog.NewNOPFactory().Logger())
	defer scope.Close()
	if err := nm.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatal(err)
	}

	beforeLost := p.getIfacesCalls.Load()
	p.emit("", -1)
	p.emit("", -1)
	p.emit("", -1)
	p.emit("", 0)
	if got := p.getIfacesCalls.Load(); got != beforeLost {
		t.Fatalf("lost/invalid updates should not trigger UpdateInterfaces: before=%d after=%d", beforeLost, got)
	}
}
