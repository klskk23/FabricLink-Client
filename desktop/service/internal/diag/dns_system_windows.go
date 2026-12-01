package diag

import (
	"errors"
	"net"
	"sort"
	"unsafe"

	"golang.org/x/sys/windows"
)

// systemDNSServers lists the DNS servers of the adapters that are up and
// have a gateway, lowest interface metric first. While the VPN is connected
// this includes the tunnel adapter's servers, as Windows itself would use.
var systemDNSServers = func() ([]net.IP, error) {
	size := uint32(15 * 1024)
	var buffer []byte
	for attempt := 0; attempt < 3; attempt++ {
		buffer = make([]byte, size)
		err := windows.GetAdaptersAddresses(windows.AF_UNSPEC,
			windows.GAA_FLAG_SKIP_ANYCAST|windows.GAA_FLAG_SKIP_MULTICAST|windows.GAA_FLAG_INCLUDE_GATEWAYS,
			0, (*windows.IpAdapterAddresses)(unsafe.Pointer(&buffer[0])), &size)
		if err == nil {
			break
		}
		if !errors.Is(err, windows.ERROR_BUFFER_OVERFLOW) || attempt == 2 {
			return nil, err
		}
	}

	type adapter struct {
		metric  uint32
		servers []net.IP
	}
	adapters := []adapter{}
	for item := (*windows.IpAdapterAddresses)(unsafe.Pointer(&buffer[0])); item != nil; item = item.Next {
		if item.OperStatus != windows.IfOperStatusUp || item.FirstGatewayAddress == nil {
			continue
		}
		entry := adapter{metric: item.Ipv4Metric}
		for server := item.FirstDnsServerAddress; server != nil; server = server.Next {
			ip := server.Address.IP()
			// fec0:0:0:ffff::1-3 are Windows' placeholders for "not configured".
			if ip == nil || ip.To4() == nil && ip[0] == 0xfe && ip[1]&0xc0 == 0xc0 {
				continue
			}
			entry.servers = append(entry.servers, ip)
		}
		if len(entry.servers) > 0 {
			adapters = append(adapters, entry)
		}
	}
	sort.SliceStable(adapters, func(i, j int) bool { return adapters[i].metric < adapters[j].metric })
	servers := []net.IP{}
	for _, entry := range adapters {
		for _, ip := range entry.servers {
			servers = appendUnique(servers, ip)
		}
	}
	return servers, nil
}
