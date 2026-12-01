package diag

import (
	"context"
	"crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"io"
	"net"
	"strings"
	"time"

	"golang.org/x/net/dns/dnsmessage"
)

const (
	ResolverSystem = "system"
	ResolverTunnel = "tunnel"
	ResolverCustom = "custom"
)

type DNSRequest struct {
	Target string `json:"target"`
	// A, AAAA, CNAME, MX, TXT, NS or PTR. Empty: PTR for an IP, else A.
	Type string `json:"type"`
	// system (default), tunnel or custom (with server).
	Resolver   string `json:"resolver"`
	Server     string `json:"server"`
	Compare    bool   `json:"compare"` // query system and tunnel resolvers
	ForceLocal bool   `json:"force_local"`
}

type DNSAnswer struct {
	Name  string `json:"name"`
	Type  string `json:"type"`
	TTL   uint32 `json:"ttl"`
	Value string `json:"value"`
}

type DNSResult struct {
	Resolver   string      `json:"resolver"`
	Server     string      `json:"server"`
	Rcode      string      `json:"rcode"` // NOERROR, NXDOMAIN, SERVFAIL, REFUSED...; empty on error
	Answers    []DNSAnswer `json:"answers"`
	DurationMs float64     `json:"duration_ms"`
	Path       Path        `json:"path"`
	Error      *Error      `json:"error,omitempty"`
}

type DNSResponse struct {
	Target  string      `json:"target"`
	Name    string      `json:"name"` // the queried name, e.g. 34.100.51.198.in-addr.arpa.
	Type    string      `json:"type"`
	Results []DNSResult `json:"results"`
}

var dnsTypes = map[string]dnsmessage.Type{
	"A": dnsmessage.TypeA, "AAAA": dnsmessage.TypeAAAA, "CNAME": dnsmessage.TypeCNAME,
	"MX": dnsmessage.TypeMX, "TXT": dnsmessage.TypeTXT, "NS": dnsmessage.TypeNS, "PTR": dnsmessage.TypePTR,
}

var rcodeNames = map[dnsmessage.RCode]string{
	dnsmessage.RCodeSuccess: "NOERROR", dnsmessage.RCodeFormatError: "FORMERR",
	dnsmessage.RCodeServerFailure: "SERVFAIL", dnsmessage.RCodeNameError: "NXDOMAIN",
	dnsmessage.RCodeNotImplemented: "NOTIMP", dnsmessage.RCodeRefused: "REFUSED",
}

func typeName(t dnsmessage.Type) string {
	for name, value := range dnsTypes {
		if value == t {
			return name
		}
	}
	return strings.TrimPrefix(t.String(), "Type")
}

// reverseName returns the PTR name of an address.
func reverseName(ip net.IP) string {
	if v4 := ip.To4(); v4 != nil {
		return fmt.Sprintf("%d.%d.%d.%d.in-addr.arpa.", v4[3], v4[2], v4[1], v4[0])
	}
	const hex = "0123456789abcdef"
	ip = ip.To16()
	var b strings.Builder
	for i := len(ip) - 1; i >= 0; i-- {
		b.WriteByte(hex[ip[i]&0x0f])
		b.WriteByte('.')
		b.WriteByte(hex[ip[i]>>4])
		b.WriteByte('.')
	}
	b.WriteString("ip6.arpa.")
	return b.String()
}

// normalizeDNS validates a request and returns the query name and type.
func normalizeDNS(req *DNSRequest) (string, dnsmessage.Type, error) {
	target, err := normalizeTarget(req.Target)
	if err != nil {
		return "", 0, err
	}
	req.Target = target
	req.Type = strings.ToUpper(strings.TrimSpace(req.Type))
	ip := parseIP(target)
	if req.Type == "" {
		req.Type = "A"
		if ip != nil {
			req.Type = "PTR"
		}
	}
	qtype, ok := dnsTypes[req.Type]
	if !ok {
		return "", 0, newError(CodeInvalidRequest, "type must be one of A, AAAA, CNAME, MX, TXT, NS, PTR")
	}
	switch req.Resolver {
	case "":
		req.Resolver = ResolverSystem
	case ResolverSystem, ResolverTunnel:
	case ResolverCustom:
		if parseIP(strings.TrimSpace(req.Server)) == nil {
			return "", 0, newError(CodeInvalidRequest, "server must be an IP address for the custom resolver")
		}
	default:
		return "", 0, newError(CodeInvalidRequest, "resolver must be system, tunnel or custom")
	}
	if ip != nil {
		if qtype != dnsmessage.TypePTR {
			return "", 0, newError(CodeInvalidRequest, "an IP address can only be looked up as PTR")
		}
		return reverseName(ip), qtype, nil
	}
	name := target
	if !strings.HasSuffix(name, ".") {
		name += "."
	}
	return name, qtype, nil
}

