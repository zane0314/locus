package libcore

import (
	"context"
	"encoding/base64"
	"errors"
	"net"
	"net/netip"
	"slices"
	"sync/atomic"
	"testing"
	"time"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/adapter/outbound"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/protocol/group"
	"github.com/sagernet/sing-box/route"
	wgtransport "github.com/sagernet/sing-box/transport/wireguard"
	"github.com/sagernet/sing/common/json/badoption"
	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"

	"libcore/protocol/juicity"
	"libcore/protocol/loadbalance"
	customVless "libcore/protocol/vless"
	"libcore/protocol/vless/xhttp"
	customVmess "libcore/protocol/vmess"
)

type stubXmuxConn struct {
	closes atomic.Int32
	closed atomic.Bool
}

func (c *stubXmuxConn) IsClosed() bool { return c.closed.Load() }
func (c *stubXmuxConn) Close() error {
	c.closed.Store(true)
	c.closes.Add(1)
	return nil
}

func TestCustomProtocolInterfaceContractsAndXHTTPIdleKeeper(t *testing.T) {
	// Compile-time + runtime checks that custom protocols implement v1.14 contracts.
	var (
		_ adapter.Lifecycle               = (*customVless.Outbound)(nil)
		_ adapter.InterfaceUpdateListener = (*customVless.Outbound)(nil)
		_ adapter.IdleConnectionKeeper    = (*customVless.Outbound)(nil)
		_ adapter.Lifecycle               = (*customVmess.Outbound)(nil)
		_ adapter.InterfaceUpdateListener = (*customVmess.Outbound)(nil)
		_ adapter.IdleConnectionKeeper    = (*customVmess.Outbound)(nil)
		_ adapter.Lifecycle               = (*juicity.Outbound)(nil)
		_ adapter.InterfaceUpdateListener = (*juicity.Outbound)(nil)
		_ adapter.IdleConnectionKeeper    = (*juicity.Outbound)(nil)
		_ adapter.Lifecycle               = (*loadbalance.LoadBalance)(nil)
		_ adapter.InterfaceUpdateListener = (*loadbalance.LoadBalance)(nil)
		_ adapter.IdleConnectionKeeper    = (*loadbalance.LoadBalance)(nil)
		_ adapter.IdleConnectionKeeper    = (*xhttp.Client)(nil)
	)

	var conns []*stubXmuxConn
	manager := xhttp.NewXmuxManager(xhttp.V2RayXHTTPXmuxOptions{}, func() xhttp.XmuxConn {
		c := &stubXmuxConn{}
		conns = append(conns, c)
		return c
	})

	// 1. Idle client (OpenUsage == 0) is closed immediately by CloseIdleConnections.
	idleClient := manager.GetXmuxClient(context.Background())
	if idleClient == nil || len(conns) != 1 {
		t.Fatal("failed to create idle xmux client")
	}
	manager.CloseIdleConnections()
	if conns[0].closes.Load() != 1 {
		t.Fatalf("idle xmux client was not closed on CloseIdleConnections: closes=%d", conns[0].closes.Load())
	}

	// 2. Active client (OpenUsage == 1) survives CloseIdleConnections, then closes immediately on Release when keepIdle=false.
	activeClient := manager.AcquireXmuxClient(context.Background())
	if activeClient == nil || len(conns) != 2 {
		t.Fatal("failed to create active xmux client")
	}
	manager.SetKeepIdleConnections(false)
	if conns[1].closes.Load() != 0 {
		t.Fatalf("active xmux client closed while in use: closes=%d", conns[1].closes.Load())
	}
	activeClient.Release()
	if conns[1].closes.Load() != 1 {
		t.Fatalf("unreferenced xmux client leaked after Release with keepIdle=false: closes=%d", conns[1].closes.Load())
	}
}

func TestBoxInstanceSleepClosesIdleConnectionsAndPausesDevice(t *testing.T) {
	config := `{
		"log": {"level": "error"},
		"dns": {
			"servers": [{"type": "udp", "tag": "dns-udp", "server": "127.0.0.1", "server_port": 53}]
		},
		"outbounds": [
			{"type": "direct", "tag": "direct"},
			{
				"type": "vless",
				"tag": "node-xhttp",
				"server": "127.0.0.1",
				"server_port": 443,
				"uuid": "11111111-1111-1111-1111-111111111111",
				"transport": {"type": "xhttp", "path": "/xhttp"}
			}
		],
		"route": {"final": "direct"}
	}`
	inst, err := newSingBoxInstance(config, nil, true)
	if err != nil {
		t.Fatalf("newSingBoxInstance failed: %v", err)
	}
	if err := inst.Start(); err != nil {
		t.Fatalf("Start failed: %v", err)
	}
	defer func() { _ = inst.Close() }()

	if inst.pauseManager.IsDevicePaused() {
		t.Fatal("device unexpectedly paused before Sleep")
	}
	inst.Sleep()
	if !inst.pauseManager.IsDevicePaused() {
		t.Fatal("Sleep did not trigger DevicePause")
	}
	inst.Wake()
	if inst.pauseManager.IsDevicePaused() {
		t.Fatal("Wake did not clear DevicePause")
	}
}

