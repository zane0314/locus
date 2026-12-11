//go:build with_gvisor && android

package tun

import (
	"testing"

	"github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"
)

func TestAndroidGVisorTCPBufferCaps(t *testing.T) {
	if tcpRXBufMinSize != tcp.MinBufferSize || tcpTXBufMinSize != tcp.MinBufferSize {
		t.Fatalf("min buffer size must equal tcp.MinBufferSize: rx=%d tx=%d", tcpRXBufMinSize, tcpTXBufMinSize)
	}
	if tcpRXBufDefSize != 256<<10 || tcpTXBufDefSize != 256<<10 {
		t.Fatalf("default buffer sizes must be 256KiB: rx=%d tx=%d", tcpRXBufDefSize, tcpTXBufDefSize)
	}
	if tcpRXBufMaxSize != 4<<20 || tcpTXBufMaxSize != 2<<20 {
		t.Fatalf("max buffer sizes must be 4MiB RX / 2MiB TX: rx=%d tx=%d", tcpRXBufMaxSize, tcpTXBufMaxSize)
	}
}
