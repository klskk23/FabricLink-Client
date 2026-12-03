// Objective-C interface to OpenVPN3 Core's ClientAPI for the iOS tunnel
// extension. No C++ in this header, so Swift imports it directly.
#import <Foundation/Foundation.h>

NS_ASSUME_NONNULL_BEGIN

/// An address or route: address/prefix.
@interface FLIPPrefix : NSObject
@property (nonatomic, readonly) NSString *address;
@property (nonatomic, readonly) NSInteger prefixLength;
@property (nonatomic, readonly) BOOL ipv6;
- (instancetype)initWithAddress:(NSString *)address prefixLength:(NSInteger)prefixLength ipv6:(BOOL)ipv6;
@end

/// Network settings the core asks for, collected between tun_builder_new and
/// tun_builder_establish.
@interface FLTunnelSettings : NSObject
@property (nonatomic, copy, nullable) NSString *remoteAddress;
@property (nonatomic) BOOL remoteIPv6;
@property (nonatomic, readonly) NSMutableArray<FLIPPrefix *> *addresses;
@property (nonatomic, readonly) NSMutableArray<FLIPPrefix *> *routes;
@property (nonatomic, readonly) NSMutableArray<FLIPPrefix *> *excludedRoutes;
@property (nonatomic) BOOL rerouteIPv4;
@property (nonatomic) BOOL rerouteIPv6;
/// A family the server blocks: its traffic is routed into the tunnel and dropped there.
@property (nonatomic) BOOL blockIPv4;
@property (nonatomic) BOOL blockIPv6;
@property (nonatomic, readonly) NSMutableArray<NSString *> *dnsServers;
@property (nonatomic, readonly) NSMutableArray<NSString *> *searchDomains;
/// Split DNS: domains resolved by the tunnel's servers only.
@property (nonatomic, readonly) NSMutableArray<NSString *> *matchDomains;
@property (nonatomic) NSInteger mtu;
@end

@class FLOpenVPNClient;

@protocol FLOpenVPNClientDelegate <NSObject>
/// Applies the settings (setTunnelNetworkSettings) and returns once done; NO
/// aborts the session. Called on the core's thread.
- (BOOL)openVPNClient:(FLOpenVPNClient *)client establishTunnel:(FLTunnelSettings *)settings;
/// Core events (CONNECTED, RECONNECTING, AUTH_FAILED, ...). Called on the core's thread.
- (void)openVPNClient:(FLOpenVPNClient *)client event:(NSString *)name info:(NSString *)info error:(BOOL)error fatal:(BOOL)fatal;
- (void)openVPNClient:(FLOpenVPNClient *)client log:(NSString *)line;
@end

@interface FLConnectResult : NSObject
@property (nonatomic, readonly) BOOL error;
@property (nonatomic, readonly) NSString *status;
@property (nonatomic, readonly) NSString *message;
@end

/// One OpenVPN3 Core session. Packets cross to the core through a datagram
/// socket pair; each packet carries a 4-byte address family prefix
/// (AF_INET / AF_INET6, network order), as on utun.
@interface FLOpenVPNClient : NSObject
- (instancetype)initWithDelegate:(id<FLOpenVPNClientDelegate>)delegate;
- (instancetype)init NS_UNAVAILABLE;

/// Evaluates the profile; returns an error message, or nil.
- (nullable NSString *)loadProfile:(NSString *)profile guiVersion:(NSString *)guiVersion;
/// Returns an error message, or nil.
- (nullable NSString *)provideUsername:(NSString *)username password:(NSString *)password;
/// Runs the session on the calling thread until it ends.
- (FLConnectResult *)connect;
- (void)stop;
- (void)pause:(NSString *)reason;
- (void)resume;
- (void)reconnectAfter:(NSInteger)seconds;

/// Our end of the packet socket pair, -1 before the first establish.
@property (nonatomic, readonly) int packetDescriptor;
@property (nonatomic, readonly) int64_t bytesIn;
@property (nonatomic, readonly) int64_t bytesOut;
/// Core version string, e.g. "OpenVPN core 3.11.8 ios arm64 64-bit".
+ (NSString *)coreVersion;
@end

NS_ASSUME_NONNULL_END
