import Foundation

struct SharedPhoto: Codable {
    let revision: String
    let data: Data
    let mime: String

    private static func file(_ pairing: Pairing) throws -> URL {
        guard let group = Bundle.main.object(forInfoDictionaryKey: "PortalPhotoGroup") as? String,
              var directory = FileManager.default.containerURL(forSecurityApplicationGroupIdentifier: group) else {
            throw PortalError.sharedPhoto
        }
        directory.appendPathComponent("PhotoOutbox", isDirectory: true)
        try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
        var values = URLResourceValues()
        values.isExcludedFromBackup = true
        try directory.setResourceValues(values)
        // A share extension finishing late cannot overwrite a different headset's selection.
        let digest = PhotoPreparation.digest(Data((pairing.id + ":" + (pairing.pull?.token ?? pairing.token)).utf8))
        return directory.appendingPathComponent(digest)
    }

    static func save(_ photo: UploadPhoto, for pairing: Pairing) throws -> SharedPhoto {
        guard pairing.pull?.active == true else { throw PortalError.expired }
        let item = SharedPhoto(revision: UUID().uuidString, data: photo.data, mime: photo.mime)
        let encoder = PropertyListEncoder()
        encoder.outputFormat = .binary
        try encoder.encode(item).write(to: file(pairing), options: [.atomic, .completeFileProtection])
        return item
    }

    static func load(_ pairing: Pairing) throws -> SharedPhoto? {
        let url = try file(pairing)
        guard FileManager.default.fileExists(atPath: url.path) else { return nil }
        let data = try Data(contentsOf: url, options: .mappedIfSafe)
        return try PropertyListDecoder().decode(SharedPhoto.self, from: data)
    }

    static func clear(_ pairing: Pairing) throws {
        let url = try file(pairing)
        if FileManager.default.fileExists(atPath: url.path) { try FileManager.default.removeItem(at: url) }
    }
}
