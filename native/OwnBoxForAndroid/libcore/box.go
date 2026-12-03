package libcore

import (
	"context"
	"crypto/tls"
	"errors"
	"fmt"
	"io"
	"libcore/device"
	"log"
	"net"
	"net/http"
	"net/url"
	"os"
	"runtime"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	"golang.org/x/net/http2"

	"github.com/sagernet/sing-box/adapter"
	"github.com/sagernet/sing-box/common/urltest"
	"github.com/sagernet/sing-box/experimental/v2rayapi"
	"github.com/sagernet/sing-box/protocol/group"

	box "github.com/sagernet/sing-box"
	"github.com/sagernet/sing-box/constant"
	sblog "github.com/sagernet/sing-box/log"
	"github.com/sagernet/sing-box/option"
	E "github.com/sagernet/sing/common/exceptions"
	M "github.com/sagernet/sing/common/metadata"
	"github.com/sagernet/sing/service"
	"github.com/sagernet/sing/service/pause"
)

var mainInstance atomic.Pointer[BoxInstance]
var mainInstanceAccess sync.Mutex
var boxInstanceSequence atomic.Uint64
var lastUrlTestGc atomic.Int64

type boxLifecycleState uint8

const (
	boxStateNew boxLifecycleState = iota
	boxStateStarting
	boxStateStarted
	boxStateStartFailed
	boxStateClosing
	boxStateClosed
)

func (s boxLifecycleState) String() string {
	switch s {
	case boxStateNew:
		return "new"
	case boxStateStarting:
		return "starting"
	case boxStateStarted:
		return "started"
	case boxStateStartFailed:
		return "start-failed"
	case boxStateClosing:
		return "closing"
	case boxStateClosed:
		return "closed"
	default:
		return fmt.Sprintf("unknown(%d)", s)
	}
}

func VersionBox() string {
	version := []string{
		"sing-box: " + constant.Version,
		runtime.Version() + "@" + runtime.GOOS + "/" + runtime.GOARCH,
	}

	var tags string
	debugInfo, loaded := debug.ReadBuildInfo()
	if loaded {
		for _, setting := range debugInfo.Settings {
			switch setting.Key {
			case "-tags":
				tags = setting.Value
			}
		}
	}

	if tags != "" {
		version = append(version, tags)
	}

	return strings.Join(version, "\n")
}

func ResetAllConnections(system bool) {
	// 官方无 conntrack；等价能力是 NetworkManager.ResetNetwork()：
	// CloseAll 连接 + 通知 endpoint/inbound/outbound.InterfaceUpdated()
	// （hy2/quic 等会丢弃死路径上的会话，下次拨号重建）。
	// 正常切网由 interfaceMonitor → notifyInterfaceUpdate 自动 ResetNetwork
	// （对齐官方 libbox，app 侧不应再叠一层）。本函数仅供手动
	// Action.RESET_UPSTREAM_CONNECTIONS / wakeResetConnections 等显式入口。
	b := mainInstance.Load()
	if b == nil || b.Box == nil {
		log.Println("ResetAllConnections: no main instance, skip system=", system)
		return
	}
	b.Network().ResetNetwork(context.Background())
	log.Println("ResetAllConnections: Network.ResetNetwork() done system=", system)
}

type BoxInstance struct {
	access sync.Mutex

	*box.Box
	cancel context.CancelFunc
	ctx    context.Context
	state  boxLifecycleState

	startBox func() error
	closeBox func() error
	startErr error

	v2api        *v2rayapi.StatsService
	selector     *group.Selector
	pauseManager pause.Manager

	diagnosticID  uint64
	diagnosticTag string
	isURLTest     bool
}

func (b *BoxInstance) urlTestTrace(stage string, format string, args ...any) {
	if b == nil || !b.isURLTest {
		return
	}
	prefix := fmt.Sprintf("URLTestTrace goId=%d tag=%q stage=%s ", b.diagnosticID, b.diagnosticTag, stage)
	log.Printf(prefix+format, args...)
}

func (b *BoxInstance) lifecycleTrace(stage string, format string, args ...any) {
	if b == nil || b.isURLTest {
		return
	}
	prefix := fmt.Sprintf("BoxLifecycleTrace goId=%d stage=%s ", b.diagnosticID, stage)
	log.Printf(prefix+format, args...)
}

