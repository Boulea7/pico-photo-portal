import Darwin
import Foundation
import Network

struct NearbyInvitation: Identifiable {
    let id = UUID()
    let headsetName: String
    let pairing: Pairing
    let wantsPull: Bool
    let samples: Set<String>

    init(body: Data, peer: NWEndpoint.Host, allowLoopback: Bool = false) throws {
        struct Request: Decodable {
            let version: Int
            let headsetName: String
            let origin: String
            let id: String
            let phoneToken: String
            let delivery: String?
            struct Sample: Decodable { let sha256: String }
            let samples: [Sample]?
        }
        let request = try JSONDecoder().decode(Request.self, from: body)
        guard request.delivery == nil || request.delivery == "pull", (request.samples?.count ?? 0) <= 64 else { throw PortalError.link }
        wantsPull = request.delivery == "pull"
        samples = Set((request.samples ?? []).map(\.sha256).filter { value in
            value.utf8.count == 64 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
        })
        let name = request.headsetName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard request.version == 1, !name.isEmpty, name.unicodeScalars.count <= 64,
              !name.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains),
              var parts = URLComponents(string: request.origin), parts.scheme == "http",
              parts.port != nil, ["", "/"].contains(parts.path), parts.query == nil, parts.fragment == nil,
              let host = parts.host?.trimmingCharacters(in: CharacterSet(charactersIn: "[]")),
              !host.contains("%"), let address = Self.address(NWEndpoint.Host(host)),
              let source = Self.address(peer), source.bytes == address.bytes,
              allowLoopback || !source.isLoopback else { throw PortalError.address }
        // An IPv6 link-local scope belongs to the receiving device, never to the sender.
        if source.bytes.count == 16, source.bytes[0] == 0xfe, source.bytes[1] & 0xc0 == 0x80,
           case .ipv6(let ip) = peer, let interface = ip.interface {
            parts.host = "[\(host)%\(interface.name)]"
        }
        let origin = try LocalRelay.origin(parts)
        pairing = try Pairing(origin: origin, id: request.id, token: request.phoneToken)
        headsetName = name
    }

    static func matches(_ peer: NWEndpoint.Host, origin: URL) -> Bool {
        guard let host = origin.host(percentEncoded: false)?.trimmingCharacters(in: CharacterSet(charactersIn: "[]")),
              let expected = address(NWEndpoint.Host(host)), let source = address(peer) else { return false }
        return source.bytes == expected.bytes
    }

    static func isOnLink(_ peer: NWEndpoint.Host, path: NWPath?, interfaceType: NWInterface.InterfaceType) -> Bool {
        guard let source = address(peer), let path else { return false }
        let names = Set(path.availableInterfaces.filter { $0.type == interfaceType }.map(\.name))
        let bound: Data?
        if case .hostPort(let host, _)? = path.localEndpoint { bound = address(host)?.bytes } else { bound = nil }
        var first: UnsafeMutablePointer<ifaddrs>?
        guard getifaddrs(&first) == 0, let first else { return false }
        defer { freeifaddrs(first) }
        var node: UnsafeMutablePointer<ifaddrs>? = first
        while let current = node {
            let interface = current.pointee
            node = interface.ifa_next
            guard names.contains(String(cString: interface.ifa_name)), let local = interface.ifa_addr,
                  let mask = interface.ifa_netmask else { continue }
            let family = Int32(local.pointee.sa_family)
            guard let own = ipBytes(local, family: family), let netmask = ipBytes(mask, family: family),
                  bound == nil || bound == own else { continue }
            if sameSubnet(source.bytes, local: own, mask: netmask) { return true }
        }
        return false
    }

    static func sameSubnet(_ peer: Data, local: Data, mask: Data) -> Bool {
        guard peer.count == local.count, mask.count == local.count, mask.contains(where: { $0 != 0 }) else { return false }
        return peer.indices.allSatisfy { (peer[$0] & mask[$0]) == (local[$0] & mask[$0]) }
    }

    private static func ipBytes(_ address: UnsafePointer<sockaddr>, family: Int32) -> Data? {
        switch family {
        case AF_INET:
            var ip = address.withMemoryRebound(to: sockaddr_in.self, capacity: 1) { $0.pointee.sin_addr }
            return withUnsafeBytes(of: &ip) { Data($0) }
        case AF_INET6:
            var ip = address.withMemoryRebound(to: sockaddr_in6.self, capacity: 1) { $0.pointee.sin6_addr }
            return withUnsafeBytes(of: &ip) { Data($0) }
        default: return nil
        }
    }

    private static func address(_ host: NWEndpoint.Host) -> (bytes: Data, isLoopback: Bool)? {
        let bytes: Data
        switch host {
        case .ipv4(let address): bytes = address.rawValue
        case .ipv6(let address):
            let raw = address.rawValue
            // A dual-stack listener can receive IPv4 peers as IPv4-mapped IPv6 addresses.
            bytes = raw.prefix(12) == Data(repeating: 0, count: 10) + Data([255, 255]) ? Data(raw.suffix(4)) : raw
        default: return nil
        }
        let loopback = bytes.count == 4 ? bytes.first == 127 : bytes == Data(repeating: 0, count: 15) + Data([1])
        return (bytes, loopback)
    }
}

struct PhoneRequest {
    enum Route { case connect, photo, ack, disconnect }
    let route: Route
    let headers: [String: String]
    let body: Data

    init?(_ bytes: Data) throws {
        guard bytes.count <= 12288 else { throw PortalError.link }
        guard let end = bytes.range(of: Data("\r\n\r\n".utf8)) else {
            if bytes.count > 4096 { throw PortalError.link }
            return nil
        }
        guard end.upperBound <= 4096, let head = String(data: bytes[..<end.lowerBound], encoding: .utf8) else { throw PortalError.link }
        let lines = head.components(separatedBy: "\r\n")
        let request = (lines.first ?? "").split(separator: " ")
        guard request.count == 3, ["HTTP/1.0", "HTTP/1.1"].contains(request[2]) else { throw PortalError.link }
        switch (request[0], request[1]) {
        case ("POST", "/v1/connect"): route = .connect
        case ("GET", "/v1/photo"): route = .photo
        case ("POST", "/v1/ack"): route = .ack
        case ("POST", "/v1/disconnect"): route = .disconnect
        default: throw PortalError.link
        }
        var fields: [String: String] = [:]
        for line in lines.dropFirst() {
            let parts = line.split(separator: ":", maxSplits: 1, omittingEmptySubsequences: false)
            guard parts.count == 2 else { throw PortalError.link }
            let key = parts[0].lowercased()
            guard fields[key] == nil else { throw PortalError.link }
            fields[key] = parts[1].trimmingCharacters(in: .whitespaces)
        }
        // Native clients use known-length requests. A browser origin cannot negotiate a grant.
        guard fields["origin"] == nil, fields["transfer-encoding"] == nil else { throw PortalError.link }
        let count: Int
        if route == .photo || route == .disconnect {
            guard fields["content-length"] == nil || fields["content-length"] == "0" else { throw PortalError.link }
            count = 0
        } else {
            guard fields["content-type"]?.lowercased().components(separatedBy: ";").first == "application/json",
                  let value = fields["content-length"], value.utf8.allSatisfy({ (48...57).contains($0) }),
                  let size = Int(value), (1...8192).contains(size) else { throw PortalError.link }
            count = size
        }
        let received = bytes.count - end.upperBound
        guard received <= count else { throw PortalError.link }
        guard received == count else { return nil }
        headers = fields
        body = Data(bytes[end.upperBound...])
    }
}
