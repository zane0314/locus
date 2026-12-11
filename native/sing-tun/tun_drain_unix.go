//go:build unix

package tun

import (
	"io"
	"syscall"

	"golang.org/x/sys/unix"
)

const defaultDrainBatchSize = 32

// rawConnDrainer reuses a single bound RawConn.Read callback so non-blocking
// batch draining performs zero heap allocations per batch.
// Caller must serialize concurrent calls (e.g. via NativeTun.readAccess).
type rawConnDrainer struct {
	rawConn syscall.RawConn
	readFn  func(uintptr) bool
	buffers [][]byte
	readN   []int
	limit   int
	count   int
	readErr error
}

func newRawConnDrainer(rawConn syscall.RawConn) *rawConnDrainer {
	d := &rawConnDrainer{rawConn: rawConn}
	d.readFn = d.readCallback
	return d
}

func (d *rawConnDrainer) readCallback(fd uintptr) bool {
	for d.count < d.limit {
		n, err := unix.Read(int(fd), d.buffers[d.count])
		if err != nil {
			if err == unix.EINTR {
				continue
			}
			if err == unix.EAGAIN || err == unix.EWOULDBLOCK {
				if d.count == 0 {
					return false
				}
				return true
			}
			d.readErr = err
			return true
		}
		if n == 0 {
			d.readErr = io.EOF
			return true
		}
		d.readN[d.count] = n
		d.count++
	}
	return true
}

// Drain blocks via rawConn.Read until at least one packet is ready, then drains
// up to min(len(buffers), len(readN)) queued packets with non-blocking unix.Read
// calls. Caller must ensure the underlying fd is in non-blocking mode (O_NONBLOCK).
func (d *rawConnDrainer) Drain(buffers [][]byte, readN []int) (int, error) {
	limit := min(len(buffers), len(readN))
	if limit <= 0 {
		return 0, nil
	}
	d.buffers = buffers
	d.readN = readN
	d.limit = limit
	d.count = 0
	d.readErr = nil
	controlErr := d.rawConn.Read(d.readFn)
	count := d.count
	readErr := d.readErr
	d.buffers = nil
	d.readN = nil
	if controlErr != nil {
		return count, controlErr
	}
	return count, readErr
}