func NewSingBoxInstance(config string, localTransport LocalDNSTransport) (b *BoxInstance, err error) {
	return newSingBoxInstance(config, localTransport, true)
}

// NewTestSingBoxInstance 供 URL 测速等一次性实例使用：不注册 PlatformLogWriter。
// 官方内核在 PlatformLogWriter != nil 时无条件创建 CacheFile 与 ClashServer
// （官方 box.go 的 needCacheFile/needClashAPI 分支）：主进程批量测速并发创建的
// 大量实例曾共享默认 cache.db（bbolt）把 freelist 写坏，并在 bbolt 定时器
// goroutine 里 panic 导致主进程闪退；即便退而求其次做文件隔离也是纯浪费——
// 测速实例根本不需要 cache 与 Clash API。置 nil 后两者均不再创建，
// box 日志回落到 stderr（logcat 仍可见）。
func NewTestSingBoxInstance(config string, localTransport LocalDNSTransport) (b *BoxInstance, err error) {
	return newSingBoxInstance(config, localTransport, false)
}

func newSingBoxInstance(config string, localTransport LocalDNSTransport, platformLog bool) (b *BoxInstance, err error) {
	defer device.DeferPanicToError("NewSingBoxInstance", func(err_ error) { err = err_ })
	diagnosticID := boxInstanceSequence.Add(1)
	createStarted := time.Now()

	// create box context
	ctx, cancel := context.WithCancel(context.Background())
	ctx = box.Context(ctx,
		nekoboxAndroidInboundRegistry(), nekoboxAndroidOutboundRegistry(), nekoboxAndroidEndpointRegistry(),
		nekoboxAndroidDNSTransportRegistry(localTransport), nekoboxAndroidServiceRegistry(),
		nekoboxAndroidCertificateProviderRegistry(),
	)
	ctx = service.ContextWithDefaultRegistry(ctx)
	// 每 box 注册独立的 PlatformInterface 实例（对齐官方 libbox 结构）。
	// 若用进程级单例，并发测速时各 box 的 Initialize 会互相覆盖 wrapper.networkManager，
	// 导致 interfaceMonitor.UpdateDefaultInterface 里 UpdateInterfaces() 刷的是"最新 box"
	// 的 NetworkManager 缓存，落选 box 自己的接口缓存永远为空 → 所有拨号秒报
	// "no available network interface"（见 platform_box.go 批注）。
	platformWrapper := &boxPlatformInterfaceWrapper{
		diagnosticID: diagnosticID,
		isURLTest:    !platformLog,
	}
	service.MustRegister[adapter.PlatformInterface](ctx, platformWrapper)

	// parse options
	var options option.Options
	err = options.UnmarshalJSONContext(ctx, []byte(config))
	if err != nil {
		cancel()
		if !platformLog {
			log.Printf("URLTestTrace goId=%d stage=parse-config failed elapsed=%s error=%v", diagnosticID, time.Since(createStarted), err)
		}
		return nil, fmt.Errorf("decode config: %v", err)
	}
	if !platformLog {
		log.Printf("URLTestTrace goId=%d stage=parse-config ok elapsed=%s", diagnosticID, time.Since(createStarted))
	}
	// Keep the policy with each instance so concurrent test boxes cannot alter
	// the live VPN's measurement mode.
	unifiedDelay := true
	if options.Experimental != nil && options.Experimental.UnifiedDelay != nil {
		unifiedDelay = *options.Experimental.UnifiedDelay
	}
	ctx = urltest.WithUnifiedDelay(ctx, unifiedDelay)
	// 官方内核不支持 fork 私有的 "geoip:xxx"/"geosite:xxx" 伪路径 local rule-set，
	// 这里预处理：从 geoip.db/geosite.db 生成 .srs 缓存并改写为真实路径。
	if options.Route != nil {
		err = prepareLocalGeoRuleSets(options.Route.RuleSet)
		if err != nil {
			cancel()
			if !platformLog {
				log.Printf("URLTestTrace goId=%d stage=prepare-rulesets failed elapsed=%s error=%v", diagnosticID, time.Since(createStarted), err)
			}
			return nil, fmt.Errorf("prepare geo rule-sets: %v", err)
		}
	}

	// create box
	// 测速实例（platformLog=false）传 nil：见 NewTestSingBoxInstance 批注。
	var logWriter sblog.PlatformWriter
	if platformLog {
		logWriter = boxPlatformLogWriter
		// 官方内核的 PlatformWriter 通道不做级别过滤（observable.go 无条件
		// 转发所有级别），在此记录配置级别供 WriteMessage 侧过滤；
		// 空级别对齐官方默认 trace。级别非法时 box.New 会报同样的错，此处忽略。
		if options.Log != nil && options.Log.Level != "" {
			if parsedLevel, parseErr := sblog.ParseLevel(options.Log.Level); parseErr == nil {
				setPlatformLogLevel(parsedLevel)
			}
		} else {
			setPlatformLogLevel(sblog.LevelTrace)
		}
	}
	instance, err := box.New(box.Options{
		Options:           options,
		Context:           ctx,
		PlatformLogWriter: logWriter,
	})
	if err != nil {
		cancel()
		if !platformLog {
			log.Printf("URLTestTrace goId=%d stage=create-box failed elapsed=%s error=%v", diagnosticID, time.Since(createStarted), err)
		}
		return nil, fmt.Errorf("create service: %v", err)
	}
	diagnosticTag := ""
	if defaultOutbound := instance.Outbound().Default(); defaultOutbound != nil {
		diagnosticTag = defaultOutbound.Tag()
	}
	platformWrapper.diagnosticTag = diagnosticTag

	b = &BoxInstance{
		Box:           instance,
		cancel:        cancel,
		ctx:           ctx,
		startBox:      instance.Start,
		closeBox:      instance.Close,
		pauseManager:  service.FromContext[pause.Manager](ctx),
		diagnosticID:  diagnosticID,
		diagnosticTag: diagnosticTag,
		isURLTest:     !platformLog,
	}
	b.urlTestTrace("create-box", "ok elapsed=%s", time.Since(createStarted))

	// selector
	if proxy, ok := b.Outbound().Outbound("proxy"); ok {
		if selector, ok := proxy.(*group.Selector); ok {
			b.selector = selector
		}
	}
	if b.selector == nil {
		for _, outbound := range b.Outbound().Outbounds() {
			if selector, ok := outbound.(*group.Selector); ok {
				b.selector = selector
				break
			}
		}
	}

	return b, nil
}

