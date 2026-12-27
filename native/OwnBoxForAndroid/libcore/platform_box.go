package libcore

import (
	"container/list"
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"libcore/procfs"
	"log"
	"net"
	"net/netip"
	"os"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"

	"golang.org/x/sys/unix"

	"github.com/sagernet/sing-box/adapter"
	C "github.com/sagernet/sing-box/constant"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	tun "github.com/sagernet/sing-tun"
	"github.com/sagernet/sing/common/control"
	E "github.com/sagernet/sing/common/exceptions"
	"github.com/sagernet/sing/common/logger"
	N "github.com/sagernet/sing/common/network"
)

// 官方内核（v1.13.15）的平台接口是 adapter.PlatformInterface
// （旧的 experimental/libbox/platform 包已不存在）。
//
// 注意：boxPlatformInterfaceWrapper 必须按 box 实例创建（见 box.go newSingBoxInstance），
// 不能做成进程级单例——networkManager/myTunName 是每 box 状态，单例会被并发测速的
// 多个 box 的 Initialize 互相覆盖，导致 interfaceMonitor.UpdateDefaultInterface 里
// UpdateInterfaces() 刷错 NetworkManager，落选 box 的接口缓存永远为空，
// 其所有拨号秒报 "no available network interface"。
var (
	_ adapter.PlatformInterface      = (*boxPlatformInterfaceWrapper)(nil)
	_ sblog.PlatformWriter           = (*boxPlatformLogWriterWrapper)(nil)
	_ sblog.LevelAwarePlatformWriter = (*boxPlatformLogWriterWrapper)(nil)
)

const (
	uidPackageCacheCapacity = 256
	uidPackageCacheTTL      = 60 * time.Second
)

type uidPackageEntry struct {
	uid       int32
	packages  []string
	expiresAt time.Time
}

type uidPackageCache struct {
	mu      sync.Mutex
	order   *list.List
	entries map[int32]*list.Element
	maxSize int
	ttl     time.Duration
	now     func() time.Time
}

func newUIDPackageCache(maxSize int, ttl time.Duration) *uidPackageCache {
	return &uidPackageCache{
		order:   list.New(),
		entries: make(map[int32]*list.Element, maxSize),
		maxSize: maxSize,
		ttl:     ttl,
		now:     time.Now,
	}
}

func (c *uidPackageCache) get(uid int32) ([]string, bool) {
	c.mu.Lock()
	defer c.mu.Unlock()
	elem, ok := c.entries[uid]
	if !ok {
		return nil, false
	}
	entry := elem.Value.(*uidPackageEntry)
	if !c.now().Before(entry.expiresAt) {
		c.order.Remove(elem)
		delete(c.entries, uid)
		return nil, false
	}
	c.order.MoveToFront(elem)
	if len(entry.packages) == 0 {
		return nil, true
	}
	copied := make([]string, len(entry.packages))
	copy(copied, entry.packages)
	return copied, true
}

func (c *uidPackageCache) put(uid int32, packages []string) {
	c.mu.Lock()
	defer c.mu.Unlock()
	var stored []string
	if len(packages) > 0 {
		stored = make([]string, len(packages))
		copy(stored, packages)
	}
	expiresAt := c.now().Add(c.ttl)
	if elem, ok := c.entries[uid]; ok {
		entry := elem.Value.(*uidPackageEntry)
		entry.packages = stored
		entry.expiresAt = expiresAt
		c.order.MoveToFront(elem)
		return
	}
	entry := &uidPackageEntry{
		uid:       uid,
		packages:  stored,
		expiresAt: expiresAt,
	}
	elem := c.order.PushFront(entry)
	c.entries[uid] = elem
	for c.order.Len() > c.maxSize {
		oldest := c.order.Back()
		if oldest == nil {
			break
		}
		c.order.Remove(oldest)
		delete(c.entries, oldest.Value.(*uidPackageEntry).uid)
	}
}

type boxPlatformInterfaceWrapper struct {
	networkManager  adapter.NetworkManager
	networkPlatform NetworkPlatformInterface
	tunAccess       sync.RWMutex
	myTunName       string
	myTunAddress    []netip.Addr
	uidCacheOnce    sync.Once
	uidCache        *uidPackageCache
	diagnosticID    uint64
	diagnosticTag   string
	isURLTest       bool
}

var (
	getTunnelNameFunc = getTunnelName
	newTunFunc        = tun.New
)

