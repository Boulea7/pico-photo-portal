import CoreGraphics
import Foundation
import ImageIO
import UniformTypeIdentifiers

private enum CheckFailure: Error { case failed(String) }

private func check(_ condition: Bool, _ message: String) throws {
    if !condition { throw CheckFailure.failed(message) }
}

private func rejects(_ operation: () throws -> Void, _ message: String) throws {
    do { try operation() } catch { return }
    throw CheckFailure.failed(message)
}

@main
enum NativeChecks {
    static func main() async {
        do {
            try addressChecks()
            let fixture = try await imageChecks()
            print("PASS  local pairing addresses, fragment parsing, HEIC and metadata, system item providers, exact sample bytes")
            let args = CommandLine.arguments.dropFirst()
            if args.count == 2, args.first == "--relay", let value = args.last {
                let origin = try LocalRelay.address(value)
                try await relayChecks(origin, fixture: fixture)
                print("PASS  relay code and QR pairing, catalog bytes, staged upload, snapshot and original image readback")
            } else if !args.isEmpty { throw CheckFailure.failed("Usage: check.sh [--relay http://127.0.0.1:PORT]") }
        } catch CheckFailure.failed(let label) {
            print("FAIL  " + label)
            exit(1)
        } catch {
            // Remote payloads may contain credentials. Report only the failure category.
            print("FAIL  " + ((error as? PortalError)?.localizedDescription ?? "Unexpected check failure"))
            exit(1)
        }
    }

    private static func addressChecks() throws {
        for host in ["10.1.2.3", "172.31.2.3", "192.168.1.2", "127.0.0.1", "relay.local",
                     "relay.local.", "[fd10::1234]", "[::1]", "[fe80::1]"] {
            let origin = try LocalRelay.address(host)
            try check(origin.port == 8787, "default relay port")
        }
        let bonjour = try LocalRelay.address("relay.local.")
        try check(bonjour.host() == "relay.local", "Bonjour DNS target canonicalized in Host header")
        for host in ["https://example.org", "8.8.8.8", "172.32.0.1", "[2001:4860::1]", "ftp://relay.local",
                     "http://user@relay.local", "relay.local/extra", "relay.local/a?b=c"] {
            try rejects({ _ = try LocalRelay.address(host) }, "rejected out-of-scope origin")
        }
        let id = UUID().uuidString
        let token = UUID().uuidString
        let text = "http://relay.local:8787/phone/#s=" + id + "&t=" + token
        let pairing = try Pairing.link(text)
        try check(pairing.id == id && pairing.token == token && pairing.origin.path.isEmpty,
                  "pairing fragment remains local")
        try rejects({ _ = try Pairing.link(text + "&s=extra") }, "ambiguous pairing fragment")
        try rejects({ _ = try Pairing.link(text.replacingOccurrences(of: "/phone/", with: "/viewer/")) },
                    "rejected viewer credential")
    }