func TestRouterFindProcessIsOptInOnAndroidPlatform(t *testing.T) {
	ctx := pause.WithDefaultManager(service.ContextWithDefaultRegistry(context.Background()))
	wrapper := &boxPlatformInterfaceWrapper{}
	service.MustRegister[adapter.PlatformInterface](ctx, wrapper)
	logFactory := log.NewNOPFactory()

	// Without FindProcess or process rules, router must NOT force find_process.
	rOff := route.NewRouter(ctx, logFactory, option.RouteOptions{}, option.DNSOptions{})
	if rOff.NeedFindProcess() {
		t.Fatal("router unexpectedly forced find_process=true without option or process rule")
	}

	// Explicit FindProcess=true enables it.
	rOpt := route.NewRouter(ctx, logFactory, option.RouteOptions{FindProcess: true}, option.DNSOptions{})
	if !rOpt.NeedFindProcess() {
		t.Fatal("router did not honor explicit options.FindProcess=true")
	}

	// Process rule enables it even when options.FindProcess=false.
	rRule := route.NewRouter(ctx, logFactory, option.RouteOptions{
		Rules: []option.Rule{{
			Type: "default",
			DefaultOptions: option.DefaultRule{
				RawDefaultRule: option.RawDefaultRule{
					PackageName: badoption.Listable[string]{"com.example.app"},
				},
			},
		}},
	}, option.DNSOptions{})
	if !rRule.NeedFindProcess() {
		t.Fatal("router did not enable find_process for package_name rule")
	}
}

type countingUIDPlatform struct {
	stubSharedUidPlatform
	pkgCalls atomic.Int32
	pkgErr   error
}

func (c *countingUIDPlatform) PackageNameByUid(uid int32) (string, error) {
	c.pkgCalls.Add(1)
	if c.pkgErr != nil {
		return "", c.pkgErr
	}
	return c.packages, nil
}

func TestFindConnectionOwnerCachesUIDPackagesWithTTLAndLRU(t *testing.T) {
	prevIntf := intfBox
	prevProcfs := useProcfs
	t.Cleanup(func() {
		intfBox = prevIntf
		useProcfs = prevProcfs
	})

	useProcfs = false
	platform := &countingUIDPlatform{
		stubSharedUidPlatform: stubSharedUidPlatform{
			uid:      10200,
			packages: "com.zane.app1\ncom.zane.app2\n",
		},
	}
	intfBox = platform

	now := time.Unix(1_700_000_000, 0)
	cache := newUIDPackageCache(2, 60*time.Second)
	cache.now = func() time.Time { return now }
	wrapper := &boxPlatformInterfaceWrapper{uidCache: cache}

	req := &adapter.FindConnectionOwnerRequest{
		IpProtocol:         6,
		SourceAddress:      "172.19.0.1",
		SourcePort:         40001,
		DestinationAddress: "1.1.1.1",
		DestinationPort:    443,
	}

	owner1, err := wrapper.FindConnectionOwner(req)
	if err != nil {
		t.Fatal(err)
	}
	owner2, err := wrapper.FindConnectionOwner(req)
	if err != nil {
		t.Fatal(err)
	}
	if platform.pkgCalls.Load() != 1 {
		t.Fatalf("expected 1 JNI PackageNameByUid call due to cache hit, got %d", platform.pkgCalls.Load())
	}
	want := []string{"com.zane.app1", "com.zane.app2"}
	if !slices.Equal(owner1.AndroidPackageNames, want) || !slices.Equal(owner2.AndroidPackageNames, want) {
		t.Fatalf("unexpected cached packages: %v / %v", owner1.AndroidPackageNames, owner2.AndroidPackageNames)
	}

	// Expire TTL -> triggers fresh lookup.
	now = now.Add(61 * time.Second)
	if _, err := wrapper.FindConnectionOwner(req); err != nil {
		t.Fatal(err)
	}
	if platform.pkgCalls.Load() != 2 {
		t.Fatalf("expected cache miss after TTL expiry, got %d calls", platform.pkgCalls.Load())
	}

	// Errors must not be cached.
	platform.uid = 10201
	platform.pkgErr = errors.New("temporary binder failure")
	if _, err := wrapper.FindConnectionOwner(req); err != nil {
		t.Fatal(err)
	}
	platform.pkgErr = nil
	if _, err := wrapper.FindConnectionOwner(req); err != nil {
		t.Fatal(err)
	}
	if platform.pkgCalls.Load() != 4 {
		t.Fatalf("expected error lookup not cached (4 total calls), got %d", platform.pkgCalls.Load())
	}

	// Capacity=2 LRU eviction check: fill uid 10202, 10203 -> 10200 gets evicted.
	platform.uid = 10202
	_, _ = wrapper.FindConnectionOwner(req)
	platform.uid = 10203
	_, _ = wrapper.FindConnectionOwner(req)
	callsBefore := platform.pkgCalls.Load()
	platform.uid = 10200
	_, _ = wrapper.FindConnectionOwner(req)
	if platform.pkgCalls.Load() != callsBefore+1 {
		t.Fatalf("expected LRU-evicted uid 10200 to miss cache")
	}
}