func (w *boxPlatformInterfaceWrapper) urlTestTrace(stage string, format string, args ...any) {
	if !w.isURLTest {
		return
	}
	prefix := fmt.Sprintf("URLTestTrace goId=%d tag=%q stage=%s ", w.diagnosticID, w.diagnosticTag, stage)
	log.Printf(prefix+format, args...)
}

func (w *boxPlatformInterfaceWrapper) Initialize(n adapter.NetworkManager) error {
	w.networkManager = n
	w.networkPlatform = currentNetworkPlatform()
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformAutoDetectInterfaceControl() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) UnderAppStore() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) AutoDetectInterfaceControl(fd int) error {
	started := time.Now()
	w.urlTestTrace("protect", "begin fd=%d processBg=%v", fd, isBgProcess)
	// call protect_path
	if !isBgProcess {
		var err error
		protectPath := GetProtectSocketPath()
		for attempt := 0; attempt < 3; attempt++ {
			err = sendFdToProtect(fd, protectPath)
			if err == nil {
				w.urlTestTrace("protect", "ok fd=%d elapsed=%s via=protect_path attempt=%d", fd, time.Since(started), attempt+1)
				return nil
			}
			// protect 服务不存在/无监听 = VPN 未运行，无需 protect，放行；
			if errors.Is(err, unix.ENOENT) || errors.Is(err, unix.ECONNREFUSED) {
				w.urlTestTrace("protect", "skip fd=%d elapsed=%s reason=no-vpn-service error=%v", fd, time.Since(started), err)
				return nil
			}
			if attempt < 2 {
				time.Sleep(25 * time.Millisecond)
			}
		}
		w.urlTestTrace("protect", "failed fd=%d elapsed=%s error=%v", fd, time.Since(started), err)
		return E.Cause(err, "protect fd via protect_path")
	}
	// bg process call VPNService
	err := intfBox.AutoDetectInterfaceControl(int32(fd))
	if err != nil {
		w.urlTestTrace("protect", "failed fd=%d elapsed=%s via=vpn-service error=%v", fd, time.Since(started), err)
	} else {
		w.urlTestTrace("protect", "ok fd=%d elapsed=%s via=vpn-service", fd, time.Since(started))
	}
	return err
}

func (w *boxPlatformInterfaceWrapper) UsePlatformInterface() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) ProcessPlatformOptions(options option.TunPlatformOptions) error {
	return nil
}

// OpenInterface 即旧接口的 OpenTun。
func (w *boxPlatformInterfaceWrapper) OpenInterface(options *tun.Options, platformOptions option.TunPlatformOptions) (tun.Tun, error) {
	if len(options.IncludeUID) > 0 || len(options.ExcludeUID) > 0 {
		return nil, E.New("android: unsupported uid options")
	}
	if len(options.IncludeAndroidUser) > 0 {
		return nil, E.New("android: unsupported android_user option")
	}
	a, _ := json.Marshal(options)
	b, _ := json.Marshal(platformOptions)
	tunFd, err := intfBox.OpenTun(string(a), string(b))
	if err != nil {
		return nil, fmt.Errorf("intfBox.OpenTun: %v", err)
	}
	tunName, err := getTunnelNameFunc(int32(tunFd))
	if err != nil {
		return nil, E.Cause(err, "query tun name")
	}
	if tunName != "" {
		options.Name = tunName
	}
	if options.InterfaceMonitor != nil && options.Name != "" {
		options.InterfaceMonitor.RegisterMyInterface(options.Name)
	}
	// Do you want to close it?
	tunFd, err = syscall.Dup(tunFd)
	if err != nil {
		return nil, fmt.Errorf("syscall.Dup: %v", err)
	}
	//
	options.FileDescriptor = int(tunFd)
	w.tunAccess.Lock()
	w.myTunName = options.Name
	w.myTunAddress = myTunAddress(options)
	w.tunAccess.Unlock()
	return newTunFunc(*options)
}