    private static func imageChecks() async throws -> UploadPhoto {
        let ctx = CGContext(data: nil, width: 4000, height: 1000, bitsPerComponent: 8, bytesPerRow: 0,
                            space: CGColorSpaceCreateDeviceRGB(), bitmapInfo: CGImageAlphaInfo.noneSkipLast.rawValue)!
        ctx.setFillColor(red: 0.2, green: 0.5, blue: 0.3, alpha: 1)
        ctx.fill(CGRect(x: 0, y: 0, width: 4000, height: 1000))
        let data = NSMutableData()
        let dest = CGImageDestinationCreateWithData(data, UTType.jpeg.identifier as CFString, 1, nil)!
        let props: [CFString: Any] = [kCGImagePropertyOrientation: 6,
            kCGImagePropertyGPSDictionary: [kCGImagePropertyGPSLatitude: 1, kCGImagePropertyGPSLatitudeRef: "N",
                                            kCGImagePropertyGPSLongitude: 1, kCGImagePropertyGPSLongitudeRef: "E"],
            kCGImagePropertyExifDictionary: [kCGImagePropertyExifUserComment: "synthetic-test-marker"]]
        CGImageDestinationAddImage(dest, ctx.makeImage()!, props as CFDictionary)
        try check(CGImageDestinationFinalize(dest), "synthetic fixture")
        let bytes = data as Data
        let initial = CGImageSourceCreateWithData(bytes as CFData, nil)!
        let before = CGImageSourceCopyPropertiesAtIndex(initial, 0, nil)! as NSDictionary
        try check(before[kCGImagePropertyGPSDictionary] != nil, "fixture carries synthetic GPS")
        let photo = try PhotoPreparation.prepare(data: bytes, knownDigests: [])
        let prepared = CGImageSourceCreateWithData(photo.data as CFData, nil)!
        let after = CGImageSourceCopyPropertiesAtIndex(prepared, 0, nil)! as NSDictionary
        let exif = after[kCGImagePropertyExifDictionary] as? NSDictionary
        try check(after[kCGImagePropertyPixelWidth] as? Int == 768 &&
                  after[kCGImagePropertyPixelHeight] as? Int == 3072, "upright 3072px thumbnail")
        try check(after[kCGImagePropertyGPSDictionary] == nil && exif?[kCGImagePropertyExifUserComment] == nil,
                  "GPS and EXIF user comment removed")
        try check(after[kCGImagePropertyOrientation] as? Int ?? 1 == 1, "pixels have display orientation")
        let heicData = NSMutableData()
        guard let heic = CGImageDestinationCreateWithData(heicData, UTType.heic.identifier as CFString, 1, nil) else {
            throw CheckFailure.failed("HEIC fixture encoder")
        }
        CGImageDestinationAddImage(heic, ctx.makeImage()!, props as CFDictionary)
        try check(CGImageDestinationFinalize(heic), "synthetic iPhone HEIC")
        let converted = try PhotoPreparation.prepare(data: heicData as Data, knownDigests: [])
        let heicOutput = CGImageSourceCreateWithData(converted.data as CFData, nil)!
        let heicProps = CGImageSourceCopyPropertiesAtIndex(heicOutput, 0, nil)! as NSDictionary
        try check(converted.mime == "image/jpeg" && heicProps[kCGImagePropertyGPSDictionary] == nil &&
                  heicProps[kCGImagePropertyPixelWidth] as? Int == 768 &&
                  heicProps[kCGImagePropertyPixelHeight] as? Int == 3072, "oriented HEIC to private JPEG")

        let digest = PhotoPreparation.digest(photo.data)
        let exact = try PhotoPreparation.prepare(data: photo.data, knownDigests: [digest])
        try check(exact.data == photo.data && exact.mime == "image/jpeg", "known JPEG data preserved")
        let file = FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString).appendingPathExtension("jpg")
        try photo.data.write(to: file)
        defer { try? FileManager.default.removeItem(at: file) }
        let providerPhoto = try PhotoPreparation.prepare(file: file, knownDigests: [digest])
        try check(providerPhoto.data == photo.data, "known file representation preserved")
        let fileProvider = NSItemProvider()
        fileProvider.registerFileRepresentation(forTypeIdentifier: UTType.jpeg.identifier, fileOptions: [], visibility: .all) {
            reply in reply(file, false, nil); return nil
        }
        let fromFileProvider = try await PhotoPreparation.prepare(provider: fileProvider, knownDigests: [digest])
        try check(fromFileProvider.data == photo.data, "Photos extension file provider path")
        let dataProvider = NSItemProvider()
        dataProvider.registerDataRepresentation(forTypeIdentifier: UTType.jpeg.identifier, visibility: .all) {
            reply in reply(bytes, nil); return nil
        }
        let fromDataProvider = try await PhotoPreparation.prepare(provider: dataProvider, knownDigests: [])
        try check(fromDataProvider.data == photo.data, "Photos extension data provider path")
        try rejects({ _ = try PhotoPreparation.prepare(data: Data([0, 1, 2]), knownDigests: []) }, "invalid image")
        return photo
    }

    private static func relayChecks(_ origin: URL, fixture: UploadPhoto) async throws {
        struct Session: Decodable { let id: String; let phoneToken: String; let pairCode: String; let phoneUrl: String }
        var create = URLRequest(url: origin.appendingPathComponent("api/sessions"))
        create.httpMethod = "POST"
        let (data, response) = try await URLSession.shared.data(for: create)
        try check((response as? HTTPURLResponse).map { (200..<300).contains($0.statusCode) } == true, "new test session")
        let session = try JSONDecoder().decode(Session.self, from: data)
        let grant = try await Relay.pair(address: origin, code: session.pairCode)
        // The viewer may publish a preferred LAN hostname even when the test connects over loopback.
        let link = try Pairing.link(session.phoneUrl)
        try check(link.id == session.id && link.token == session.phoneToken &&
                  grant.id == session.id && grant.token == session.phoneToken, "both native pairing routes")
        let catalog = try await Relay.catalog(grant)
        guard let entry = catalog.first else { throw CheckFailure.failed("catalog has an original sample") }
        let original = try await Relay.sample(entry, pairing: grant)
        try check(PhotoPreparation.digest(original.data) == entry.sha256, "catalog SHA-256")
        for photo in [original, fixture] {
            let staged = try await Relay.stage(photo, pairing: grant)
            guard let id = staged.state.photo?.id else { throw CheckFailure.failed("staged photo ID") }
            let snapshot = try await Relay.snapshot(grant)
            try check(snapshot.state.phase == "staged" && snapshot.state.photo?.id == id,
                      "selected image staged without a second phone action")
            let received = try await Relay.currentPhoto(id, pairing: grant)
            try check(received == photo.data, "exact image readback")
        }
    }
}
