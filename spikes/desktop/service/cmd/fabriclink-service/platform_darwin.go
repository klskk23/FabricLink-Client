package main

import "fabriclink/spikes/desktop/internal/dnshook"

func runAsPlatformService(func() error) bool { return false }

func dnsHook(phase string) error { return dnshook.Run(phase) }