// LookupDNS runs the request against one resolver, or against the system
// and tunnel resolvers when Compare is set.
func LookupDNS(ctx context.Context, req DNSRequest) (*DNSResponse, error) {
	name, qtype, err := normalizeDNS(&req)
	if err != nil {
		return nil, err
	}
	resolvers := []string{req.Resolver}
	if req.Compare {
		resolvers = []string{ResolverSystem, ResolverTunnel}
	}
	response := &DNSResponse{Target: req.Target, Name: name, Type: req.Type, Results: []DNSResult{}}
	for _, resolver := range resolvers {
		servers, serr := resolverServers(resolver, req.Server)
		result := DNSResult{Resolver: resolver, Answers: []DNSAnswer{}, Path: Path{Kind: PathUnknown}}
		if serr != nil {
			if !req.Compare {
				return nil, serr
			}
			result.Error = AsError(serr)
		} else {
			result = queryServers(ctx, resolver, servers, name, qtype, req.ForceLocal)
		}
		response.Results = append(response.Results, result)
	}
	return response, nil
}

func resolverServers(resolver, custom string) ([]net.IP, error) {
	switch resolver {
	case ResolverCustom:
		return []net.IP{parseIP(strings.TrimSpace(custom))}, nil
	case ResolverTunnel:
		servers := []net.IP{}
		for _, tunnel := range tunnels() {
			for _, server := range tunnel.DNSServers {
				if ip := parseIP(server); ip != nil {
					servers = append(servers, ip)
				}
			}
		}
		if len(servers) == 0 {
			return nil, newError(CodeNoTunnel, "the VPN is not connected or did not push DNS servers")
		}
		return limitServers(servers), nil
	}
	servers, err := systemDNSServers()
	if err != nil || len(servers) == 0 {
		return nil, newError(CodeNoSystemDNS, "no system DNS servers are configured")
	}
	return limitServers(servers), nil
}

func limitServers(servers []net.IP) []net.IP {
	if len(servers) > DNSMaxServers {
		return servers[:DNSMaxServers]
	}
	return servers
}

// queryServers tries each server in turn until one answers.
func queryServers(ctx context.Context, resolver string, servers []net.IP, name string,
	qtype dnsmessage.Type, forceLocal bool) DNSResult {

	result := DNSResult{Resolver: resolver, Answers: []DNSAnswer{}, Path: Path{Kind: PathUnknown}}
	for _, server := range servers {
		path, bind := detectPath(server, forceLocal)
		result.Server = server.String()
		result.Path = path
		start := time.Now()
		answer, err := dnsExchange(ctx, server, name, qtype, bind)
		result.DurationMs = millis(time.Since(start))
		if err == nil {
			result.Rcode = answer.rcode
			result.Answers = answer.answers
			result.Error = nil
			return result
		}
		if errors.Is(err, context.Canceled) {
			result.Error = newError(CodeDNSError, "cancelled")
			return result
		}
		result.Error = AsError(err)
	}
	return result
}

type dnsAnswer struct {
	rcode   string
	answers []DNSAnswer
}

// dnsExchange sends one query; tests replace it.
var dnsExchange = func(ctx context.Context, server net.IP, name string, qtype dnsmessage.Type,
	bind *binding) (*dnsAnswer, error) {

	id, query, err := buildQuery(name, qtype)
	if err != nil {
		return nil, err
	}
	ctx, cancel := context.WithTimeout(ctx, DNSServerTimeout)
	defer cancel()
	dialer := net.Dialer{Control: bindControl(bind, server.To4() == nil)}
	if bind != nil && bind.Source != nil {
		dialer.LocalAddr = &net.UDPAddr{IP: bind.Source}
	}
	address := net.JoinHostPort(server.String(), "53")
	reply, err := exchangeUDP(ctx, dialer, address, id, query)
	if err == nil && truncated(reply) {
		if bind != nil && bind.Source != nil {
			dialer.LocalAddr = &net.TCPAddr{IP: bind.Source}
		}
		reply, err = exchangeTCP(ctx, dialer, address, id, query)
	}
	if err != nil {
		var netErr net.Error
		if errors.As(err, &netErr) && netErr.Timeout() || errors.Is(err, context.DeadlineExceeded) {
			return nil, newError(CodeDNSTimeout, "%s did not answer within %s", server, DNSServerTimeout)
		}
		return nil, newError(CodeDNSError, "querying %s failed: %v", server, err)
	}
	return parseReply(reply, id, name, qtype)
}

func buildQuery(name string, qtype dnsmessage.Type) (uint16, []byte, error) {
	qname, err := dnsmessage.NewName(name)
	if err != nil {
		return 0, nil, newError(CodeInvalidTarget, "%s is not a valid DNS name", name)
	}
	var random [2]byte
	if _, err := rand.Read(random[:]); err != nil {
		return 0, nil, err
	}
	id := binary.BigEndian.Uint16(random[:])
	builder := dnsmessage.NewBuilder(nil, dnsmessage.Header{ID: id, RecursionDesired: true})
	builder.EnableCompression()
	if err := builder.StartQuestions(); err != nil {
		return 0, nil, err
	}
	if err := builder.Question(dnsmessage.Question{Name: qname, Type: qtype, Class: dnsmessage.ClassINET}); err != nil {
		return 0, nil, err
	}
	if err := builder.StartAdditionals(); err != nil {
		return 0, nil, err
	}
	var opt dnsmessage.ResourceHeader
	if err := opt.SetEDNS0(1232, dnsmessage.RCodeSuccess, false); err != nil {
		return 0, nil, err
	}
	if err := builder.OPTResource(opt, dnsmessage.OPTResource{}); err != nil {
		return 0, nil, err
	}
	message, err := builder.Finish()
	return id, message, err
}

