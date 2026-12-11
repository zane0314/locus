//go:build !extra_mihomo

package engines

import "testing"

func TestXrayVersionString(t *testing.T) {
	if got := Version("xray"); got != "26.11.9" {
		t.Fatalf("unexpected xray version: %q", got)
	}
}

func TestValidateXrayConfig(t *testing.T) {
	valid := `{"dnsServer":"127.0.0.1:1053","coreConfig":{"log":{"loglevel":"warning"},"inbounds":[{"tag":"socks-in","listen":"127.0.0.1","port":10808,"protocol":"socks","settings":{"udp":true,"ip":"127.0.0.1"}}],"outbounds":[{"tag":"direct","protocol":"freedom"}]}}`
	if err := Validate("xray", valid); err != nil {
		t.Fatalf("valid xray config rejected: %v", err)
	}

	nonLoopback := `{"dnsServer":"127.0.0.1:1053","coreConfig":{"inbounds":[{"tag":"socks-in","listen":"0.0.0.0","port":10808,"protocol":"socks","settings":{"udp":true}}],"outbounds":[{"tag":"direct","protocol":"freedom"}]}}`
	if err := Validate("xray", nonLoopback); err == nil {
		t.Fatal("non-loopback xray listener should fail validation")
	}

	noUDP := `{"dnsServer":"127.0.0.1:1053","coreConfig":{"inbounds":[{"tag":"socks-in","listen":"127.0.0.1","port":10808,"protocol":"socks","settings":{"udp":false}}],"outbounds":[{"tag":"direct","protocol":"freedom"}]}}`
	if err := Validate("xray", noUDP); err == nil {
		t.Fatal("xray listener without UDP should fail validation")
	}
}

func TestValidateXrayConfigWithWebRtcBlockRules(t *testing.T) {
	withWebRtcBlock := `{"dnsServer":"127.0.0.1:1053","coreConfig":{"log":{"loglevel":"warning"},"inbounds":[{"tag":"socks-in","listen":"127.0.0.1","port":10808,"protocol":"socks","settings":{"udp":true,"ip":"127.0.0.1"}}],"outbounds":[{"tag":"node-1","protocol":"freedom"},{"tag":"direct","protocol":"freedom"},{"tag":"block","protocol":"blackhole"}],"routing":{"rules":[{"type":"field","ip":["127.0.0.0/8","::1/128"],"outboundTag":"direct"},{"type":"field","network":"udp","port":"3478,5349,19302","outboundTag":"block"},{"type":"field","domain":["regexp:^(stun|turn)\\."],"outboundTag":"block"},{"type":"field","inboundTag":["socks-in"],"outboundTag":"node-1"}]}}}`
	if err := Validate("xray", withWebRtcBlock); err != nil {
		t.Fatalf("xray config with WebRTC block rules rejected: %v", err)
	}
}
