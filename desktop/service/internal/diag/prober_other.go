//go:build !linux && !darwin && !windows

package diag

func openProber(cfg proberConfig) (prober, error) {
	return nil, newError(CodeUnsupported, "ICMP is not supported on this platform")
}
