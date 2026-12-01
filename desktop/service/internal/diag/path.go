package diag

import (
	"context"
	"net"
	"strings"
	"sync"
	"time"
)

// Tunnel is the part of a connected VPN tunnel diagnostics uses.
type Tunnel struct {
	NodeID       string
	Interface    string
	TunnelIP     string   // this computer's address in the tunnel
	Remote       []string // VPN server hosts or addresses, the one in use first
	RouteGateway string
	DNSServers   []string // pushed DNS servers
	Routes       []string // pushed routes, CIDR
}

var (
	tunnelLock   sync.Mutex
	tunnelSource func() []Tunnel
)

// SetTunnelSource sets the function that lists the connected tunnels.
// Without one, diagnostics behave as if no VPN were connected.
func SetTunnelSource(source func() []Tunnel) {
	tunnelLock.Lock()
	tunnelSource = source
	tunnelLock.Unlock()
}

func tunnels() []Tunnel {
	tunnelLock.Lock()
	source := tunnelSource
	tunnelLock.Unlock()
	if source == nil {
		return nil
	}
	return source()
}

// Interface is a network interface and its addresses.
type Interface struct {
	Name  string
	Index int
	Addrs []net.IP
}

// interfaces is replaced in tests.
var interfaces = func() ([]Interface, error) {
	system, err := net.Interfaces()
	if err != nil {
		return nil, err
	}
	list := []Interface{}
	for _, iface := range system {
		item := Interface{Name: iface.Name, Index: iface.Index}
		addrs, _ := iface.Addrs()
		for _, addr := range addrs {
			if prefix, ok := addr.(*net.IPNet); ok {
				item.Addrs = append(item.Addrs, prefix.IP)
			}
		}
		list = append(list, item)
	}
	return list, nil
}

// binding pins a socket to a local interface (force_local).
type binding struct {
	Interface string
	Index     int
	Source    net.IP // an address of Interface in the target's family
}

// routeSource asks the kernel which source address it would use for dst,
// honouring the binding. Connecting a UDP socket sends no packet. Tests
// replace it.
var routeSource = func(dst net.IP, bind *binding) (net.IP, error) {
	dialer := net.Dialer{Timeout: time.Second, Control: bindControl(bind, dst.To4() == nil)}
	if bind != nil && bind.Source != nil {
		dialer.LocalAddr = &net.UDPAddr{IP: bind.Source}
	}
	conn, err := dialer.DialContext(context.Background(), "udp", net.JoinHostPort(dst.String(), "53"))
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	return conn.LocalAddr().(*net.UDPAddr).IP, nil
}

func sameFamily(a, b net.IP) bool { return (a.To4() == nil) == (b.To4() == nil) }

func interfaceOf(list []Interface, ip net.IP) *Interface {
	for i := range list {
		for _, addr := range list[i].Addrs {
			if addr.Equal(ip) {
				return &list[i]
			}
		}
	}
	return nil
}

// classify decides whether traffic leaving through iface with source src
// goes through a VPN tunnel.
func classify(src net.IP, iface *Interface, list []Tunnel) (kind, nodeID string) {
	for _, tunnel := range list {
		if iface != nil && tunnel.Interface != "" && strings.EqualFold(iface.Name, tunnel.Interface) {
			return PathTunnel, tunnel.NodeID
		}
		if client := net.ParseIP(tunnel.TunnelIP); client != nil && src != nil && client.Equal(src) {
			return PathTunnel, tunnel.NodeID
		}
	}
	return PathLocal, ""
}

// serverIP returns the first VPN server address of a tunnel.
func serverIP(tunnel Tunnel) net.IP {
	for _, remote := range tunnel.Remote {
		if ip := parseIP(remote); ip != nil {
			return ip
		}
	}
	return nil
}

// localBinding finds the local interface that carries the VPN itself: the
// route to a connected server, which stays outside the tunnel.
func localBinding(dst net.IP) (*binding, string) {
	list, err := interfaces()
	if err != nil {
		return nil, "the network interfaces could not be read"
	}
	active := tunnels()
	for _, tunnel := range active {
		server := serverIP(tunnel)
		if server == nil {
			continue
		}
		src, err := routeSource(server, nil)
		if err != nil {
			continue
		}
		iface := interfaceOf(list, src)
		if iface == nil {
			continue
		}
		if kind, _ := classify(src, iface, active); kind == PathTunnel {
			continue
		}
		bind := &binding{Interface: iface.Name, Index: iface.Index}
		for _, addr := range iface.Addrs {
			if sameFamily(addr, dst) && (dst.To4() != nil || !addr.IsLinkLocalUnicast()) {
				bind.Source = addr
				break
			}
		}
		if bind.Source == nil {
			return nil, "the local interface " + iface.Name + " has no address of the target's family"
		}
		return bind, ""
	}
	if len(active) == 0 {
		return nil, "no VPN is connected, so traffic already uses the local network"
	}
	return nil, "the local interface used by the VPN could not be determined"
}

// detectPath reports the path to dst and, for force_local, the binding the
// probe must use.
func detectPath(dst net.IP, forceLocal bool) (Path, *binding) {
	path := Path{Kind: PathUnknown}
	var bind *binding
	if forceLocal {
		bind, path.Note = localBinding(dst)
	}
	src, err := routeSource(dst, bind)
	if err != nil {
		if path.Note == "" {
			path.Note = "no route to " + dst.String()
		}
		return path, bind
	}
	path.Source = src.String()
	list, _ := interfaces()
	iface := interfaceOf(list, src)
	if iface != nil {
		path.Interface = iface.Name
	}
	path.Kind, path.NodeID = classify(src, iface, tunnels())
	if bind != nil {
		path.Forced = true
		if path.Kind == PathTunnel {
			path.Note = "the system still routed this traffic through the VPN"
		}
	}
	return path, bind
}
