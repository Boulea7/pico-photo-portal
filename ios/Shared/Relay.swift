import Darwin
import Foundation

enum PortalError: LocalizedError {
    case address, link, code, noPairing, expired, replacedPhoto, network, service, image, tooLarge, keychain, sharedPhoto

    var errorDescription: String? {
        switch self {
        case .address: return "请输入同一局域网上的 IP 地址或 .local 主机名。"
        case .link: return "请使用头显配对页显示的手机链接或二维码。"
        case .code: return "配对码无效或已过期，请检查头显上显示的八位配对码。"
        case .noPairing: return "请先打开「拾景」，在 PICO 的「附近手机」中选这部手机并确认连接，再回到「照片」分享这张照片。"
        case .expired: return "这次连接已结束。请在 PICO 的「附近手机」中重新选择这部手机，或打开连接设置手动配对。"
        case .replacedPhoto: return "已换成另一张照片。"
        case .network: return "未能连接中继。请检查同一 Wi-Fi、局域网权限和中继地址。"
        case .service: return "中继未确认操作，请稍后再试。"
        case .image: return "这张照片无法读取，请选择另一张照片。"
        case .tooLarge: return "照片超过 12 MiB，请选择较小的图片。"
        case .sharedPhoto: return "无法共享这张照片。请确认拾景和分享扩展已签名到同一 App Group。"
        case .keychain: return "无法访问共享钥匙串，请确认设备已解锁，两个目标已使用同一开发团队签名。"
        }
    }
}

enum LocalRelay {
    static func address(_ text: String) throws -> URL {
        let input = text.trimmingCharacters(in: .whitespacesAndNewlines)
        let value = input.contains("://") ? input : "http://" + input
        guard var parts = URLComponents(string: value),
              ["", "/"].contains(parts.path), parts.query == nil, parts.fragment == nil else {
            throw PortalError.address
        }
        if parts.port == nil { parts.port = 8787 }
        return try origin(parts)
    }

    static func origin(_ parts: URLComponents) throws -> URL {
        guard let scheme = parts.scheme?.lowercased(), ["http", "https"].contains(scheme),
              let host = parts.host, isPrivateHost(host),
              parts.user == nil, parts.password == nil,
              parts.port.map({ (1...65535).contains($0) }) ?? true else { throw PortalError.address }
        var root = URLComponents()
        root.scheme = scheme
        // Bonjour returns absolute DNS names. HTTP relay Host checks expect the normalized name.
        root.host = host.hasSuffix(".") ? String(host.dropLast()) : host
        root.port = parts.port
        guard let url = root.url else { throw PortalError.address }
        return url
    }

    private static func isPrivateHost(_ host: String) -> Bool {
        let name = host.trimmingCharacters(in: CharacterSet(charactersIn: "[]")).lowercased()
        let dns = name.hasSuffix(".") ? String(name.dropLast()) : name
        if dns == "localhost" || (dns.hasSuffix(".local") && dns.utf8.allSatisfy({
            (97...122).contains($0) || (48...57).contains($0) || $0 == 45 || $0 == 46
        })) { return true }
        var v4 = in_addr()
        if inet_pton(AF_INET, name, &v4) == 1 {
            let bytes = withUnsafeBytes(of: v4) { Array($0) }
            return bytes[0] == 10 || bytes[0] == 127 ||
                (bytes[0] == 192 && bytes[1] == 168) ||
                (bytes[0] == 172 && (16...31).contains(bytes[1])) ||
                (bytes[0] == 169 && bytes[1] == 254)
        }
        var v6 = in6_addr()
        // Link-local Bonjour addresses may include an interface scope.
        let unscoped = String(name.prefix { $0 != "%" })
        guard inet_pton(AF_INET6, unscoped, &v6) == 1 else { return false }
        let bytes = withUnsafeBytes(of: v6) { Array($0) }
        return (bytes.dropLast().allSatisfy { $0 == 0 } && bytes.last == 1) ||
            (bytes[0] & 0xfe == 0xfc) ||
            (bytes[0] == 0xfe && bytes[1] & 0xc0 == 0x80)
    }
}

