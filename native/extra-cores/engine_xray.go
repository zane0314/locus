//go:build !extra_mihomo

package engines

import (
	"encoding/json"
	"errors"

	libxray "github.com/xtls/libxray/xray"
	xraycore "github.com/xtls/xray-core/core"
	_ "github.com/xtls/xray-core/main/distro/all"
	xrayinternet "github.com/xtls/xray-core/transport/internet"
)

func initXray() {
	_ = xrayinternet.RegisterDialerController(control)
}

func xrayVersion() string {
	return xraycore.Version()
}

type xrayInboundCheck struct {
	Listen   string `json:"listen"`
	Port     int    `json:"port"`
	Protocol string `json:"protocol"`
	Settings struct {
		UDP bool   `json:"udp"`
		IP  string `json:"ip"`
	} `json:"settings"`
}

type xrayConfigCheck struct {
	Inbounds []xrayInboundCheck `json:"inbounds"`
}

func checkXray(raw json.RawMessage) error {
	var cfg xrayConfigCheck
	if err := json.Unmarshal(raw, &cfg); err != nil {
		return err
	}
	if len(cfg.Inbounds) == 0 {
		return errors.New("missing SOCKS listeners")
	}
	for _, in := range cfg.Inbounds {
		if in.Protocol != "socks" || !in.Settings.UDP || !isLoopbackHost(in.Listen) || in.Port < 1 || in.Port > 65535 {
			return errors.New("only loopback SOCKS listeners with UDP are supported")
		}
		if in.Settings.IP != "" && !isLoopbackHost(in.Settings.IP) {
			return errors.New("SOCKS UDP must bind loopback")
		}
	}
	return nil
}

func validateXray(raw json.RawMessage) error {
	if err := checkXray(raw); err != nil {
		return err
	}
	return libxray.TestXray(string(raw))
}

func startXray(raw json.RawMessage) error {
	if err := checkXray(raw); err != nil {
		return err
	}
	adapted, adapter, err := prepareSocksAdapter(raw)
	if err != nil {
		return err
	}
	if err := libxray.RunXray(string(adapted)); err != nil {
		adapter.close()
		return err
	}
	adapter.start()
	socks = adapter
	return nil
}

func stopXray() error {
	return libxray.StopXray()
}