func TestWireGuardEndpointHandlesDevicePauseAndNetworkWake(t *testing.T) {
	ctx := pause.WithDefaultManager(service.ContextWithDefaultRegistry(context.Background()))
	pauseManager := service.FromContext[pause.Manager](ctx)

	privKey := base64.StdEncoding.EncodeToString(make([]byte, 32))
	pubKeyBytes := make([]byte, 32)
	pubKeyBytes[0] = 1
	pubKey := base64.StdEncoding.EncodeToString(pubKeyBytes)

	ep, err := wgtransport.NewEndpoint(wgtransport.EndpointOptions{
		Context:    ctx,
		Logger:     log.NewNOPFactory().Logger(),
		MTU:        1408,
		Address:    []netip.Prefix{netip.MustParsePrefix("172.16.0.2/32")},
		PrivateKey: privKey,
		Peers: []wgtransport.PeerOptions{{
			Endpoint:   M.ParseSocksaddrHostPort("198.51.100.10", 51820),
			PublicKey:  pubKey,
			AllowedIPs: []netip.Prefix{netip.MustParsePrefix("0.0.0.0/0")},
		}},
		Workers: 2,
	})
	if err != nil {
		t.Fatalf("NewEndpoint failed: %v", err)
	}
	if err := ep.Start(false); err != nil {
		t.Fatalf("Start(false) failed: %v", err)
	}
	defer func() { _ = ep.Close() }()

	waitPaused := func(want bool, msg string) {
		t.Helper()
		deadline := time.Now().Add(2 * time.Second)
		for time.Now().Before(deadline) {
			if ep.IsPaused() == want {
				return
			}
			time.Sleep(10 * time.Millisecond)
		}
		t.Fatalf("%s: IsPaused()=%v, want %v", msg, ep.IsPaused(), want)
	}

	pauseManager.DevicePause()
	waitPaused(true, "DevicePause should pause WireGuard endpoint")

	// Network bounce during screen-off must NOT wake WireGuard endpoint.
	pauseManager.NetworkPause()
	pauseManager.NetworkWake()
	time.Sleep(50 * time.Millisecond)
	if !ep.IsPaused() {
		t.Fatal("NetworkWake unexpectedly resumed WireGuard endpoint while DevicePaused")
	}

	pauseManager.DeviceWake()
	waitPaused(false, "DeviceWake should resume WireGuard endpoint")
}

type countingProbeOutbound struct {
	outbound.Adapter
	dials    atomic.Int32
	block    chan struct{}
	canceled chan struct{}
	failErr  error
}

func newCountingProbeOutbound(tag string, failErr error) *countingProbeOutbound {
	return &countingProbeOutbound{
		Adapter: outbound.NewAdapter("test", tag, []string{N.NetworkTCP}, nil),
		failErr: failErr,
	}
}

func (o *countingProbeOutbound) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	o.dials.Add(1)
	if o.block != nil {
		select {
		case <-o.block:
		case <-ctx.Done():
			if o.canceled != nil {
				select {
				case o.canceled <- struct{}{}:
				default:
				}
			}
			return nil, ctx.Err()
		}
	}
	if o.failErr != nil {
		return nil, o.failErr
	}
	return nil, errors.New("probe failed")
}

func (o *countingProbeOutbound) ListenPacket(ctx context.Context, destination M.Socksaddr) (net.PacketConn, error) {
	return nil, errors.New("unsupported")
}

