import Foundation
import Network
import Security
import SwiftUI
import UIKit

@MainActor
final class NearbyPhone: ObservableObject {
    @Published private(set) var invitation: NearbyInvitation?
    @Published private(set) var advertisedName: String?
    @Published private(set) var problem: String?
    @Published private(set) var name: String
    @Published private(set) var enabled: Bool
    var canPresent = true
    var pairing: Pairing?
    var photo: SharedPhoto?
    var onReceipt: ((String) -> Void)?
    var onDisconnect: ((Pairing) throws -> Void)?

    #if targetEnvironment(simulator)
    private static let loopbackTest = ProcessInfo.processInfo.environment["PHOTO_PORTAL_SIM_LOOPBACK"] == "1"
    #else
    private static let loopbackTest = false
    #endif
    private var foreground = false
    private var listener: NWListener?
    private var clients: [ObjectIdentifier: NWConnection] = [:]
    private var deadlines: [ObjectIdentifier: DispatchWorkItem] = [:]
    private var awaiting: NWConnection?
    private let defaults = UserDefaults.standard

    init() {
        enabled = defaults.object(forKey: "nearbyEnabled") as? Bool ?? true
        let device = UIDevice.current.name
        let suggested = device == "iPhone" ? "iPhone \(UUID().uuidString.prefix(4))" : device
        let clean = suggested.components(separatedBy: .controlCharacters).joined().trimmingCharacters(in: .whitespacesAndNewlines)
        var initial = ""
        for letter in clean {
            guard initial.utf8.count + String(letter).utf8.count <= 50 else { break }
            initial.append(letter)
        }
        name = defaults.string(forKey: "nearbyName") ?? (initial.isEmpty ? "iPhone" : initial)
        defaults.set(name, forKey: "nearbyName")
    }

    func configure(enabled: Bool, name: String) {
        let value = name.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !value.isEmpty, value.utf8.count <= 50,
              !value.unicodeScalars.contains(where: CharacterSet.controlCharacters.contains) else { return }
        guard self.enabled != enabled || self.name != value || problem != nil else { return }
        self.enabled = enabled
        self.name = value
        defaults.set(enabled, forKey: "nearbyEnabled")
        defaults.set(value, forKey: "nearbyName")
        stop()
        if foreground && enabled { start() }
    }

    func setForeground(_ active: Bool) {
        foreground = active
        if active && enabled { start() } else { stop() }
    }

    private func start() {
        guard listener == nil else { return }
        problem = nil
        let parameters = NWParameters.tcp
        parameters.allowLocalEndpointReuse = true
        // A simulator's isolated integration test can keep Bonjour and data on the Mac's loopback.
        parameters.requiredInterfaceType = Self.loopbackTest ? .loopback : .wifi
        do {
            // The headset retains this endpoint while the user switches to Photos and back.
            let port = pairing?.pull.flatMap { $0.active ? NWEndpoint.Port(rawValue: $0.port) : nil }
            let server = try NWListener(using: parameters, on: port ?? .any)
            listener = server
            server.service = NWListener.Service(name: name, type: "_pp-phone._tcp", domain: "local.")
            // Network.framework delivers all listener and connection callbacks on our main queue.
            server.serviceRegistrationUpdateHandler = { [weak self, weak server] change in
                MainActor.assumeIsolated {
                    guard let self, let server, self.listener === server else { return }
                    switch change {
                    case .add(.service(let name, _, _, _)): self.advertisedName = name; self.problem = nil
                    case .remove: self.advertisedName = nil
                    default: break
                    }
                }
            }
            server.stateUpdateHandler = { [weak self, weak server] state in
                MainActor.assumeIsolated {
                    guard let self, let server, self.listener === server else { return }
                    switch state {
                    case .failed: self.stop(); self.problem = Self.networkMessage
                    case .waiting: self.problem = Self.networkMessage
                    default: break
                    }
                }
            }
            server.newConnectionHandler = { [weak self, weak server] connection in
                MainActor.assumeIsolated {
                    guard let self, let server, self.listener === server, self.clients.count < 8 else {
                        connection.cancel(); return
                    }
                    self.accept(connection)
                }
            }
            server.start(queue: .main)
        } catch { problem = Self.networkMessage }
    }

