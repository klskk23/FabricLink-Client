//go:build !darwin

package service

// trustProgram: Windows relies on the pipe ACL and token checks; Linux is
// only used for tests.
func trustProgram(string) error { return nil }
