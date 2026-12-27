package option

import "github.com/sagernet/sing/common/json/badoption"

type SelectorOutboundOptions struct {
	RestoreCache              *bool    `json:"restore_cache,omitempty"`
	Outbounds                 []string `json:"outbounds" reference:"outbound"`
	Default                   string   `json:"default,omitempty" reference:"outbound"`
	InterruptExistConnections bool     `json:"interrupt_exist_connections,omitempty"`
}

type URLTestOutboundOptions struct {
	ManagedTest               bool               `json:"managed_test,omitempty"`
	Outbounds                 []string           `json:"outbounds" reference:"outbound"`
	URL                       string             `json:"url,omitempty"`
	Interval                  badoption.Duration `json:"interval,omitempty"`
	Tolerance                 uint16             `json:"tolerance,omitempty"`
	IdleTimeout               badoption.Duration `json:"idle_timeout,omitempty"`
	Timeout                   badoption.Duration `json:"timeout,omitempty"`
	Concurrency               int                `json:"concurrency,omitempty"`
	InterruptExistConnections bool               `json:"interrupt_exist_connections,omitempty"`
}