// PreStart keeps the legacy JNI method exported by the existing APK.
func (b *BoxInstance) PreStart() (err error) {
	if b == nil || b.Box == nil {
		return errors.New("box is nil")
	}
	return b.Box.PreStart()
}

func (b *BoxInstance) Start() (err error) {
	b.access.Lock()
	defer b.access.Unlock()
	started := time.Now()
	b.urlTestTrace("box-start", "begin")
	b.lifecycleTrace("start", "begin state=%s", b.state)

	if b.state != boxStateNew {
		b.lifecycleTrace("start", "rejected state=%s elapsed=%s", b.state, time.Since(started))
		return errors.New("already started")
	}

	b.state = boxStateStarting
	defer func() {
		if err != nil {
			b.state = boxStateStartFailed
			b.startErr = err
			b.urlTestTrace("box-start", "failed elapsed=%s error=%v", time.Since(started), err)
			b.lifecycleTrace("start", "failed state=%s elapsed=%s error=%v", b.state, time.Since(started), err)
		} else {
			b.state = boxStateStarted
			b.urlTestTrace("box-start", "ok elapsed=%s", time.Since(started))
			b.lifecycleTrace("start", "success state=%s elapsed=%s", b.state, time.Since(started))
		}
	}()
	defer device.DeferPanicToError("box.Start", func(err_ error) { err = err_ })

	if b.startBox != nil {
		err = b.startBox()
	} else if b.Box != nil {
		err = b.Box.Start()
	} else {
		err = errors.New("box is nil")
	}
	return err
}

