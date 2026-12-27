package libcore

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"os"
	"syscall"
	"testing"

	"golang.org/x/sys/unix"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	"github.com/sagernet/sing-box/route"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/logger"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

type stubBoxPlatform struct {
	tunFd int
	err   error
}

func (s *stubBoxPlatform) AutoDetectInterfaceControl(fd int32) error { return nil }
func (s *stubBoxPlatform) OpenTun(string, string) (int, error)       { return s.tunFd, s.err }
func (s *stubBoxPlatform) UseProcFS() bool                           { return false }
func (s *stubBoxPlatform) FindConnectionOwner(int32, string, int32, string, int32) (int32, error) {
	return -1, nil
}
func (s *stubBoxPlatform) PackageNameByUid(int32) (string, error) { return "", nil }
func (s *stubBoxPlatform) UIDByPackageName(string) (int32, error) { return -1, nil }
func (s *stubBoxPlatform) WIFIState() string                      { return "," }

type stubMultiInterfacesPlatform struct {
	items []*NetworkInterface
}

func (p *stubMultiInterfacesPlatform) StartDefaultInterfaceMonitor(InterfaceUpdateListener) (int64, error) {
	return 1, nil
}
func (p *stubMultiInterfacesPlatform) CloseDefaultInterfaceMonitor(int64) error { return nil }
func (p *stubMultiInterfacesPlatform) GetInterfaces() (NetworkInterfaceIterator, error) {
	return &fixtureInterfaces{values: p.items}, nil
}

func TestOpenInterfaceRegistersMyTunNameAndHandlesQueryFailure(t *testing.T) {
	r, wPipe, err := os.Pipe()
	if err != nil {
		t.Fatal(err)
	}
	defer r.Close()
	defer wPipe.Close()

	prevIntfBox := intfBox
	prevGetTunName := getTunnelNameFunc
	prevNewTun := newTunFunc
	defer func() {
		intfBox = prevIntfBox
		getTunnelNameFunc = prevGetTunName
		newTunFunc = prevNewTun
	}()

	intfBox = &stubBoxPlatform{tunFd: int(r.Fd())}
	var duplicatedFd int
	newTunFunc = func(options tun.Options) (tun.Tun, error) {
		duplicatedFd = options.FileDescriptor
		return nil, nil
	}

	wrapper := &boxPlatformInterfaceWrapper{}
	monitor := newInterfaceMonitor(wrapper, logger.NOP())

	// Query failure must fail before Dup and without registering an interface.
	getTunnelNameFunc = func(fd int32) (string, error) {
		return "", errors.New("ioctl TUNGETIFF failed")
	}
	optsFail := &tun.Options{
		Name:             "stale-name",
		InterfaceMonitor: monitor,
	}
	if _, err := wrapper.OpenInterface(optsFail, option.TunPlatformOptions{}); err == nil {
		t.Fatal("expected error when TUNGETIFF fails")
	}
	if got := monitor.MyInterfaces(); len(got) != 0 {
		t.Fatalf("unexpected registered interfaces after failure: %v", got)
	}

	// Success must set options.Name from TUNGETIFF and register it in InterfaceMonitor.
	getTunnelNameFunc = func(fd int32) (string, error) {
		if int(fd) != int(r.Fd()) {
			t.Fatalf("unexpected fd passed to getTunnelName: %d", fd)
		}
		return "tun0", nil
	}
	opts := &tun.Options{
		Inet4Address:     []netip.Prefix{netip.MustParsePrefix("172.19.0.1/30")},
		InterfaceMonitor: monitor,
	}
	if _, err := wrapper.OpenInterface(opts, option.TunPlatformOptions{}); err != nil {
		t.Fatalf("OpenInterface failed: %v", err)
	}
	if duplicatedFd > 0 {
		_ = syscall.Close(duplicatedFd)
	}
	if opts.Name != "tun0" {
		t.Fatalf("expected options.Name=tun0, got %q", opts.Name)
	}
	myIfs := monitor.MyInterfaces()
	if len(myIfs) != 1 || myIfs[0] != "tun0" {
		t.Fatalf("expected MyInterfaces=[tun0], got %v", myIfs)
	}
	if !wrapper.isMyInterface("tun0") {
		t.Fatal("wrapper did not record myTunName")
	}
}