func (w *boxPlatformInterfaceWrapper) UsePlatformDefaultInterfaceMonitor() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) CreateDefaultInterfaceMonitor(l logger.Logger) tun.DefaultInterfaceMonitor {
	return newInterfaceMonitor(w, l)
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNetworkInterfaces() bool {
	return w.networkPlatform != nil
}

func (w *boxPlatformInterfaceWrapper) isMyInterface(name string) bool {
	if name == "" {
		return false
	}
	w.tunAccess.RLock()
	myTun := w.myTunName
	w.tunAccess.RUnlock()
	if myTun != "" && name == myTun {
		return true
	}
	if w.networkManager != nil {
		if monitor := w.networkManager.InterfaceMonitor(); monitor != nil {
			for _, myIf := range monitor.MyInterfaces() {
				if myIf == name {
					return true
				}
			}
		}
	}
	return false
}

func (w *boxPlatformInterfaceWrapper) NetworkInterfaces() ([]adapter.NetworkInterface, error) {
	if w.networkPlatform == nil {
		return nil, os.ErrInvalid
	}
	iterator, err := w.networkPlatform.GetInterfaces()
	if err != nil {
		return nil, err
	}
	var result []adapter.NetworkInterface
	for _, item := range iteratorToArray(iterator) {
		if item == nil || item.Index <= 0 || item.Name == "" {
			continue
		}
		flags := linkFlags(uint32(item.Flags))
		if flags&net.FlagLoopback != 0 || strings.EqualFold(item.Name, "lo") || w.isMyInterface(item.Name) {
			continue
		}
		var addresses []netip.Prefix
		for _, value := range iteratorToArray(item.Addresses) {
			address, err := netip.ParsePrefix(value)
			if err != nil {
				return nil, E.Cause(err, "invalid platform interface address")
			}
			addresses = append(addresses, address)
		}
		result = append(result, adapter.NetworkInterface{
			Interface: control.Interface{Index: int(item.Index), MTU: int(item.MTU), Name: item.Name, Flags: flags, Addresses: addresses},
			Type:      C.InterfaceType(item.Type), Expensive: item.Metered,
			DNSServers: iteratorToArray(item.DNSServer),
			// Android has no equivalent low-data-mode capability in this bridge.
			Constrained: false,
		})
	}
	return result, nil
}

func (w *boxPlatformInterfaceWrapper) UnderNetworkExtension() bool {
	return false
}

// NetworkExtensionIncludeAllNetworks 即旧接口的 IncludeAllNetworks。
func (w *boxPlatformInterfaceWrapper) NetworkExtensionIncludeAllNetworks() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) ClearDNSCache() {
}

func (w *boxPlatformInterfaceWrapper) RequestPermissionForWIFIState() error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) ReadWIFIState(ctx context.Context) adapter.WIFIState {
	state := strings.Split(intfBox.WIFIState(), ",")
	return adapter.WIFIState{
		SSID:  state[0],
		BSSID: state[1],
	}
}

func (w *boxPlatformInterfaceWrapper) SystemCertificates() []string {
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformConnectionOwnerFinder() bool {
	return true
}

func (w *boxPlatformInterfaceWrapper) getUIDCache() *uidPackageCache {
	w.uidCacheOnce.Do(func() {
		if w.uidCache == nil {
			w.uidCache = newUIDPackageCache(uidPackageCacheCapacity, uidPackageCacheTTL)
		}
	})
	return w.uidCache
}

func (w *boxPlatformInterfaceWrapper) lookupPackagesByUID(uid int32) []string {
	if uid >= 0 {
		cache := w.getUIDCache()
		if cached, hit := cache.get(uid); hit {
			return cached
		}
		packageName, err := intfBox.PackageNameByUid(uid)
		var packageNames []string
		for _, name := range strings.Split(packageName, "\n") {
			if trimmed := strings.TrimSpace(name); trimmed != "" {
				packageNames = append(packageNames, trimmed)
			}
		}
		if err == nil {
			cache.put(uid, packageNames)
		}
		return packageNames
	}
	packageName, _ := intfBox.PackageNameByUid(uid)
	var packageNames []string
	for _, name := range strings.Split(packageName, "\n") {
		if trimmed := strings.TrimSpace(name); trimmed != "" {
			packageNames = append(packageNames, trimmed)
		}
	}
	return packageNames
}

// FindConnectionOwner 即旧接口的 process.Searcher（FindProcessInfo）。
func (w *boxPlatformInterfaceWrapper) FindConnectionOwner(request *adapter.FindConnectionOwnerRequest) (*adapter.ConnectionOwner, error) {
	var uid int32
	if useProcfs {
		var network string
		switch request.IpProtocol {
		case syscall.IPPROTO_TCP:
			network = N.NetworkTCP
		case syscall.IPPROTO_UDP:
			network = N.NetworkUDP
		default:
			return nil, E.New("unknown ip protocol: ", request.IpProtocol)
		}
		sourceAddr, err := netip.ParseAddr(request.SourceAddress)
		if err != nil {
			return nil, E.Cause(err, "parse source address")
		}
		destinationAddr, err := netip.ParseAddr(request.DestinationAddress)
		if err != nil {
			return nil, E.Cause(err, "parse destination address")
		}
		uid = procfs.ResolveSocketByProcSearch(
			network,
			netip.AddrPortFrom(sourceAddr, uint16(request.SourcePort)),
			netip.AddrPortFrom(destinationAddr, uint16(request.DestinationPort)),
		)
		if uid == -1 {
			return nil, E.New("procfs: not found")
		}
	} else {
		var err error
		uid, err = intfBox.FindConnectionOwner(request.IpProtocol, request.SourceAddress, request.SourcePort, request.DestinationAddress, request.DestinationPort)
		if err != nil {
			return nil, err
		}
	}
	return &adapter.ConnectionOwner{UserId: uid, AndroidPackageNames: w.lookupPackagesByUID(uid)}, nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformWIFIMonitor() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNotification() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) SendNotification(notification *adapter.Notification) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) CancelNotification(identifier string, typeID int32) error {
	return nil
}

