//go:build !darwin

package dnsmac

import "errors"

func nativeManager() (*Manager, error) {
	return nil, errors.New("native DNS ownership is only available on macOS")
}
