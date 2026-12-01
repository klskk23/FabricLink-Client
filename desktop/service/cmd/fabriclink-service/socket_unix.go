//go:build !windows

package main

import (
	"os"

	"fabriclink/desktop/service/internal/ipc"
)

func init() {
	if p := os.Getenv("FABRICLINK_SOCKET"); p != "" {
		ipc.SocketPath = p
	}
}
