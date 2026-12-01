//go:build !darwin

package service

// trustCaller: Windows relies on the pipe ACL and token checks; Linux is
// only used for tests.
func trustCaller(string) error { return nil }
