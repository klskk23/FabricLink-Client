package diag

import (
	"net"
	"strings"
)

const (
	TargetVPNServer    = "vpn_server"
	TargetTunnelDNS    = "tunnel_dns"
	TargetRouteGateway = "route_gateway"
	TargetRoute        = "route"

	maxServerTargets = 3
	maxRouteTargets  = 8
)

// QuickTarget is a suggestion for the toolbox's target field.
type QuickTarget struct {
	Kind   string `json:"kind"`
	Target string `json:"target"`
	Label  string `json:"label,omitempty"` // e.g. the routed network for "route"
	NodeID string `json:"node_id"`
}

type TargetsResponse struct {
	Targets []QuickTarget `json:"targets"`
}

// QuickTargets lists, for each connected tunnel, its VPN server, the pushed
// DNS servers, the route gateway and one address in each pushed network (its
// first host).
func QuickTargets() *TargetsResponse {
	response := &TargetsResponse{Targets: []QuickTarget{}}
	seen := map[string]bool{}
	add := func(target QuickTarget) {
		key := target.Kind + "|" + target.Target
		if target.Target == "" || seen[key] {
			return
		}
		seen[key] = true
		response.Targets = append(response.Targets, target)
	}
	list := tunnels()
	for _, tunnel := range list {
		hosts := tunnel.Remote
		if len(hosts) > maxServerTargets {
			hosts = hosts[:maxServerTargets]
		}
		for _, host := range hosts {
			add(QuickTarget{Kind: TargetVPNServer, Target: host, NodeID: tunnel.NodeID})
		}
	}
	for _, tunnel := range list {
		for _, server := range tunnel.DNSServers {
			add(QuickTarget{Kind: TargetTunnelDNS, Target: server, NodeID: tunnel.NodeID})
		}
		add(QuickTarget{Kind: TargetRouteGateway, Target: tunnel.RouteGateway, NodeID: tunnel.NodeID})
		routes := 0
		for _, network := range tunnel.Routes {
			if routes >= maxRouteTargets {
				break
			}
			if host := firstHost(network); host != "" {
				add(QuickTarget{Kind: TargetRoute, Target: host, Label: network, NodeID: tunnel.NodeID})
				routes++
			}
		}
	}
	return response
}

// firstHost returns the first usable address of a network: the address
// itself for a host route, else network+1. Default routes are skipped.
func firstHost(network string) string {
	_, prefix, err := net.ParseCIDR(network)
	if err != nil {
		return ""
	}
	ones, bits := prefix.Mask.Size()
	if ones == 0 {
		return ""
	}
	ip := append(net.IP{}, prefix.IP...)
	if bits-ones >= 2 || strings.Contains(network, ":") && bits-ones >= 1 {
		for i := len(ip) - 1; i >= 0; i-- {
			ip[i]++
			if ip[i] != 0 {
				break
			}
		}
	}
	return ip.String()
}
