package tunnel

import (
	"net"
	"strings"
)

// Info describes the established tunnel for diagnostics (path detection,
// tunnel DNS). It is internal to the service and not sent to non-owners.
type Info struct {
	NodeID       string
	Interface    string
	TunnelIP     string
	Remote       string   // server address in use
	RouteGateway string   // pushed route-gateway (or ifconfig peer)
	DNSServers   []string // pushed DNS servers
	Routes       []string // pushed IPv4 routes, CIDR
	RedirectGW   bool     // the server pushed redirect-gateway (full tunnel)
}

// Tunnel returns the current tunnel, or nil unless connected.
func (m *Manager) Tunnel() *Info {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.sess == nil || m.st.State != Connected {
		return nil
	}
	i := m.info
	i.Interface, i.TunnelIP = m.st.Interface, m.st.TunnelIP
	if m.st.Node != nil {
		i.NodeID = m.st.Node.ID
	}
	i.DNSServers = append([]string(nil), i.DNSServers...)
	i.Routes = append([]string(nil), i.Routes...)
	return &i
}

// parsePushReply reads the options of a "PUSH_REPLY,..." control message.
func parsePushReply(line string) (Info, bool) {
	i := strings.Index(line, "PUSH_REPLY,")
	if i < 0 {
		return Info{}, false
	}
	body := strings.TrimRight(line[i+len("PUSH_REPLY,"):], "' ")
	var info Info
	for _, opt := range strings.Split(body, ",") {
		f := strings.Fields(opt)
		if len(f) == 0 {
			continue
		}
		switch {
		case f[0] == "dhcp-option" && len(f) >= 3 && (f[1] == "DNS" || f[1] == "DNS6"):
			info.DNSServers = append(info.DNSServers, f[2])
		case f[0] == "dns" && len(f) >= 5 && f[1] == "server" && f[3] == "address":
			info.DNSServers = append(info.DNSServers, f[4:]...)
		case f[0] == "route" && len(f) >= 2:
			mask := "255.255.255.255"
			if len(f) >= 3 {
				mask = f[2]
			}
			if ip, m := net.ParseIP(f[1]).To4(), net.ParseIP(mask).To4(); ip != nil && m != nil {
				n := net.IPNet{IP: ip.Mask(net.IPMask(m)), Mask: net.IPMask(m)}
				info.Routes = append(info.Routes, n.String())
			}
		case f[0] == "route-gateway" && len(f) >= 2:
			info.RouteGateway = f[1]
		case f[0] == "ifconfig" && len(f) >= 3 && info.RouteGateway == "":
			// net30/p2p: the peer address is the gateway.
			if net.ParseIP(f[2]) != nil && !strings.HasPrefix(f[2], "255.") {
				info.RouteGateway = f[2]
			}
		case f[0] == "redirect-gateway":
			info.RedirectGW = true
		}
	}
	return info, true
}
