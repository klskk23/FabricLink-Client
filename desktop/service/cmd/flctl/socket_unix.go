//go:build !windows

package main

import "fabriclink/desktop/service/internal/ipc"

func setSocket(p string) { ipc.SocketPath = p }
