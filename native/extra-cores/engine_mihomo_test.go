//go:build !extra_xray

package engines

import "testing"

func TestMihomoVersionString(t *testing.T) {
	if got := Version("mihomo"); got == "" {
		t.Fatal("expected non-empty mihomo version")
	}
}

func TestValidateMihomoConfig(t *testing.T) {
	valid := `{"dnsServer":"127.0.0.1:1053","coreConfig":{"mode":"global","log-level":"warning","listeners":[{"name":"socks-in","type":"socks","port":10809,"listen":"127.0.0.1","udp":true,"proxy":"DIRECT"}]}}`
	if err := Validate("mihomo", valid); err != nil {
		t.Fatalf("valid mihomo config rejected: %v", err)
	}

	withDNS := `{"dnsServer":"127.0.0.1:1053","coreConfig":{"mode":"global","dns":{"enable":true},"listeners":[{"name":"socks-in","type":"socks","port":10809,"listen":"127.0.0.1","udp":true,"proxy":"DIRECT"}]}}`
	if err := Validate("mihomo", withDNS); err == nil {
		t.Fatal("mihomo config with embedded DNS enabled should fail validation")
	}

	nonLoopback := `{"dnsServer":"127.0.0.1:1053","coreConfig":{"mode":"global","listeners":[{"name":"socks-in","type":"socks","port":10809,"listen":"0.0.0.0","udp":true,"proxy":"DIRECT"}]}}`
	if err := Validate("mihomo", nonLoopback); err == nil {
		t.Fatal("mihomo config with non-loopback listener should fail validation")
	}

	withWebRtcBlock := `{"dnsServer":"127.0.0.1:1053","coreConfig":{"mode":"rule","log-level":"warning","listeners":[{"name":"socks-in","type":"socks","port":10809,"listen":"127.0.0.1","udp":true,"proxy":"DIRECT"}],"rules":["IP-CIDR,127.0.0.0/8,DIRECT,no-resolve","IP-CIDR6,::1/128,DIRECT,no-resolve","AND,((NETWORK,UDP),(DST-PORT,3478)),REJECT","AND,((NETWORK,UDP),(DST-PORT,5349)),REJECT","AND,((NETWORK,UDP),(DST-PORT,19302)),REJECT","DOMAIN-REGEX,^(stun|turn)\\.,REJECT"]}}`
	if err := Validate("mihomo", withWebRtcBlock); err != nil {
		t.Fatalf("mihomo config with WebRTC block rules rejected: %v", err)
	}
}
