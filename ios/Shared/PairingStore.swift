import Foundation
import Security

enum PairingStore {
    private static func query() throws -> [String: Any] {
        guard let group = Bundle.main.object(forInfoDictionaryKey: "PortalKeychainGroup") as? String,
              !group.isEmpty else { throw PortalError.keychain }
        return [kSecClass as String: kSecClassGenericPassword,
                kSecAttrAccessGroup as String: group,
                kSecAttrService as String: "photoportal.pairing",
                kSecAttrAccount as String: "active"]
    }

    static func load() throws -> Pairing? {
        var attributes = try query()
        attributes[kSecReturnData as String] = true
        attributes[kSecMatchLimit as String] = kSecMatchLimitOne
        var found: CFTypeRef?
        let status = SecItemCopyMatching(attributes as CFDictionary, &found)
        if status == errSecItemNotFound { return nil }
        guard status == errSecSuccess, let data = found as? Data,
              let value = try? JSONDecoder().decode(Pairing.self, from: data) else { throw PortalError.keychain }
        return value
    }

    static func save(_ pairing: Pairing) throws {
        let attributes = try query()
        let data = try JSONEncoder().encode(pairing)
        let updated: [String: Any] = [kSecValueData as String: data,
                                      kSecAttrAccessible as String: kSecAttrAccessibleWhenUnlockedThisDeviceOnly]
        let result = SecItemUpdate(attributes as CFDictionary, updated as CFDictionary)
        if result == errSecSuccess { return }
        guard result == errSecItemNotFound,
              SecItemAdd(attributes.merging(updated) { _, new in new } as CFDictionary, nil) == errSecSuccess else {
            throw PortalError.keychain
        }
    }

    static func remove() throws {
        let status = SecItemDelete(try query() as CFDictionary)
        guard status == errSecSuccess || status == errSecItemNotFound else { throw PortalError.keychain }
    }
}
