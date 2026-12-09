import CoreGraphics
import CryptoKit
import Foundation
import ImageIO
import UniformTypeIdentifiers

enum PhotoPreparation {
    static func digest(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }

    static func prepare(file: URL, knownDigests: Set<String>) throws -> UploadPhoto {
        guard let source = CGImageSourceCreateWithURL(file as CFURL, [kCGImageSourceShouldCache: false] as CFDictionary) else {
            throw PortalError.image
        }
        let size = try? file.resourceValues(forKeys: [.fileSizeKey]).fileSize
        return try prepare(source: source, count: size, knownDigests: knownDigests) {
            try Data(contentsOf: file, options: .alwaysMapped)
        }
    }

    static func prepare(data: Data, knownDigests: Set<String>) throws -> UploadPhoto {
        guard let source = CGImageSourceCreateWithData(data as CFData, [kCGImageSourceShouldCache: false] as CFDictionary) else {
            throw PortalError.image
        }
        return try prepare(source: source, count: data.count, knownDigests: knownDigests) { data }
    }

    private static func prepare(source: CGImageSource, count: Int?, knownDigests: Set<String>,
                                bytes: () throws -> Data) throws -> UploadPhoto {
        // The relay identifies its published spatial scenes by the exact source bytes.
        if let count, count <= UploadPhoto.maxBytes, !knownDigests.isEmpty,
           let type = CGImageSourceGetType(source), let mime = UTType(type as String)?.preferredMIMEType,
           ["image/jpeg", "image/png", "image/webp"].contains(mime),
           let original = try? bytes(), knownDigests.contains(digest(original)) {
            return UploadPhoto(data: original, mime: mime)
        }
        return try jpeg(source)
    }

    static func prepare(provider: NSItemProvider, knownDigests: Set<String>) async throws -> UploadPhoto {
        guard let type = provider.registeredTypeIdentifiers.first(where: {
            UTType($0)?.conforms(to: .image) == true
        }) else { throw PortalError.image }
        if let file: UploadPhoto = try await withCheckedThrowingContinuation({ continuation in
            provider.loadFileRepresentation(forTypeIdentifier: type) { url, _ in
                guard let url else { continuation.resume(returning: nil); return }
                // The provider can remove this file as soon as its callback returns.
                continuation.resume(with: Result { try prepare(file: url, knownDigests: knownDigests) })
            }
        }) { return file }
        return try await withCheckedThrowingContinuation { continuation in
            provider.loadDataRepresentation(forTypeIdentifier: type) { data, _ in
                guard let data else { continuation.resume(throwing: PortalError.image); return }
                continuation.resume(with: Result { try prepare(data: data, knownDigests: knownDigests) })
            }
        }
    }

    private static func jpeg(_ source: CGImageSource) throws -> UploadPhoto {
        guard CGImageSourceGetCount(source) > 0 else { throw PortalError.image }
        let index = CGImageSourceGetPrimaryImageIndex(source)
        let options: [CFString: Any] = [kCGImageSourceCreateThumbnailFromImageAlways: true,
                                        kCGImageSourceCreateThumbnailWithTransform: true,
                                        kCGImageSourceShouldCacheImmediately: true,
                                        kCGImageSourceThumbnailMaxPixelSize: 3072]
        guard let image = CGImageSourceCreateThumbnailAtIndex(source, index, options as CFDictionary) else {
            throw PortalError.image
        }
        // A fresh destination keeps the displayed orientation and omits the original EXIF/GPS fields.
        let output = NSMutableData()
        guard let destination = CGImageDestinationCreateWithData(output, UTType.jpeg.identifier as CFString, 1, nil) else {
            throw PortalError.image
        }
        CGImageDestinationAddImage(destination, image, [kCGImageDestinationLossyCompressionQuality: 0.88] as CFDictionary)
        guard CGImageDestinationFinalize(destination) else { throw PortalError.image }
        guard output.length <= UploadPhoto.maxBytes else { throw PortalError.tooLarge }
        return UploadPhoto(data: output as Data, mime: "image/jpeg")
    }
}
