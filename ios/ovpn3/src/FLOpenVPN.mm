// OpenVPN3 Core ClientAPI behind the Objective-C interface in FLOpenVPN.h.
#import "FLOpenVPN.h"

#include <atomic>
#include <fcntl.h>
#include <sys/socket.h>
#include <unistd.h>

#include <client/ovpncli.hpp>

using namespace openvpn;

static NSString *S(const std::string &s) { return [NSString stringWithUTF8String:s.c_str()] ?: @""; }

@implementation FLIPPrefix
- (instancetype)initWithAddress:(NSString *)address prefixLength:(NSInteger)prefixLength ipv6:(BOOL)ipv6 {
    if ((self = [super init])) {
        _address = [address copy];
        _prefixLength = prefixLength;
        _ipv6 = ipv6;
    }
    return self;
}
- (NSString *)description { return [NSString stringWithFormat:@"%@/%ld", _address, (long)_prefixLength]; }
@end

@interface FLTunnelSettings ()
@property (nonatomic, readonly) NSMutableArray<FLIPPrefix *> *mAddresses, *mRoutes, *mExcludedRoutes;
@property (nonatomic, readonly) NSMutableArray<NSString *> *mDnsServers, *mSearchDomains, *mMatchDomains;
@end

@implementation FLTunnelSettings
- (instancetype)init {
    if ((self = [super init])) {
        _mAddresses = [NSMutableArray array];
        _mRoutes = [NSMutableArray array];
        _mExcludedRoutes = [NSMutableArray array];
        _mDnsServers = [NSMutableArray array];
        _mSearchDomains = [NSMutableArray array];
        _mMatchDomains = [NSMutableArray array];
    }
    return self;
}
- (NSArray<FLIPPrefix *> *)addresses { return [_mAddresses copy]; }
- (NSArray<FLIPPrefix *> *)routes { return [_mRoutes copy]; }
- (NSArray<FLIPPrefix *> *)excludedRoutes { return [_mExcludedRoutes copy]; }
- (NSArray<NSString *> *)dnsServers { return [_mDnsServers copy]; }
- (NSArray<NSString *> *)searchDomains { return [_mSearchDomains copy]; }
- (NSArray<NSString *> *)matchDomains { return [_mMatchDomains copy]; }
@end

@implementation FLConnectResult
- (instancetype)initWithError:(BOOL)error status:(NSString *)status message:(NSString *)message {
    if ((self = [super init])) {
        _error = error;
        _status = status;
        _message = message;
    }
    return self;
}
@end

@interface FLOpenVPNClient ()
- (BOOL)fl_establish:(FLTunnelSettings *)settings;
- (void)fl_event:(const ClientAPI::Event &)ev;
- (void)fl_log:(const std::string &)line;
@end

namespace {

class Client : public ClientAPI::OpenVPNClient {
  public:
    __weak FLOpenVPNClient *owner = nil;
    FLTunnelSettings *pending = nil;
    int coreFD = -1;
    /// stop() before the core accepts calls from other threads is lost; the
    /// request is kept and carried out on the core thread (events, clock ticks).
    std::atomic<bool> stopRequested{false};

    void requestStop() {
        stopRequested = true;
        stop();
    }

    void stopIfRequested() {
        if (stopRequested) stop();
    }

    void clock_tick() override { stopIfRequested(); }

    bool tun_builder_new() override {
        pending = [FLTunnelSettings new];
        return true;
    }
    bool tun_builder_set_layer(int layer) override { return layer == 3; }
    bool tun_builder_set_remote_address(const std::string &address, bool ipv6) override {
        pending.remoteAddress = S(address);
        pending.remoteIPv6 = ipv6;
        return true;
    }
    bool tun_builder_add_address(const std::string &address, int prefix_length, const std::string &, bool ipv6, bool) override {
        [pending.mAddresses addObject:[[FLIPPrefix alloc] initWithAddress:S(address) prefixLength:prefix_length ipv6:ipv6]];
        return true;
    }
    bool tun_builder_set_route_metric_default(int) override { return true; }
    bool tun_builder_reroute_gw(bool ipv4, bool ipv6, unsigned int) override {
        if (ipv4) pending.rerouteIPv4 = YES;
        if (ipv6) pending.rerouteIPv6 = YES;
        return true;
    }
    bool tun_builder_add_route(const std::string &address, int prefix_length, int, bool ipv6) override {
        [pending.mRoutes addObject:[[FLIPPrefix alloc] initWithAddress:S(address) prefixLength:prefix_length ipv6:ipv6]];
        return true;
    }
    bool tun_builder_exclude_route(const std::string &address, int prefix_length, int, bool ipv6) override {
        [pending.mExcludedRoutes addObject:[[FLIPPrefix alloc] initWithAddress:S(address) prefixLength:prefix_length ipv6:ipv6]];
        return true;
    }
    bool tun_builder_set_dns_options(const DnsOptions &dns) override {
        for (const auto &[priority, server] : dns.servers) {
            (void)priority;
            for (const auto &a : server.addresses) [pending.mDnsServers addObject:S(a.address)];
            for (const auto &d : server.domains) [pending.mMatchDomains addObject:S(d.domain)];
        }
        for (const auto &d : dns.search_domains) [pending.mSearchDomains addObject:S(d.domain)];
        return true;
    }
    bool tun_builder_set_mtu(int mtu) override {
        pending.mtu = mtu;
        return true;
    }
    // The tunnel is named by the extension; pushed names are ignored.
    bool tun_builder_set_session_name(const std::string &) override { return true; }
    // Not supported by FabricLink; accepted and ignored so a pushed option does not abort the session.
    bool tun_builder_add_proxy_bypass(const std::string &) override { return true; }
    bool tun_builder_set_proxy_auto_config_url(const std::string &) override { return true; }
    bool tun_builder_set_proxy_http(const std::string &, int) override { return true; }
    bool tun_builder_set_proxy_https(const std::string &, int) override { return true; }
    bool tun_builder_add_wins_server(const std::string &) override { return true; }
    bool tun_builder_set_allow_family(int af, bool allow) override {
        if (!allow) {
            if (af == AF_INET) pending.blockIPv4 = YES;
            if (af == AF_INET6) pending.blockIPv6 = YES;
        }
        return true;
    }
    bool tun_builder_set_allow_local_dns(bool) override { return true; }

