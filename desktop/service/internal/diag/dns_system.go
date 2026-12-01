package diag

import (
	"net"
	"strings"
)

func parseResolvConf(text string) []net.IP {
	servers := []net.IP{}
	for _, line := range strings.Split(text, "\n") {
		if index := strings.IndexAny(line, "#;"); index >= 0 {
			line = line[:index]
		}
		fields := strings.Fields(line)
		if len(fields) >= 2 && fields[0] == "nameserver" {
			if ip := parseIP(fields[1]); ip != nil {
				servers = appendUnique(servers, ip)
			}
		}
	}
	return servers
}

func appendUnique(list []net.IP, ip net.IP) []net.IP {
	for _, existing := range list {
		if existing.Equal(ip) {
			return list
		}
	}
	return append(list, ip)
}