struct Pairing: Codable, Equatable {
    let origin: URL
    let id: String
    let token: String
    let pull: Pull?

    struct Pull: Codable, Equatable {
        let token: String
        let port: UInt16
        let expires: Date
        let samples: Set<String>
        var active: Bool { expires > Date() }
    }

    init(origin: URL, id: String, token: String, pull: Pull? = nil) throws {
        func safeIdentifier(_ value: String) -> Bool {
            !value.isEmpty && value.count <= 256 && value.utf8.allSatisfy {
                (65...90).contains($0) || (97...122).contains($0) || (48...57).contains($0) ||
                    $0 == 45 || $0 == 95
            }
        }
        guard safeIdentifier(id), safeIdentifier(token) else { throw PortalError.link }
        self.origin = origin
        self.id = id
        self.token = token
        self.pull = pull
    }

    static func link(_ text: String) throws -> Pairing {
        let input = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard let parts = URLComponents(string: input), ["/phone", "/phone/"].contains(parts.path),
              parts.query == nil, let fragment = parts.percentEncodedFragment else { throw PortalError.link }
        var query = URLComponents()
        query.percentEncodedQuery = fragment
        let items = query.queryItems ?? []
        guard items.count == 2,
              let id = items.first(where: { $0.name == "s" })?.value,
              let token = items.first(where: { $0.name == "t" })?.value else { throw PortalError.link }
        return try Pairing(origin: LocalRelay.origin(parts), id: id, token: token)
    }
}

struct RelaySnapshot: Decodable {
    struct State: Decodable {
        struct Photo: Decodable { let id: String }
        let phase: String
        let photo: Photo?
    }
    let seq: Int
    let state: State
}

struct CatalogPhoto: Decodable, Identifiable {
    let id: String
    let title: String
    let url: String
    let sha256: String
}

struct UploadPhoto {
    static let maxBytes = 12 * 1024 * 1024
    let data: Data
    let mime: String
}

private final class NoRedirects: NSObject, URLSessionTaskDelegate {
    // Pairing codes and selected photos belong only to the explicitly paired origin.
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

enum Relay {
    private static let network: URLSession = {
        let configuration = URLSessionConfiguration.ephemeral
        configuration.urlCache = nil
        configuration.httpCookieStorage = nil
        configuration.urlCredentialStorage = nil
        configuration.allowsCellularAccess = false
        configuration.timeoutIntervalForRequest = 30
        return URLSession(configuration: configuration, delegate: NoRedirects(), delegateQueue: nil)
    }()

    static func pair(address: URL, code: String) async throws -> Pairing {
        let compact = code.uppercased().filter { $0 != "-" && !$0.isWhitespace }
        guard compact.count == 8 && compact.utf8.allSatisfy({
            (65...90).contains($0) || (48...57).contains($0)
        }) else { throw PortalError.code }
        let pretty = String(compact.prefix(4)) + "-" + String(compact.suffix(4))
        var req = URLRequest(url: address.appendingPathComponent("api/pair"))
        req.httpMethod = "POST"
        req.httpBody = try JSONEncoder().encode(["code": pretty])
        req.setValue("application/json", forHTTPHeaderField: "Content-Type")
        let (data, response) = try await fetch(req)
        guard response.statusCode != 400, response.statusCode != 403, response.statusCode != 404,
              response.statusCode != 429 else { throw PortalError.code }
        try validate(response)
        struct Grant: Decodable { let id: String; let phoneToken: String }
        let grant = try decode(Grant.self, data)
        return try Pairing(origin: address, id: grant.id, token: grant.phoneToken)
    }