    private static let networkMessage = "请连接 Wi-Fi，并在系统设置中允许拾景访问本地网络。"

    private func stop() {
        listener?.cancel()
        listener = nil
        for client in Array(clients.values) { close(client) }
        advertisedName = nil
        problem = nil
    }

    private func accept(_ client: NWConnection) {
        clients[ObjectIdentifier(client)] = client
        deadline(client, seconds: 5)
        client.stateUpdateHandler = { [weak self, weak client] state in
            MainActor.assumeIsolated {
                guard let self, let client else { return }
                switch state {
                case .ready: self.receive(client, bytes: Data())
                case .failed, .cancelled: self.close(client)
                default: break
                }
            }
        }
        client.start(queue: .main)
    }

    private func receive(_ client: NWConnection, bytes: Data) {
        client.receive(minimumIncompleteLength: 1, maximumLength: 4096) { [weak self, weak client] chunk, _, ended, error in
            MainActor.assumeIsolated {
                guard let self, let client, self.clients[ObjectIdentifier(client)] != nil else { return }
                guard error == nil, let chunk, !chunk.isEmpty else { self.close(client); return }
                let data = bytes + chunk
                do {
                    if let request = try PhoneRequest(data) { try self.handle(request, from: client) }
                    else if ended { self.close(client) }
                    else { self.receive(client, bytes: data) }
                } catch { self.reply(client, 400) }
            }
        }
    }

    private func handle(_ request: PhoneRequest, from client: NWConnection) throws {
        guard case .hostPort(let peer, _) = client.endpoint,
              NearbyInvitation.isOnLink(peer, path: client.currentPath, interfaceType: Self.loopbackTest ? .loopback : .wifi) else {
            reply(client, 403); return
        }
        if request.route == .connect {
            guard canPresent, awaiting == nil else { reply(client, 409); return }
            let value = try NearbyInvitation(body: request.body, peer: peer, allowLoopback: Self.loopbackTest)
            awaiting = client
            invitation = value
            deadline(client, seconds: 38)
            client.receive(minimumIncompleteLength: 1, maximumLength: 1) { [weak self, weak client] _, _, _, _ in
                MainActor.assumeIsolated {
                    guard let self, let client, self.awaiting === client else { return }
                    self.close(client)
                }
            }
            return
        }
        guard let pairing, let grant = pairing.pull, grant.active else { reply(client, 410); return }
        guard NearbyInvitation.matches(peer, origin: pairing.origin),
              let auth = request.headers["authorization"], Self.sameCredential(auth, "Bearer " + grant.token) else {
            reply(client, 403); return
        }
        switch request.route {
        case .photo:
            guard let photo else { reply(client, 204); return }
            let etag = "\"\(photo.revision)\""
            if request.headers["if-none-match"] == etag { reply(client, 304, etag: etag); return }
            reply(client, 200, data: photo.data, mime: photo.mime, etag: etag)
        case .ack:
            struct Receipt: Decodable { let revision: String }
            let receipt = try JSONDecoder().decode(Receipt.self, from: request.body)
            guard !receipt.revision.isEmpty, receipt.revision.utf8.count <= 96 else { throw PortalError.link }
            if receipt.revision == photo?.revision { onReceipt?(receipt.revision) }
            reply(client, 204)
        case .disconnect:
            do {
                guard let onDisconnect else { reply(client, 500); return }
                try onDisconnect(pairing)
                self.pairing = nil
                photo = nil
                reply(client, 204)
            } catch { reply(client, 500) }
        case .connect: break
        }
    }

