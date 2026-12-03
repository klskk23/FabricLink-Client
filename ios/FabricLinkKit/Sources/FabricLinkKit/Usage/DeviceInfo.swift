import Foundation

/// This device for usage reports: "iPhone (iPhone18,3)", "iPad (iPad16,3)".
/// (The name the user gave the device needs an entitlement Apple grants on request.)
public enum DeviceInfo {
    public static var machine: String {
        var u = utsname()
        uname(&u)
        return withUnsafeBytes(of: &u.machine) { raw in
            String(decoding: raw.prefix { $0 != 0 }, as: UTF8.self)
        }
    }

    public static var name: String {
        let m = machine
        let family = ["iPad", "iPhone", "iPod"].first { m.hasPrefix($0) } ?? "iOS"
        return "\(family) (\(m))"
    }

    public static var osVersion: String {
        let v = ProcessInfo.processInfo.operatingSystemVersion
        return v.patchVersion > 0 ? "\(v.majorVersion).\(v.minorVersion).\(v.patchVersion)" : "\(v.majorVersion).\(v.minorVersion)"
    }

    public static func usageDevice(systemID: String, clientVersion: String) -> UsageDevice {
        UsageDevice(name: name, platform: "ios", osVersion: osVersion, clientVersion: clientVersion, systemID: systemID)
    }
}