    static func snapshot(_ pairing: Pairing, after: Int? = nil) async throws -> RelaySnapshot {
        var req = request(pairing, endpoint: "events")
        if let after {
            req.url?.append(queryItems: [URLQueryItem(name: "after", value: String(after)),
                                         URLQueryItem(name: "wait", value: "18000")])
        }
        let (data, response) = try await fetch(req)
        try validate(response)
        return try decode(RelaySnapshot.self, data)
    }

    static func stage(_ photo: UploadPhoto, pairing: Pairing) async throws -> RelaySnapshot {
        guard !photo.data.isEmpty, photo.data.count <= UploadPhoto.maxBytes else { throw PortalError.tooLarge }
        var req = request(pairing, endpoint: "photo")
        req.httpMethod = "POST"
        req.httpBody = photo.data
        req.setValue(photo.mime, forHTTPHeaderField: "Content-Type")
        let (data, response) = try await fetch(req)
        try validate(response)
        let snapshot = try decode(RelaySnapshot.self, data)
        guard snapshot.state.photo != nil else { throw PortalError.service }
        return snapshot
    }

    static func currentPhoto(_ id: String, pairing: Pairing) async throws -> Data {
        var req = request(pairing, endpoint: "photo")
        req.url?.appendPathComponent(id)
        let (data, response) = try await fetch(req)
        if response.statusCode == 404 { throw PortalError.replacedPhoto }
        try validate(response)
        guard data.count <= UploadPhoto.maxBytes, response.mimeType?.hasPrefix("image/") == true else {
            throw PortalError.image
        }
        return data
    }

    static func catalog(_ pairing: Pairing) async throws -> [CatalogPhoto] {
        struct Catalog: Decodable { let photos: [CatalogPhoto] }
        let req = URLRequest(url: pairing.origin.appendingPathComponent("assets/catalog.json"))
        let (data, response) = try await fetch(req)
        try validate(response)
        return try decode(Catalog.self, data).photos
    }

    static func sample(_ entry: CatalogPhoto, pairing: Pairing) async throws -> UploadPhoto {
        guard entry.url.hasPrefix("/assets/"), !entry.url.dropFirst(8).contains("/"),
              !entry.url.contains(".."), !entry.url.contains("%"), !entry.url.contains("?"),
              !entry.url.contains("#") else { throw PortalError.service }
        let url = pairing.origin.appendingPathComponent(String(entry.url.dropFirst()))
        let (data, response) = try await fetch(URLRequest(url: url))
        try validate(response)
        guard data.count <= UploadPhoto.maxBytes, PhotoPreparation.digest(data) == entry.sha256,
              let mime = response.mimeType, ["image/jpeg", "image/png", "image/webp"].contains(mime) else {
            throw PortalError.image
        }
        return UploadPhoto(data: data, mime: mime)
    }

    private static func request(_ pairing: Pairing, endpoint: String) -> URLRequest {
        var req = URLRequest(url: pairing.origin.appendingPathComponent("api/sessions")
            .appendingPathComponent(pairing.id).appendingPathComponent(endpoint))
        req.setValue("Bearer " + pairing.token, forHTTPHeaderField: "Authorization")
        return req
    }

    private static func fetch(_ req: URLRequest) async throws -> (Data, HTTPURLResponse) {
        do {
            let (data, response) = try await network.data(for: req)
            guard let http = response as? HTTPURLResponse else { throw PortalError.network }
            return (data, http)
        } catch {
            if Task.isCancelled { throw CancellationError() }
            throw PortalError.network
        }
    }

    private static func validate(_ response: HTTPURLResponse) throws {
        switch response.statusCode {
        case 200..<300: return
        case 401, 403, 404, 410: throw PortalError.expired
        case 413: throw PortalError.tooLarge
        case 415: throw PortalError.image
        default: throw PortalError.service
        }
    }

    private static func decode<T: Decodable>(_ type: T.Type, _ data: Data) throws -> T {
        guard let result = try? JSONDecoder().decode(type, from: data) else { throw PortalError.service }
        return result
    }
}
