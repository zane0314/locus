// Copyright (c) Tailscale Inc & AUTHORS
// SPDX-License-Identifier: BSD-3-Clause

//go:build with_gvisor && android

package tun

import "github.com/sagernet/gvisor/pkg/tcpip/transport/tcp"

const (
	// Cap per-connection gVisor TCP buffers on Android to 4MiB RX + 2MiB TX = 6MiB
	// (down from 8MiB + 6MiB = 14MiB, -57%) while keeping high-BDP throughput headroom.
	tcpRXBufMinSize = tcp.MinBufferSize
	tcpRXBufDefSize = 256 << 10 // 256KiB
	tcpRXBufMaxSize = 4 << 20   // 4MiB

	tcpTXBufMinSize = tcp.MinBufferSize
	tcpTXBufDefSize = 256 << 10 // 256KiB
	tcpTXBufMaxSize = 2 << 20   // 2MiB
)
