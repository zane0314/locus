package dialer

import (
	"context"
	"errors"
	"net"
	"net/netip"
	"time"

	M "github.com/sagernet/sing/common/metadata"
	N "github.com/sagernet/sing/common/network"
)

// tcpConcurrentStagger is the Happy Eyeballs stagger delay between consecutive
// candidate TCP addresses so healthy first-address dials do not open redundant sockets.
var tcpConcurrentStagger = 250 * time.Millisecond

func dialConcurrentTCP(ctx context.Context, dialer N.Dialer, network string, destination M.Socksaddr, addresses []netip.Addr) (net.Conn, error) {
	if len(addresses) == 0 {
		return nil, net.ErrClosed
	}
	if len(addresses) == 1 {
		return dialer.DialContext(ctx, network, M.SocksaddrFrom(addresses[0], destination.Port))
	}
	ctx, cancel := context.WithCancel(ctx)
	defer cancel()
	type result struct {
		conn net.Conn
		err  error
	}
	results := make(chan result)
	returned := make(chan struct{})
	defer close(returned)

	launched := 0
	launchNext := func() {
		addr := addresses[launched]
		launched++
		go func(address netip.Addr) {
			conn, err := dialer.DialContext(ctx, network, M.SocksaddrFrom(address, destination.Port))
			select {
			case results <- result{conn, err}:
			case <-returned:
				if conn != nil {
					_ = conn.Close()
				}
			}
		}(addr)
	}

	launchNext()
	stagger := tcpConcurrentStagger
	var timer *time.Timer
	var timerC <-chan time.Time
	resetTimer := func() {
		if launched >= len(addresses) {
			if timer != nil {
				timer.Stop()
			}
			timerC = nil
			return
		}
		if stagger <= 0 {
			launchNext()
			return
		}
		if timer == nil {
			timer = time.NewTimer(stagger)
		} else {
			if !timer.Stop() {
				select {
				case <-timer.C:
				default:
				}
			}
			timer.Reset(stagger)
		}
		timerC = timer.C
	}
	defer func() {
		if timer != nil {
			timer.Stop()
		}
	}()
	for stagger <= 0 && launched < len(addresses) {
		launchNext()
	}
	if stagger > 0 && launched < len(addresses) {
		resetTimer()
	}

	var errs []error
	finished := 0
	for finished < len(addresses) {
		select {
		case res := <-results:
			finished++
			if res.err == nil {
				return res.conn, nil
			}
			if res.conn != nil {
				_ = res.conn.Close()
			}
			errs = append(errs, res.err)
			// Fast-fail triggers the next candidate immediately instead of waiting out the stagger window.
			if launched < len(addresses) && finished == launched {
				launchNext()
				resetTimer()
			}
		case <-timerC:
			if launched < len(addresses) {
				launchNext()
				resetTimer()
			} else {
				timerC = nil
			}
		case <-ctx.Done():
			return nil, ctx.Err()
		}
	}
	if len(errs) == 0 {
		return nil, net.ErrClosed
	}
	return nil, errors.Join(errs...)
}

type parallelNetworkTCPDialer struct {
	ParallelNetworkDialer
	strategy func(context.Context, string, M.Socksaddr) (net.Conn, error)
}

func (d parallelNetworkTCPDialer) DialContext(ctx context.Context, network string, destination M.Socksaddr) (net.Conn, error) {
	return d.strategy(ctx, network, destination)
}