func (b *BoxInstance) Close() (err error) {
	b.access.Lock()
	defer b.access.Unlock()
	started := time.Now()
	b.urlTestTrace("box-close", "begin state=%s", b.state)
	b.lifecycleTrace("close", "begin state=%s", b.state)

	if b.state == boxStateClosed {
		b.urlTestTrace("box-close", "skip already-closed elapsed=%s", time.Since(started))
		b.lifecycleTrace("close", "skip already-closed elapsed=%s", time.Since(started))
		return nil
	}
	previousState := b.state
	b.state = boxStateClosing
	defer func() {
		b.state = boxStateClosed
		if errors.Is(err, os.ErrClosed) {
			b.urlTestTrace("box-close", "normalized already-closed previous=%s elapsed=%s", previousState, time.Since(started))
			b.lifecycleTrace("close", "normalized already-closed previous=%s elapsed=%s startError=%v", previousState, time.Since(started), b.startErr)
			err = nil
		}
		b.urlTestTrace("box-close", "done state=%s elapsed=%s error=%v", b.state, time.Since(started), err)
		b.lifecycleTrace("close", "done state=%s previous=%s elapsed=%s error=%v", b.state, previousState, time.Since(started), err)
	}()
	defer device.DeferPanicToError("box.Close", func(err_ error) { err = err_ })

	// clear main instance
	mainInstanceAccess.Lock()
	if mainInstance.CompareAndSwap(b, nil) {
		goServeProtect(false)
	}
	mainInstanceAccess.Unlock()

	// close box
	if b.cancel != nil {
		b.cancel()
	}
	if b.closeBox != nil {
		err = b.closeBox()
	} else if b.Box != nil {
		err = b.Box.Close()
	}
	if b.isURLTest {
		now := time.Now().UnixMilli()
		if now-lastUrlTestGc.Load() > 2000 {
			lastUrlTestGc.Store(now)
			// FreeOSMemory includes GC; retain the existing 2s rate limit.
			go debug.FreeOSMemory()
		}
	}
	return err
}

func (b *BoxInstance) Sleep() {
	if b.pauseManager != nil {
		b.pauseManager.DevicePause()
	}
	// _ = b.Box.Router().ResetNetwork()
}

func (b *BoxInstance) Wake() {
	if b.pauseManager != nil {
		b.pauseManager.DeviceWake()
	}
}

func (b *BoxInstance) SetAsMain() {
	b.access.Lock()
	defer b.access.Unlock()
	if b.state == boxStateClosing || b.state == boxStateClosed {
		return
	}
	mainInstanceAccess.Lock()
	defer mainInstanceAccess.Unlock()
	mainInstance.Store(b)
	goServeProtect(true)
}

func (b *BoxInstance) SetV2rayStats(outbounds string) {
	b.access.Lock()
	defer b.access.Unlock()
	if b.v2api != nil {
		log.Println("duplicate call of SetV2rayStats")
		return
	}
	// 官方 experimental/v2rayapi 的 StatsService 即 adapter.ConnectionTracker
	b.v2api = v2rayapi.NewStatsService(option.V2RayStatsServiceOptions{
		Enabled:   true,
		Outbounds: strings.Split(outbounds, "\n"),
	})
	b.Box.Router().AppendTracker(b.v2api)
}

func (b *BoxInstance) QueryStats(tag, direct string) int64 {
	if b.v2api == nil {
		return 0
	}
	resp, err := b.v2api.GetStats(context.Background(), &v2rayapi.GetStatsRequest{
		Name:   fmt.Sprintf("outbound>>>%s>>>traffic>>>%s", tag, direct),
		Reset_: true,
	})
	if err != nil || resp.Stat == nil {
		return 0
	}
	return resp.Stat.Value
}

func (b *BoxInstance) SelectOutbound(tag string) bool {
	if b.selector != nil {
		if b.selector.SelectOutbound(tag) {
			// 替代 fork 的 nekoutils.Selector_OnProxySelected 钩子。
			// 注意：仅覆盖 app 内的切换路径；通过 Clash API（yacd 面板）
			// 切换不会触发该回调（官方内核无此钩子，待有具体案例再修）。
			if intfNB4A != nil {
				intfNB4A.Selector_OnProxySelected(b.selector.Tag(), tag)
			}
			return true
		}
	}
	return false
}

// SelectGroupOutbound switches one named selector group without touching the
// home "proxy" selector. It reports whether the member exists and was applied.
func (b *BoxInstance) SelectGroupOutbound(groupTag string, tag string) bool {
	out, ok := b.groupOutbound(groupTag)
	if !ok {
		return false
	}
	selector, ok := out.(interface{ SelectOutbound(string) bool })
	return ok && selector.SelectOutbound(tag)
}