func myTunAddress(options *tun.Options) []netip.Addr {
	addresses := make([]netip.Addr, 0, len(options.Inet4Address)+len(options.Inet6Address))
	for _, prefix := range options.Inet4Address {
		addresses = append(addresses, prefix.Addr())
	}
	for _, prefix := range options.Inet6Address {
		addresses = append(addresses, prefix.Addr())
	}
	return addresses
}

func (w *boxPlatformInterfaceWrapper) MyInterfaceAddress() []netip.Addr {
	w.tunAccess.RLock()
	defer w.tunAccess.RUnlock()
	if len(w.myTunAddress) == 0 {
		return nil
	}
	copied := make([]netip.Addr, len(w.myTunAddress))
	copy(copied, w.myTunAddress)
	return copied
}

func (w *boxPlatformInterfaceWrapper) UsePlatformNeighborResolver() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) StartNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) CloseNeighborMonitor(listener adapter.NeighborUpdateListener) error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) UsePlatformShell() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) CheckPlatformShell() error {
	return nil
}

func (w *boxPlatformInterfaceWrapper) OpenShellSession(user *adapter.PlatformUser, command string, env []string, term string, rows int32, cols int32) (adapter.ShellSession, error) {
	return nil, os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) LookupUser(username string) (*adapter.PlatformUser, error) {
	return nil, os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) LookupSFTPServer() (string, error) {
	return "", os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) ReadSystemSSHHostKey() ([]byte, error) {
	return nil, os.ErrInvalid
}

func (w *boxPlatformInterfaceWrapper) TailscaleHostname() string {
	return ""
}

func (w *boxPlatformInterfaceWrapper) UsePlatformBridge() bool {
	return false
}

func (w *boxPlatformInterfaceWrapper) CreateBridge(options adapter.BridgeOptions) (adapter.BridgeSession, error) {
	return nil, os.ErrInvalid
}

// io.Writer

var disableSingBoxLog = false

func (w *boxPlatformInterfaceWrapper) Write(p []byte) (n int, err error) {
	if !disableSingBoxLog {
		log.Print(string(p))
	}
	return len(p), nil
}

// 日志

// 官方内核（observable.go）对 PlatformWriter 通道不做级别过滤：所有级别
// （含 trace）的消息都会无条件送达 WriteMessage，过滤需在本侧实现。
// platformLogLevel 由 newSingBoxInstance 按配置 log.level 记录；
// 初始值与空级别均对齐官方默认 LevelTrace（全放行）。
var platformLogLevel = int32(sblog.LevelTrace)

func setPlatformLogLevel(level sblog.Level) {
	atomic.StoreInt32(&platformLogLevel, int32(level))
}

type boxPlatformLogWriterWrapper struct {
}

var boxPlatformLogWriter sblog.PlatformWriter = &boxPlatformLogWriterWrapper{}

func (w *boxPlatformLogWriterWrapper) LogLevel() sblog.Level {
	return sblog.Level(atomic.LoadInt32(&platformLogLevel))
}

func (w *boxPlatformLogWriterWrapper) WriteMessage(level sblog.Level, message string) {
	if int32(level) > atomic.LoadInt32(&platformLogLevel) {
		return
	}
	if !strings.HasSuffix(message, "\n") {
		message += "\n"
	}
	platformLog.Write([]byte(message))
}