    int tun_builder_establish() override {
        FLOpenVPNClient *o = owner;
        if (!o || ![o fl_establish:pending]) return -1;
        return coreFD;
    }

    // The provider's own sockets bypass its tunnel on iOS.
    bool socket_protect(openvpn_io::detail::socket_type, std::string, bool) override { return true; }
    bool pause_on_connection_timeout() override { return false; }

    void event(const ClientAPI::Event &ev) override {
        stopIfRequested();
        [owner fl_event:ev];
    }
    void acc_event(const ClientAPI::AppCustomControlMessageEvent &) override {}
    void log(const ClientAPI::LogInfo &li) override { [owner fl_log:li.text]; }
    void external_pki_cert_request(ClientAPI::ExternalPKICertRequest &req) override {
        req.error = true;
        req.errorText = "external PKI is not supported";
    }
    void external_pki_sign_request(ClientAPI::ExternalPKISignRequest &req) override {
        req.error = true;
        req.errorText = "external PKI is not supported";
    }
};

} // namespace

@implementation FLOpenVPNClient {
    Client *_client;
    __weak id<FLOpenVPNClientDelegate> _delegate;
    int _fds[2];
}

+ (NSString *)coreVersion { return S(ClientAPI::OpenVPNClientHelper::platform()); }

- (instancetype)initWithDelegate:(id<FLOpenVPNClientDelegate>)delegate {
    if ((self = [super init])) {
        _delegate = delegate;
        _fds[0] = _fds[1] = -1;
        _client = new Client();
        _client->owner = self;
    }
    return self;
}

- (void)dealloc {
    delete _client;
    for (int i = 0; i < 2; i++)
        if (_fds[i] >= 0) close(_fds[i]);
}

- (int)packetDescriptor { return _fds[1]; }

- (NSString *)loadProfile:(NSString *)profile guiVersion:(NSString *)guiVersion {
    ClientAPI::Config cfg;
    cfg.content = profile.UTF8String;
    cfg.guiVersion = guiVersion.UTF8String;
    cfg.disableClientCert = true;  // FabricLink profiles authenticate with username/password only
    cfg.compressionMode = "asym";  // the servers push `comp-lzo no`, rejected in the default mode
    cfg.tunPersist = true;         // keep the tunnel (and its routes) across reconnects: no leak meanwhile
    cfg.clockTickMS = 500;         // carries out a stop requested before the core took calls
    ClientAPI::EvalConfig ev = _client->eval_config(cfg);
    return ev.error ? S(ev.message) : nil;
}

- (NSString *)provideUsername:(NSString *)username password:(NSString *)password {
    ClientAPI::ProvideCreds creds;
    creds.username = username.UTF8String;
    creds.password = password.UTF8String;
    ClientAPI::Status st = _client->provide_creds(creds);
    return st.error ? S(st.message) : nil;
}

- (FLConnectResult *)connect {
    if (_client->stopRequested) return [[FLConnectResult alloc] initWithError:NO status:@"" message:@"stopped"];
    ClientAPI::Status st = _client->connect();
    return [[FLConnectResult alloc] initWithError:st.error status:S(st.status) message:S(st.message)];
}

- (void)stop { _client->requestStop(); }
- (void)pause:(NSString *)reason { _client->pause(reason.UTF8String); }
- (void)resume { _client->resume(); }
- (void)reconnectAfter:(NSInteger)seconds { _client->reconnect((int)seconds); }

- (int64_t)bytesIn { return _client->transport_stats().bytesIn; }
- (int64_t)bytesOut { return _client->transport_stats().bytesOut; }

- (BOOL)fl_establish:(FLTunnelSettings *)settings {
    id<FLOpenVPNClientDelegate> d = _delegate;
    if (!d || ![d openVPNClient:self establishTunnel:settings]) return NO;
    if (_fds[0] < 0) {
        if (socketpair(AF_UNIX, SOCK_DGRAM, 0, _fds) != 0) {
            _fds[0] = _fds[1] = -1;
            return NO;
        }
        // Datagram socket pairs default to small buffers; a burst of full
        // packets would be dropped.
        int size = 4 << 20;
        for (int i = 0; i < 2; i++) {
            setsockopt(_fds[i], SOL_SOCKET, SO_SNDBUF, &size, sizeof(size));
            setsockopt(_fds[i], SOL_SOCKET, SO_RCVBUF, &size, sizeof(size));
            fcntl(_fds[i], F_SETFD, FD_CLOEXEC);
        }
        fcntl(_fds[1], F_SETFL, fcntl(_fds[1], F_GETFL) | O_NONBLOCK);
    }
    // The core keeps (does not close) the descriptor it is given on iOS.
    _client->coreFD = _fds[0];
    return YES;
}

- (void)fl_event:(const ClientAPI::Event &)ev {
    [_delegate openVPNClient:self event:S(ev.name) info:S(ev.info) error:ev.error fatal:ev.fatal];
}

- (void)fl_log:(const std::string &)line {
    [_delegate openVPNClient:self log:S(line)];
}

@end
