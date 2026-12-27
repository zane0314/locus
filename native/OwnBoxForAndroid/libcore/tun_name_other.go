//go:build !(darwin || linux)

package libcore

import "os"

func getTunnelName(fd int32) (string, error) {
	return "", os.ErrInvalid
}