// ApplyURLTestResults gives a live URLTest group this round's delays and makes
// the strictly fastest member the active choice. results is "tag\tdelayMs"
// lines; delay 0 means failed. gobind cannot export slices, hence the string.
// It returns the chosen member tag, or "" if the group is missing or nothing
// succeeded.
func (b *BoxInstance) ApplyURLTestResults(groupTag string, results string) string {
	out, ok := b.groupOutbound(groupTag)
	if !ok {
		return ""
	}
	applier, ok := out.(interface {
		ApplyTestResults(map[string]uint16) string
	})
	if !ok {
		return ""
	}
	parsed := parseURLTestResults(results)
	return applier.ApplyTestResults(parsed)
}

func (b *BoxInstance) ApplyAutoURLTestResults(groupTag string, results string) string {
	out, ok := b.groupOutbound(groupTag)
	if !ok {
		return ""
	}
	applier, ok := out.(interface {
		ApplyAutoTestResults(map[string]uint16) string
	})
	if !ok {
		return ""
	}
	return applier.ApplyAutoTestResults(parseURLTestResults(results))
}

func (b *BoxInstance) URLTestTouch(groupTag string) {
	out, ok := b.groupOutbound(groupTag)
	if !ok {
		return
	}
	if touchable, ok := out.(interface{ TouchForTraffic() }); ok {
		touchable.TouchForTraffic()
	}
}

func (b *BoxInstance) URLTestDueIn(groupTag string) int64 {
	out, ok := b.groupOutbound(groupTag)
	if !ok {
		return -1
	}
	probe, ok := out.(interface{ URLTestDueIn() time.Duration })
	if !ok {
		return -1
	}
	due := probe.URLTestDueIn()
	if due < 0 {
		return -1
	}
	return due.Milliseconds()
}

func (b *BoxInstance) URLTestIdleFor(groupTag string) int64 {
	out, ok := b.groupOutbound(groupTag)
	if !ok {
		return -1
	}
	probe, ok := out.(interface{ URLTestIdleFor() time.Duration })
	if !ok {
		return -1
	}
	idle := probe.URLTestIdleFor()
	if idle < 0 {
		return -1
	}
	return idle.Milliseconds()
}

func (b *BoxInstance) URLTestInFlight(groupTag string) bool {
	out, ok := b.groupOutbound(groupTag)
	if !ok {
		return false
	}
	probe, ok := out.(interface{ URLTestInFlight() bool })
	return ok && probe.URLTestInFlight()
}

func (b *BoxInstance) URLTestIfDue(groupTag string, idleLimitMs int64) bool {
	out, ok := b.groupOutbound(groupTag)
	if !ok {
		return false
	}
	runner, ok := out.(interface {
		URLTestIfDue(context.Context, time.Duration) bool
	})
	if !ok {
		return false
	}
	var idleLimit time.Duration
	if idleLimitMs > 0 {
		idleLimit = time.Duration(idleLimitMs) * time.Millisecond
	}
	return runner.URLTestIfDue(b.ctx, idleLimit)
}

func (b *BoxInstance) URLTestRoundInfo(groupTag string) string {
	out, ok := b.groupOutbound(groupTag)
	if !ok {
		return ""
	}
	probe, ok := out.(interface{ URLTestRoundInfo() string })
	if !ok {
		return ""
	}
	return probe.URLTestRoundInfo()
}

func (b *BoxInstance) CloseIdleConnections() {
	if b == nil || b.Box == nil {
		return
	}
	for _, out := range b.Outbound().Outbounds() {
		if closer, ok := out.(interface{ CloseIdleConnections() }); ok {
			closer.CloseIdleConnections()
		}
	}
}

func parseURLTestResults(results string) map[string]uint16 {
	parsed := make(map[string]uint16)
	for _, line := range strings.Split(results, "\n") {
		tag, delay, found := strings.Cut(line, "\t")
		if !found || tag == "" {
			continue
		}
		value, err := strconv.Atoi(delay)
		if err != nil || value < 0 || value > 65535 {
			value = 0
		}
		parsed[tag] = uint16(value)
	}
	return parsed
}

