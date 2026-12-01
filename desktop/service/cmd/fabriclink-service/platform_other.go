//go:build !windows

package main

func runAsPlatformService(func(<-chan struct{}) error) bool { return false }

func adminCommand([]string) (bool, error) { return false, nil }