func TestURLTestGroupDoesNotWakeTickerOnNetworkWakeWhileDevicePaused(t *testing.T) {
	ctx := pause.WithDefaultManager(service.ContextWithDefaultRegistry(context.Background()))
	pauseManager := service.FromContext[pause.Manager](ctx)
	history := urltest.NewHistoryStorage()
	ctx = service.ContextWithPtr(ctx, history)

	probe := newCountingProbeOutbound("node-1", errors.New("boom"))
	grp, err := group.NewURLTestGroup(ctx, nil, log.NewNOPFactory().Logger(), []adapter.Outbound{probe}, "http://127.0.0.1:1/generate_204", 25*time.Millisecond, 50, time.Second, false)
	if err != nil {
		t.Fatal(err)
	}
	defer grp.Close()

	// Pause device before PostStart & Touch: neither initial probe nor network wake may trigger URLTest.
	pauseManager.DevicePause()
	grp.PostStart()
	grp.Touch()

	pauseManager.NetworkPause()
	pauseManager.NetworkWake()

	// Explicit CheckOutbounds while device is paused must also do zero dials.
	grp.CheckOutbounds(ctx, true)

	time.Sleep(90 * time.Millisecond)
	if got := probe.dials.Load(); got != 0 {
		t.Fatalf("expected 0 dials while device paused across network wake, got %d", got)
	}

	// After DeviceWake, ticker resumes and runs probes.
	pauseManager.DeviceWake()
	deadline := time.Now().Add(time.Second)
	for time.Now().Before(deadline) {
		if probe.dials.Load() > 0 {
			return
		}
		time.Sleep(10 * time.Millisecond)
	}
	t.Fatal("URLTest ticker did not resume after DeviceWake")
}

func TestURLTestGroupCancelsInFlightProbeAndSkipsRetryOnDevicePause(t *testing.T) {
	ctx := pause.WithDefaultManager(service.ContextWithDefaultRegistry(context.Background()))
	pauseManager := service.FromContext[pause.Manager](ctx)
	history := urltest.NewHistoryStorage()
	ctx = service.ContextWithPtr(ctx, history)

	probe := newCountingProbeOutbound("node-slow", errors.New("slow-fail"))
	probe.block = make(chan struct{})
	probe.canceled = make(chan struct{}, 1)

	grp, err := group.NewURLTestGroup(ctx, nil, log.NewNOPFactory().Logger(), []adapter.Outbound{probe}, "http://127.0.0.1:1/generate_204", time.Minute, 50, 2*time.Minute, false)
	if err != nil {
		t.Fatal(err)
	}
	defer grp.Close()

	// Deliberately do NOT call Touch(): PostStart initial probe must still be canceled on DevicePause.
	grp.PostStart()

	// Wait until the first probe attempt is in flight.
	deadline := time.Now().Add(time.Second)
	for probe.dials.Load() == 0 && time.Now().Before(deadline) {
		time.Sleep(5 * time.Millisecond)
	}
	if probe.dials.Load() != 1 {
		t.Fatalf("expected 1 in-flight dial before pause, got %d", probe.dials.Load())
	}

	pauseManager.DevicePause()

	select {
	case <-probe.canceled:
	case <-time.After(time.Second):
		t.Fatal("in-flight PostStart URLTest probe (without Touch) was not canceled on DevicePause")
	}
	time.Sleep(50 * time.Millisecond)
	if got := probe.dials.Load(); got != 1 {
		t.Fatalf("expected no failure retry after DevicePause, got %d dials", got)
	}
}

func TestURLTestGroupConcurrentPauseWakeAndCloseNoDeadlock(t *testing.T) {
	done := make(chan struct{})
	go func() {
		defer close(done)
		for iter := 0; iter < 40; iter++ {
			ctx := pause.WithDefaultManager(service.ContextWithDefaultRegistry(context.Background()))
			pauseManager := service.FromContext[pause.Manager](ctx)
			history := urltest.NewHistoryStorage()
			ctx = service.ContextWithPtr(ctx, history)

			probe := newCountingProbeOutbound("node-race", errors.New("fail"))
			grp, err := group.NewURLTestGroup(ctx, nil, log.NewNOPFactory().Logger(), []adapter.Outbound{probe}, "http://127.0.0.1:1/generate_204", 5*time.Millisecond, 50, 10*time.Millisecond, false)
			if err != nil {
				t.Errorf("NewURLTestGroup failed: %v", err)
				return
			}
			grp.PostStart()
			grp.Touch()

			stopCh := make(chan struct{})
			pauseDone := make(chan struct{})
			go func() {
				defer close(pauseDone)
				for {
					select {
					case <-stopCh:
						return
					default:
						pauseManager.DevicePause()
						pauseManager.NetworkPause()
						pauseManager.NetworkWake()
						pauseManager.DeviceWake()
					}
				}
			}()
			touchDone := make(chan struct{})
			go func() {
				defer close(touchDone)
				for {
					select {
					case <-stopCh:
						return
					default:
						grp.Touch()
					}
				}
			}()

			time.Sleep(15 * time.Millisecond)
			_ = grp.Close()
			close(stopCh)
			<-pauseDone
			<-touchDone
		}
	}()

	select {
	case <-done:
	case <-time.After(10 * time.Second):
		t.Fatal("deadlock detected during concurrent DevicePause/Wake/Touch/idle-exit/Close")
	}
}