func (b *BoxInstance) groupOutbound(groupTag string) (adapter.Outbound, bool) {
	if b == nil || b.Box == nil {
		return nil, false
	}
	manager := service.FromContext[adapter.OutboundManager](b.ctx)
	if manager == nil {
		return nil, false
	}
	return manager.Outbound(groupTag)
}

const (
	defaultFallbackURL = "https://www.gstatic.com/generate_204"
	defaultCFURL       = "https://cp.cloudflare.com/generate_204"
	browserUserAgent   = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
)

func getFallbackLink(primaryLink string) string {
	if strings.Contains(primaryLink, "cloudflare.com") {
		return defaultFallbackURL
	}
	return defaultCFURL
}

func splitURLTestTimeout(timeout int32) (primary int32, fallback int32) {
	if timeout <= 0 {
		return 0, 0
	}
	if timeout < 2000 {
		fallback = timeout * 30 / 100
	} else if timeout <= 4000 {
		fallback = 1000
	} else {
		fallback = 1500
	}
	if fallback > timeout {
		fallback = timeout
	}
	return timeout - fallback, fallback
}

// UrlTestResult carries latency together with whether the fallback URL was used.
type UrlTestResult struct {
	Latency  int32
	Fallback bool
	Link     string
}

func UrlTestDetail(i *BoxInstance, link string, timeout int32) (res *UrlTestResult, err error) {
	defer device.DeferPanicToError("box.UrlTestDetail", func(err_ error) { err = err_ })
	if i == nil {
		i = mainInstance.Load()
	}
	boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.UrlTest link=%s timeout=%dms instance=%v", link, timeout, i != nil))

	parent := context.Background()
	if i != nil && i.ctx != nil {
		parent = i.ctx
	}
	ctx, cancel := context.WithTimeout(parent, time.Duration(timeout)*time.Millisecond)
	defer cancel()

	primaryTimeout, fallbackTimeout := splitURLTestTimeout(timeout)
	out := &UrlTestResult{Link: link}

	if i == nil {
		client := &http.Client{Timeout: time.Duration(primaryTimeout) * time.Millisecond}
		out.Latency, err = urlTestDirect(ctx, client, link)
		if err != nil {
			fallback := getFallbackLink(link)
			boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.UrlTest direct failed: %v, trying fallback: %s", err, fallback))
			fbClient := &http.Client{Timeout: time.Duration(fallbackTimeout) * time.Millisecond}
			out.Latency, err = urlTestDirect(ctx, fbClient, fallback)
			if err == nil {
				out.Fallback = true
				out.Link = fallback
			}
		}
	} else {
		out.Latency, err = urlTest(ctx, i, link, primaryTimeout)
		if err != nil {
			primaryErr := err
			fallback := getFallbackLink(link)
			boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.UrlTest primary failed: %v, trying fallback: %s", err, fallback))
			var fbErr error
			out.Latency, fbErr = urlTest(ctx, i, fallback, fallbackTimeout)
			if fbErr != nil {
				err = primaryErr
			} else {
				err = nil
				out.Fallback = true
				out.Link = fallback
			}
		}
	}
	boxPlatformLogWriter.WriteMessage(sblog.LevelDebug, fmt.Sprintf("box.UrlTest result latency=%dms fallback=%t link=%s err=%v", out.Latency, out.Fallback, out.Link, err))
	if err != nil {
		return nil, err
	}
	return out, nil
}

func UrlTest(i *BoxInstance, link string, timeout int32) (latency int32, err error) {
	res, err := UrlTestDetail(i, link, timeout)
	if err != nil || res == nil {
		return 0, err
	}
	return res.Latency, nil
}

// UrlTestFull uses the same per-instance measurement policy as UrlTest.
func UrlTestFull(i *BoxInstance, link string, timeout int32) (latency int32, err error) {
	return UrlTest(i, link, timeout)
}

// UrlTestSingle runs a single URL measurement without splitting the timeout or retrying a fallback link.
func UrlTestSingle(i *BoxInstance, link string, timeout int32) (latency int32, err error) {
	defer device.DeferPanicToError("box.UrlTestSingle", func(err_ error) { err = err_ })
	if i == nil {
		i = mainInstance.Load()
	}
	parent := context.Background()
	if i != nil && i.ctx != nil {
		parent = i.ctx
	}
	ctx, cancel := context.WithTimeout(parent, time.Duration(timeout)*time.Millisecond)
	defer cancel()
	if i == nil {
		client := &http.Client{Timeout: time.Duration(timeout) * time.Millisecond}
		return urlTestDirect(ctx, client, link)
	}
	return urlTest(ctx, i, link, timeout)
}