func truncated(reply []byte) bool {
	var parser dnsmessage.Parser
	header, err := parser.Start(reply)
	return err == nil && header.Truncated
}

func exchangeUDP(ctx context.Context, dialer net.Dialer, address string, id uint16, query []byte) ([]byte, error) {
	conn, err := dialer.DialContext(ctx, "udp", address)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	if deadline, ok := ctx.Deadline(); ok {
		conn.SetDeadline(deadline)
	}
	stop := context.AfterFunc(ctx, func() { conn.SetDeadline(time.Now()) })
	defer stop()
	if _, err := conn.Write(query); err != nil {
		return nil, err
	}
	buffer := make([]byte, 65535)
	for {
		n, err := conn.Read(buffer)
		if err != nil {
			if ctx.Err() != nil {
				return nil, ctx.Err()
			}
			return nil, err
		}
		if n >= 2 && binary.BigEndian.Uint16(buffer) == id {
			return append([]byte{}, buffer[:n]...), nil
		}
	}
}

func exchangeTCP(ctx context.Context, dialer net.Dialer, address string, id uint16, query []byte) ([]byte, error) {
	conn, err := dialer.DialContext(ctx, "tcp", address)
	if err != nil {
		return nil, err
	}
	defer conn.Close()
	if deadline, ok := ctx.Deadline(); ok {
		conn.SetDeadline(deadline)
	}
	framed := make([]byte, 2+len(query))
	binary.BigEndian.PutUint16(framed, uint16(len(query)))
	copy(framed[2:], query)
	if _, err := conn.Write(framed); err != nil {
		return nil, err
	}
	var length [2]byte
	if _, err := io.ReadFull(conn, length[:]); err != nil {
		return nil, err
	}
	reply := make([]byte, binary.BigEndian.Uint16(length[:]))
	if _, err := io.ReadFull(conn, reply); err != nil {
		return nil, err
	}
	if len(reply) < 2 || binary.BigEndian.Uint16(reply) != id {
		return nil, fmt.Errorf("mismatched response")
	}
	return reply, nil
}

func parseReply(reply []byte, id uint16, name string, qtype dnsmessage.Type) (*dnsAnswer, error) {
	var parser dnsmessage.Parser
	header, err := parser.Start(reply)
	if err != nil || header.ID != id || !header.Response {
		return nil, newError(CodeDNSError, "the server sent an invalid response")
	}
	question, err := parser.Question()
	if err != nil || !strings.EqualFold(question.Name.String(), name) || question.Type != qtype {
		return nil, newError(CodeDNSError, "the response does not match the question")
	}
	if err := parser.SkipAllQuestions(); err != nil {
		return nil, newError(CodeDNSError, "the server sent an invalid response")
	}
	rcode, ok := rcodeNames[header.RCode]
	if !ok {
		rcode = fmt.Sprintf("RCODE%d", header.RCode)
	}
	result := &dnsAnswer{rcode: rcode, answers: []DNSAnswer{}}
	for len(result.answers) < DNSMaxAnswers {
		resource, err := parser.Answer()
		if errors.Is(err, dnsmessage.ErrSectionDone) {
			break
		}
		if err != nil {
			return nil, newError(CodeDNSError, "the server sent an invalid answer")
		}
		answer := DNSAnswer{Name: resource.Header.Name.String(), Type: typeName(resource.Header.Type), TTL: resource.Header.TTL}
		switch body := resource.Body.(type) {
		case *dnsmessage.AResource:
			answer.Value = net.IP(body.A[:]).String()
		case *dnsmessage.AAAAResource:
			answer.Value = net.IP(body.AAAA[:]).String()
		case *dnsmessage.CNAMEResource:
			answer.Value = body.CNAME.String()
		case *dnsmessage.NSResource:
			answer.Value = body.NS.String()
		case *dnsmessage.PTRResource:
			answer.Value = body.PTR.String()
		case *dnsmessage.MXResource:
			answer.Value = fmt.Sprintf("%d %s", body.Pref, body.MX.String())
		case *dnsmessage.TXTResource:
			answer.Value = strings.Join(body.TXT, " ")
			if len(answer.Value) > DNSMaxTextLength {
				answer.Value = answer.Value[:DNSMaxTextLength] + "…"
			}
		default:
			continue
		}
		result.answers = append(result.answers, answer)
	}
	return result, nil
}
