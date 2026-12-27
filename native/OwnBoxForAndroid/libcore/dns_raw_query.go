//go:build unix

package libcore

import (
	"context"
	"errors"
	"os"
	"time"

	"golang.org/x/sys/unix"
)

const (
	localDNSDefaultTimeout = 5 * time.Second
	localDNSPollSlice      = 200 * time.Millisecond
)

var errLocalDNSNoUnderlyingNetwork = errors.New("local dns: missing underlying network handle")

type androidRawDNSOps struct {
	send   func(network uint64, msg []byte) (int, error)
	poll   func(fds []unix.PollFd, timeoutMs int) (int, error)
	result func(fd int, resp []byte) (int, int)
	cancel func(fd int)
}

func executeAndroidRawDNSQuery(ctx context.Context, networkHandle int64, request []byte, ops androidRawDNSOps) ([]byte, error) {
	if networkHandle <= 0 {
		return nil, errLocalDNSNoUnderlyingNetwork
	}
	if ctx == nil {
		ctx = context.Background()
	}
	if err := ctx.Err(); err != nil {
		return nil, err
	}

	fd, err := ops.send(uint64(networkHandle), request)
	if err != nil {
		return nil, err
	}
	if fd < 0 {
		return nil, unix.Errno(-fd)
	}

	deadline := time.Now().Add(localDNSDefaultTimeout)
	if ctxDeadline, ok := ctx.Deadline(); ok && ctxDeadline.Before(deadline) {
		deadline = ctxDeadline
	}

	pfds := []unix.PollFd{{Fd: int32(fd), Events: unix.POLLIN | unix.POLLERR}}
	hasCancelChan := ctx.Done() != nil

	for {
		if err := ctx.Err(); err != nil {
			ops.cancel(fd)
			return nil, err
		}
		remaining := time.Until(deadline)
		if remaining <= 0 {
			ops.cancel(fd)
			if err := ctx.Err(); err != nil {
				return nil, err
			}
			return nil, context.DeadlineExceeded
		}
		waitDuration := remaining
		if hasCancelChan && waitDuration > localDNSPollSlice {
			waitDuration = localDNSPollSlice
		}
		timeoutMs := int(waitDuration.Milliseconds())
		if timeoutMs <= 0 {
			timeoutMs = 1
		}

		pfds[0].Revents = 0
		nReady, err := ops.poll(pfds, timeoutMs)
		if err != nil {
			if errors.Is(err, unix.EINTR) {
				continue
			}
			ops.cancel(fd)
			return nil, err
		}
		if nReady > 0 {
			break
		}
	}

	response := make([]byte, 8192)
	_, n := ops.result(fd, response)
	if n < 0 {
		return nil, unix.Errno(-n)
	}
	if n == 0 {
		return nil, os.ErrInvalid
	}
	return response[:n], nil
}