    private static func sameCredential(_ left: String, _ right: String) -> Bool {
        guard left.utf8.count == right.utf8.count else { return false }
        return zip(left.utf8, right.utf8).reduce(UInt8(0)) { $0 | ($1.0 ^ $1.1) } == 0
    }

    func pullPairing(for invitation: NearbyInvitation) throws -> Pairing {
        guard invitation.id == self.invitation?.id, let port = listener?.port else { throw PortalError.network }
        var bytes = [UInt8](repeating: 0, count: 32)
        guard SecRandomCopyBytes(kSecRandomDefault, bytes.count, &bytes) == errSecSuccess else { throw PortalError.network }
        let token = Data(bytes).base64EncodedString().replacingOccurrences(of: "+", with: "-")
            .replacingOccurrences(of: "/", with: "_").replacingOccurrences(of: "=", with: "")
        let grant = Pairing.Pull(token: token, port: port.rawValue, expires: Date().addingTimeInterval(30 * 60), samples: invitation.samples)
        return try Pairing(origin: invitation.pairing.origin, id: invitation.pairing.id, token: invitation.pairing.token, pull: grant)
    }

    @discardableResult
    func answer(_ id: UUID, status: Int, pull: Pairing.Pull? = nil) -> Bool {
        guard id == invitation?.id, let client = awaiting else { return false }
        var fields = ["status": "accepted"]
        if let pull { fields["delivery"] = "pull"; fields["pullToken"] = pull.token }
        let data = status == 200 ? (try? JSONEncoder().encode(fields)) : nil
        reply(client, status, data: data ?? Data())
        return true
    }

    private func deadline(_ client: NWConnection, seconds: Int) {
        let key = ObjectIdentifier(client)
        deadlines[key]?.cancel()
        let timer = DispatchWorkItem { [weak self, weak client] in
            MainActor.assumeIsolated {
                guard let self, let client, self.clients[key] != nil else { return }
                self.reply(client, 408)
            }
        }
        deadlines[key] = timer
        DispatchQueue.main.asyncAfter(deadline: .now() + .seconds(seconds), execute: timer)
    }

    private func reply(_ client: NWConnection, _ status: Int, data: Data = Data(), mime: String = "application/json", etag: String? = nil) {
        if awaiting === client { awaiting = nil; invitation = nil }
        deadlines.removeValue(forKey: ObjectIdentifier(client))?.cancel()
        let word = [200: "OK", 204: "No Content", 304: "Not Modified", 400: "Bad Request", 403: "Forbidden",
                    408: "Request Timeout", 409: "Conflict", 410: "Gone", 500: "Internal Server Error"][status] ?? "Error"
        var header = "HTTP/1.1 \(status) \(word)\r\nCache-Control: no-store\r\nConnection: close\r\n"
        if status != 304 && status != 204 { header += "Content-Type: \(mime)\r\nContent-Length: \(data.count)\r\n" }
        if let etag { header += "ETag: \(etag)\r\n" }
        header += "\r\n"
        client.send(content: Data(header.utf8), completion: .idempotent)
        // The same photo buffer can serve a retry without an additional full-image allocation.
        client.send(content: data, contentContext: .finalMessage, isComplete: true, completion: .contentProcessed { [weak self, weak client] _ in
            MainActor.assumeIsolated {
                guard let self, let client else { return }
                self.close(client)
            }
        })
        let key = ObjectIdentifier(client)
        let timeout = DispatchWorkItem { [weak self, weak client] in
            guard let self, let client else { return }
            self.close(client)
        }
        deadlines[key] = timeout
        DispatchQueue.main.asyncAfter(deadline: .now() + 30, execute: timeout)
    }

    private func close(_ client: NWConnection) {
        let key = ObjectIdentifier(client)
        guard clients.removeValue(forKey: key) != nil else { return }
        deadlines.removeValue(forKey: key)?.cancel()
        if awaiting === client { awaiting = nil; invitation = nil }
        client.stateUpdateHandler = nil
        client.cancel()
    }
}
