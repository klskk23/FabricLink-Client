//go:build !darwin

package main

import "fabriclink/desktop/service/internal/tunnel"

// startDNS: only macOS needs the service to manage system DNS.
func startDNS() (tunnel.LaunchHooks, func()) { return nil, func() {} }
