//go:build extra_mihomo && !extra_xray

package engines

import (
	"encoding/json"
	"errors"
)

func initXray() {}

func xrayVersion() string { return "" }

func validateXray(json.RawMessage) error {
	return errors.New("xray core is not built into this binary")
}

func startXray(json.RawMessage) error {
	return errors.New("xray core is not built into this binary")
}

func stopXray() error { return nil }
