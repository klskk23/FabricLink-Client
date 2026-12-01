package diag

import (
	"context"
	"errors"
	"net"
	"regexp"
	"strings"
)

const (
	FamilyAuto = "auto"
	FamilyIPv4 = "ipv4"
	FamilyIPv6 = "ipv6"
)

var hostPattern = regexp.MustCompile(`^[A-Za-z0-9_](?:[A-Za-z0-9_.-]*[A-Za-z0-9_])?\.?$`)

// normalizeTarget accepts an IP literal (IPv6 optionally in brackets or with
// a zone) or a host name, and returns it trimmed.
func normalizeTarget(target string) (string, error) {
	target = strings.TrimSpace(target)
	if strings.HasPrefix(target, "[") && strings.HasSuffix(target, "]") {
		target = target[1 : len(target)-1]
	}
	if target == "" {
		return "", newError(CodeInvalidTarget, "target is empty")
	}
	if len(target) > MaxTargetLength {
		return "", newError(CodeInvalidTarget, "target is longer than %d characters", MaxTargetLength)
	}
	if ip := parseIP(target); ip != nil {
		return target, nil
	}
	if !hostPattern.MatchString(target) || strings.Contains(target, "..") {
		return "", newError(CodeInvalidTarget, "%q is not a host name or IP address", target)
	}
	for _, label := range strings.Split(strings.TrimSuffix(target, "."), ".") {
		if len(label) > 63 {
			return "", newError(CodeInvalidTarget, "a label of %q is longer than 63 characters", target)
		}
	}
	return target, nil
}

// parseIP parses an IP literal, ignoring an IPv6 zone ("fe80::1%en0").
func parseIP(value string) net.IP {
	if index := strings.IndexByte(value, '%'); index > 0 && strings.Contains(value, ":") {
		value = value[:index]
	}
	return net.ParseIP(value)
}

func validFamily(family string) (string, error) {
	switch family {
	case "", FamilyAuto:
		return FamilyAuto, nil
	case FamilyIPv4, FamilyIPv6:
		return family, nil
	}
	return "", newError(CodeInvalidRequest, "family must be auto, ipv4 or ipv6")
}

// Resolver looks up host addresses; tests replace it.
type Resolver interface {
	LookupIPAddr(ctx context.Context, host string) ([]net.IPAddr, error)
}

var systemResolver Resolver = net.DefaultResolver

// resolveTarget returns the address to probe. "auto" prefers IPv4, as the
// system ping commands did.
func resolveTarget(ctx context.Context, target, family string) (net.IP, error) {
	if ip := parseIP(target); ip != nil {
		if family == FamilyIPv4 && ip.To4() == nil || family == FamilyIPv6 && ip.To4() != nil {
			return nil, newError(CodeNoAddress, "%s is not an %s address", target, family)
		}
		return ip, nil
	}
	ctx, cancel := context.WithTimeout(ctx, ResolveTimeout)
	defer cancel()
	addrs, err := systemResolver.LookupIPAddr(ctx, target)
	if err != nil {
		var dnsErr *net.DNSError
		switch {
		case errors.As(err, &dnsErr) && dnsErr.IsNotFound:
			return nil, newError(CodeNotFound, "%s does not resolve", target)
		case errors.As(err, &dnsErr) && dnsErr.IsTimeout, errors.Is(err, context.DeadlineExceeded):
			return nil, newError(CodeDNSTimeout, "resolving %s timed out", target)
		case errors.Is(err, context.Canceled):
			return nil, err
		}
		return nil, newError(CodeDNSError, "resolving %s failed: %v", target, err)
	}
	var v4, v6 net.IP
	for _, addr := range addrs {
		if addr.IP.To4() != nil {
			if v4 == nil {
				v4 = addr.IP.To4()
			}
		} else if v6 == nil {
			v6 = addr.IP
		}
	}
	switch {
	case family == FamilyIPv4 && v4 != nil, family == FamilyAuto && v4 != nil:
		return v4, nil
	case family == FamilyIPv6 && v6 != nil, family == FamilyAuto && v6 != nil:
		return v6, nil
	}
	return nil, newError(CodeNoAddress, "%s has no %s address", target, map[string]string{
		FamilyAuto: "IP", FamilyIPv4: "IPv4", FamilyIPv6: "IPv6"}[family])
}