// urlTest shares the actual cold/warm measurement implementation with automatic
// URLTest groups; the existing proxy GET and absolute budget stay in place.
func urlTest(parent context.Context, instance *BoxInstance, link string, timeout int32) (int32, error) {
	outbound := instance.Outbound().Default()
	if outbound == nil {
		return 0, E.New("no default outbound")
	}

	if link == "" {
		link = defaultFallbackURL
	}
	linkURL, err := url.Parse(link)
	if err != nil {
		return 0, E.Cause(err, "parse test link")
	}
	hostname := linkURL.Hostname()

	ctx, cancel := context.WithTimeout(parent, time.Duration(timeout)*time.Millisecond)
	defer cancel()

	transport := &http.Transport{
		DialContext: func(ctx context.Context, network, addr string) (net.Conn, error) {
			return outbound.DialContext(ctx, network, M.ParseSocksaddr(addr))
		},
		TLSClientConfig: &tls.Config{
			ServerName:         hostname,
			InsecureSkipVerify: true,
			NextProtos:         []string{"h2", "http/1.1"},
		},
		ForceAttemptHTTP2: true,
		DisableKeepAlives: false,
		MaxIdleConns:      5,
		IdleConnTimeout:   10 * time.Second,
	}
	_ = http2.ConfigureTransport(transport)
	defer transport.CloseIdleConnections()

	client := &http.Client{
		Transport: transport,
		CheckRedirect: func(req *http.Request, via []*http.Request) error {
			return http.ErrUseLastResponse
		},
	}

	req1, err := http.NewRequestWithContext(ctx, http.MethodGet, link, nil)
	if err != nil {
		return 0, err
	}
	req1.Header.Set("User-Agent", browserUserAgent)

	unified, configured := urltest.UnifiedDelayPolicy(parent)
	if !configured {
		unified = true
	}
	measurement, err := urltest.MeasureDelayDetail(ctx, client, req1, unified)
	boxPlatformLogWriter.WriteMessage(
		sblog.LevelDebug,
		fmt.Sprintf(
			"box.urlTest link=%s unified=%t first=%dms second=%dms reused=%t firstClosed=%t latency=%dms err=%v",
			link, measurement.Unified, measurement.FirstMs, measurement.SecondMs, measurement.Reused, measurement.FirstClosed, measurement.LatencyMs, err,
		),
	)
	instance.urlTestTrace(
		"measure",
		"link=%s unified=%t first=%dms second=%dms reused=%t firstClosed=%t latency=%dms err=%v",
		link, measurement.Unified, measurement.FirstMs, measurement.SecondMs, measurement.Reused, measurement.FirstClosed, measurement.LatencyMs, err,
	)
	return measurement.LatencyMs, err
}

// urlTestDirect keeps HEAD/GET fallback inside the same absolute deadline.
func urlTestDirect(parent context.Context, client *http.Client, link string) (int32, error) {
	ctx, cancel := context.WithTimeout(parent, client.Timeout)
	defer cancel()
	req1, err := http.NewRequestWithContext(ctx, http.MethodHead, link, nil)
	if err != nil {
		return 0, err
	}
	req1.Header.Set("User-Agent", browserUserAgent)
	unified, configured := urltest.UnifiedDelayPolicy(parent)
	if !configured {
		unified = true
	}
	latency, err := urltest.MeasureDelay(ctx, client, req1, unified)
	if err == nil || ctx.Err() != nil {
		return latency, err
	}
	req1.Method = http.MethodGet
	return urltest.MeasureDelay(ctx, client, req1, unified)
}

var protectCloser io.Closer

func goServeProtect(start bool) {
	if protectCloser != nil {
		protectCloser.Close()
		protectCloser = nil
	}
	if start {
		protectCloser = serveProtect(GetProtectSocketPath(), func(fd int) error {
			return intfBox.AutoDetectInterfaceControl(int32(fd))
		})
	}
}
