package engines

import (
	"bytes"
	"context"
	"encoding/json"
	"errors"
	"io"
	"net"
	"runtime/debug"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
)

type activeState struct {
	protect   func(int) bool
	dnsServer string
}

type envelope struct {
	DNSServer  string          `json:"dnsServer"`
	CoreConfig json.RawMessage `json:"coreConfig"`
}

var (
	initOnce sync.Once
	mu       sync.Mutex
	active   atomic.Pointer[activeState]
	dnsRes   *net.Resolver

	runningKind string
	used        bool
	socks       *socksAdapter
)

const extraCoreMemoryLimitBytes int64 = 96 * 1024 * 1024

func initialize() {
	initOnce.Do(func() {
		// Keep default GOGC=100 while capping extra-core heap growth at 96 MiB soft limit.
		debug.SetMemoryLimit(extraCoreMemoryLimitBytes)

		r := &net.Resolver{
			PreferGo: true,
			Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
				st := active.Load()
				if st == nil || st.dnsServer == "" {
					return nil, errors.New("extra core stopped")
				}
				var d net.Dialer
				return d.DialContext(ctx, network, st.dnsServer)
			},
		}
		net.DefaultResolver = r
		dnsRes = r

		initXray()
		initMihomo(r)
	})
}

func control(network, address string, c syscall.RawConn) error {
	st := active.Load()
	if st == nil {
		return errors.New("extra core stopped")
	}
	if address == st.dnsServer {
		return nil
	}
	var ok bool
	if err := c.Control(func(fd uintptr) {
		ok = st.protect(int(fd))
	}); err != nil {
		return err
	}
	if !ok {
		return errors.New("socket protection failed")
	}
	return nil
}

func parse(raw string) (*envelope, error) {
	dec := json.NewDecoder(strings.NewReader(raw))
	dec.DisallowUnknownFields()
	var env envelope
	if err := dec.Decode(&env); err != nil {
		return nil, err
	}
	var trailing any
	if err := dec.Decode(&trailing); err != io.EOF {
		return nil, errors.New("unexpected trailing JSON")
	}
	host, portStr, err := net.SplitHostPort(env.DNSServer)
	if err != nil || host != "127.0.0.1" {
		return nil, errors.New("dnsServer must be 127.0.0.1:port")
	}
	port, err := strconv.Atoi(portStr)
	if err != nil || port < 1 || port > 65535 {
		return nil, errors.New("invalid dnsServer port")
	}
	trimmed := bytes.TrimSpace(env.CoreConfig)
	if len(trimmed) == 0 || bytes.Equal(trimmed, []byte("null")) {
		return nil, errors.New("missing coreConfig")
	}
	env.CoreConfig = trimmed
	return &env, nil
}

func Version(kind string) string {
	switch kind {
	case "xray":
		return xrayVersion()
	case "mihomo":
		return mihomoVersion()
	default:
		return ""
	}
}

func Validate(kind, rawConfig string) error {
	mu.Lock()
	defer mu.Unlock()
	initialize()
	if runningKind != "" {
		return errors.New("core already running")
	}
	env, err := parse(rawConfig)
	if err != nil {
		return err
	}
	switch kind {
	case "xray":
		return validateXray(env.CoreConfig)
	case "mihomo":
		return validateMihomo(env.CoreConfig)
	default:
		return errors.New("unknown core")
	}
}

func Start(kind, rawConfig string, protect func(int) bool) error {
	mu.Lock()
	defer mu.Unlock()
	initialize()
	if protect == nil {
		return errors.New("protector is required")
	}
	if runningKind != "" {
		return errors.New("core already running")
	}
	if used {
		return errors.New("a fresh process is required after start or startup failure")
	}
	if kind != "xray" && kind != "mihomo" {
		return errors.New("unknown core")
	}
	env, err := parse(rawConfig)
	if err != nil {
		return err
	}
	used = true
	active.Store(&activeState{
		protect:   protect,
		dnsServer: env.DNSServer,
	})

	switch kind {
	case "xray":
		if err := startXray(env.CoreConfig); err != nil {
			active.Store(nil)
			return err
		}
		runningKind = "xray"
		return nil
	case "mihomo":
		if err := startMihomo(env.CoreConfig); err != nil {
			active.Store(nil)
			return err
		}
		runningKind = "mihomo"
		return nil
	default:
		active.Store(nil)
		return errors.New("unknown core")
	}
}

func Stop() error {
	mu.Lock()
	defer mu.Unlock()

	var firstErr error
	if socks != nil {
		socks.close()
		socks = nil
	}
	kind := runningKind
	runningKind = ""

	switch kind {
	case "xray":
		if err := stopXray(); err != nil && firstErr == nil {
			firstErr = err
		}
	case "mihomo":
		stopMihomo()
	}
	active.Store(nil)
	return firstErr
}

func isLoopbackHost(host string) bool {
	ip := net.ParseIP(host)
	return ip != nil && ip.IsLoopback()
}