func TestNetworkInterfacesMapsLinkFlagsAndFiltersLoopbackAndMyTun(t *testing.T) {
	defer SetNetworkPlatformInterface(nil)

	platform := &stubMultiInterfacesPlatform{
		items: []*NetworkInterface{
			{
				Name:      "lo",
				Index:     1,
				MTU:       65536,
				Flags:     int32(unix.IFF_UP | unix.IFF_RUNNING | unix.IFF_LOOPBACK),
				Type:      InterfaceTypeOther,
				Addresses: &fixtureStrings{values: []string{"127.0.0.1/8", "::1/128"}},
			},
			{
				Name:      "loop-alias",
				Index:     2,
				MTU:       65536,
				Flags:     int32(unix.IFF_UP | unix.IFF_LOOPBACK),
				Type:      InterfaceTypeOther,
				Addresses: &fixtureStrings{values: []string{"127.0.0.2/8"}},
			},
			{
				Name:      "tun0",
				Index:     30,
				MTU:       9000,
				Flags:     int32(unix.IFF_UP | unix.IFF_RUNNING | unix.IFF_POINTOPOINT),
				Type:      InterfaceTypeOther,
				Addresses: &fixtureStrings{values: []string{"172.19.0.1/30"}},
			},
			{
				Name:      "wlan0",
				Index:     12,
				MTU:       1500,
				Flags:     int32(unix.IFF_UP | unix.IFF_RUNNING | unix.IFF_BROADCAST | unix.IFF_MULTICAST),
				Type:      InterfaceTypeWIFI,
				Addresses: &fixtureStrings{values: []string{"192.168.1.20/24"}},
			},
			{
				Name:      "rmnet_data0",
				Index:     13,
				MTU:       1400,
				Flags:     int32(unix.IFF_UP | unix.IFF_RUNNING | unix.IFF_POINTOPOINT),
				Type:      InterfaceTypeCellular,
				Metered:   true,
				Addresses: &fixtureStrings{values: []string{"10.1.2.3/32"}},
			},
		},
	}

	SetNetworkPlatformInterface(platform)
	ctx := pause.WithDefaultManager(service.ContextWithDefaultRegistry(context.Background()))
	wrapper := &boxPlatformInterfaceWrapper{}
	service.MustRegister[adapter.PlatformInterface](ctx, wrapper)
	nm, err := route.NewNetworkManager(ctx, logger.NOP(), option.RouteOptions{}, option.DNSOptions{})
	if err != nil {
		t.Fatal(err)
	}
	if err := wrapper.Initialize(nm); err != nil {
		t.Fatal(err)
	}
	scope := adapter.NewScope(ctx, log.NewNOPFactory().Logger())
	defer scope.Close()
	if err := nm.Start(adapter.StartStateInitialize, scope); err != nil {
		t.Fatal(err)
	}
	nm.InterfaceMonitor().RegisterMyInterface("tun0")

	ifaces, err := wrapper.NetworkInterfaces()
	if err != nil {
		t.Fatalf("NetworkInterfaces error: %v", err)
	}
	if len(ifaces) != 2 {
		t.Fatalf("expected only wlan0 and rmnet_data0, got %d: %+v", len(ifaces), ifaces)
	}
	if ifaces[0].Name != "wlan0" {
		t.Fatalf("expected wlan0 first, got %s", ifaces[0].Name)
	}
	wantWifiFlags := net.FlagUp | net.FlagRunning | net.FlagBroadcast | net.FlagMulticast
	if ifaces[0].Flags != wantWifiFlags {
		t.Fatalf("wlan0 flags mismatch: got %v, want %v", ifaces[0].Flags, wantWifiFlags)
	}
	if ifaces[1].Name != "rmnet_data0" {
		t.Fatalf("expected rmnet_data0 second, got %s", ifaces[1].Name)
	}
	wantCellFlags := net.FlagUp | net.FlagRunning | net.FlagPointToPoint
	if ifaces[1].Flags != wantCellFlags {
		t.Fatalf("rmnet_data0 flags mismatch: got %v, want %v", ifaces[1].Flags, wantCellFlags)
	}

	// Verify linkFlags maps IFF_LOOPBACK to FlagLoopback rather than FlagPointToPoint.
	loopFlags := linkFlags(uint32(unix.IFF_UP | unix.IFF_LOOPBACK))
	if loopFlags&net.FlagLoopback == 0 {
		t.Fatalf("expected FlagLoopback set, got %v", loopFlags)
	}
	if loopFlags&net.FlagPointToPoint != 0 {
		t.Fatalf("IFF_LOOPBACK must not map to FlagPointToPoint, got %v", loopFlags)
	}
}
