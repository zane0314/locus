//go:build extra_xray && !extra_mihomo

package engines

import (
	"encoding/json"
	"errors"
	"net"
)

func initMihomo(*net.Resolver) {}

func mihomoVersion() string { return "" }

func validateMihomo(json.RawMessage) error {
	return errors.New("mihomo core is not built into this binary")
}

func startMihomo(json.RawMessage) error {
	return errors.New("mihomo core is not built into this binary")
}

func stopMihomo() {}
