//go:build !extra_xray

package engines

import (
	"context"
	"encoding/json"
	"errors"
	"fmt"
	"net"
	"net/netip"
	"strconv"
	"strings"

	"github.com/metacubex/mihomo/component/dialer"
	"github.com/metacubex/mihomo/component/resolver"
	"github.com/metacubex/mihomo/config"
	mihomoConst "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/hub/executor"
	mihomoInbound "github.com/metacubex/mihomo/listener/inbound"
	"github.com/metacubex/mihomo/tunnel/statistic"
	miekgdns "github.com/miekg/dns"
)

func initMihomo(r *net.Resolver) {
	pr := protectedResolver{resolver: r}
	resolver.DefaultResolver = pr
	resolver.ProxyServerHostResolver = pr
	resolver.DirectHostResolver = pr
	resolver.DisableIPv6 = false

	dialer.DefaultSocketHook = control
}

func mihomoVersion() string {
	if mihomoConst.Version != "" && mihomoConst.Version != "unknown version" {
		return mihomoConst.Version
	}
	return "v1.19.34"
}

type protectedResolver struct {
	resolver *net.Resolver
}

func (p protectedResolver) lookup(ctx context.Context, network, host string) ([]netip.Addr, error) {
	if active.Load() == nil {
		return nil, errors.New("extra core stopped")
	}
	ips, err := p.resolver.LookupNetIP(ctx, network, host)
	if err != nil {
		return nil, err
	}
	out := make([]netip.Addr, 0, len(ips))
	for _, ip := range ips {
		out = append(out, ip.Unmap())
	}
	return out, nil
}

func (p protectedResolver) LookupIP(ctx context.Context, host string) ([]netip.Addr, error) {
	return p.lookup(ctx, "ip", host)
}

func (p protectedResolver) LookupIPv4(ctx context.Context, host string) ([]netip.Addr, error) {
	return p.lookup(ctx, "ip4", host)
}

func (p protectedResolver) LookupIPv6(ctx context.Context, host string) ([]netip.Addr, error) {
	return p.lookup(ctx, "ip6", host)
}

func (p protectedResolver) ResolveECH(ctx context.Context, host string) ([]byte, error) {
	return nil, errors.New("ECH lookup is not supported")
}

func (p protectedResolver) ExchangeContext(ctx context.Context, m *miekgdns.Msg) (*miekgdns.Msg, error) {
	st := active.Load()
	if st == nil || st.dnsServer == "" {
		return nil, errors.New("extra core stopped")
	}
	udpClient := &miekgdns.Client{Net: "udp"}
	resp, _, err := udpClient.ExchangeContext(ctx, m, st.dnsServer)
	if err != nil || (resp != nil && resp.Truncated) {
		tcpClient := &miekgdns.Client{Net: "tcp"}
		tcpResp, _, tcpErr := tcpClient.ExchangeContext(ctx, m, st.dnsServer)
		if tcpErr == nil {
			return tcpResp, nil
		}
		if err != nil {
			return nil, err
		}
	}
	return resp, nil
}

// Invalid reports whether this resolver is active (mihomo's Resolver.Invalid returns true when usable).
func (p protectedResolver) Invalid() bool { return true }

func (p protectedResolver) ClearCache() {}

func (p protectedResolver) ResetConnection() {}

func prepareMihomo(raw json.RawMessage) (*config.Config, error) {
	cfg, err := config.Parse(raw)
	if err != nil {
		return nil, err
	}
	if len(cfg.Listeners) == 0 {
		return nil, errors.New("missing SOCKS listeners")
	}
	if cfg.General != nil && (cfg.General.Port != 0 || cfg.General.SocksPort != 0 || cfg.General.RedirPort != 0 || cfg.General.TProxyPort != 0 || cfg.General.MixedPort != 0 || cfg.General.Tun.Enable) {
		return nil, errors.New("only explicit SOCKS listeners and parent DNS are supported")
	}
	if cfg.Controller != nil && (cfg.Controller.ExternalController != "" || cfg.Controller.ExternalControllerTLS != "" || cfg.Controller.ExternalControllerUnix != "") {
		return nil, errors.New("only explicit SOCKS listeners and parent DNS are supported")
	}
	if cfg.DNS != nil && cfg.DNS.Enable {
		return nil, errors.New("only explicit SOCKS listeners and parent DNS are supported")
	}
	for name, ln := range cfg.Listeners {
		socksLn, ok := ln.(*mihomoInbound.Socks)
		if !ok {
			return nil, errors.New("only SOCKS listeners with UDP are supported")
		}
		socksOpt, ok := socksLn.Config().(*mihomoInbound.SocksOption)
		if !ok || socksOpt == nil || !socksOpt.UDP {
			return nil, errors.New("only SOCKS listeners with UDP are supported")
		}
		rawAddr := ln.RawAddress()
		if rawAddr == "" {
			return nil, fmt.Errorf("listener %s must bind loopback", name)
		}
		for _, part := range strings.Split(rawAddr, ",") {
			host, portStr, err := net.SplitHostPort(strings.TrimSpace(part))
			if err != nil || !isLoopbackHost(host) {
				return nil, fmt.Errorf("listener %s must bind loopback", name)
			}
			port, err := strconv.Atoi(portStr)
			if err != nil || port < 1 || port > 65535 {
				return nil, fmt.Errorf("listener %s must bind loopback", name)
			}
		}
	}
	return cfg, nil
}

func validateMihomo(raw json.RawMessage) error {
	_, err := prepareMihomo(raw)
	return err
}

func startMihomo(raw json.RawMessage) error {
	cfg, err := prepareMihomo(raw)
	if err != nil {
		return err
	}
	executor.ApplyConfig(cfg, true)
	return nil
}

func stopMihomo() {
	executor.Shutdown()
	statistic.DefaultManager.Range(func(c statistic.Tracker) bool {
		_ = c.Close()
		return true
	})
}
