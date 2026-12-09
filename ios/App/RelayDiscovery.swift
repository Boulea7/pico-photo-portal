import Foundation
import SwiftUI

final class RelayDiscovery: NSObject, ObservableObject, NetServiceBrowserDelegate, NetServiceDelegate {
    struct Found: Identifiable {
        let id: String
        let address: String
    }
    @Published private(set) var results: [Found] = []
    @Published private(set) var searching = false
    @Published private(set) var message: String?
    private let browser = NetServiceBrowser()
    private var pending: [NetService] = []

    func start() {
        guard !searching else { return }
        results.removeAll()
        message = nil
        searching = true
        browser.delegate = self
        browser.searchForServices(ofType: "_photoportal._tcp.", inDomain: "local.")
    }

    func stop() {
        browser.stop()
        pending.forEach { $0.stop() }
        pending.removeAll()
        searching = false
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didFind service: NetService, moreComing: Bool) {
        pending.append(service)
        service.delegate = self
        service.resolve(withTimeout: 5)
    }

    func netServiceDidResolveAddress(_ sender: NetService) {
        guard let host = sender.hostName, sender.port > 0 else { return }
        var parts = URLComponents()
        parts.scheme = "http"
        parts.host = host
        parts.port = sender.port
        guard let address = try? LocalRelay.origin(parts) else { return }
        results.removeAll { $0.id == sender.name }
        results.append(Found(id: sender.name, address: address.absoluteString))
        results.sort { $0.id < $1.id }
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didRemove service: NetService, moreComing: Bool) {
        results.removeAll { $0.id == service.name }
        pending.removeAll { $0 == service }
    }

    func netServiceBrowser(_ browser: NetServiceBrowser, didNotSearch errorDict: [String: NSNumber]) {
        searching = false
        message = "未能发现附近的中继。可手动填写局域网地址。"
    }
}
