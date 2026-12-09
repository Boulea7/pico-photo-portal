#!/usr/bin/env swift
import AppKit

// Use a real, measured rectangle so the headset can reuse its three-corner
// alignment on a stationary monitor. A CSS inch is not a physical inch here.
struct DisplayTarget {
    let size: NSSize
    let estimatedMillimetres: NSSize

    init?(screen: NSScreen, aspect: CGFloat) {
        guard let number = screen.deviceDescription[NSDeviceDescriptionKey("NSScreenNumber")] as? NSNumber,
              aspect.isFinite, aspect > 0 else { return nil }
        let id = number.uint32Value
        let millimetres = CGDisplayScreenSize(id)
        let rotated = Int(CGDisplayRotation(id)).isMultiple(of: 180) == false
        let width = rotated ? millimetres.height : millimetres.width
        let height = rotated ? millimetres.width : millimetres.height
        guard width > 0, height > 0, screen.frame.width > 0, screen.frame.height > 0 else { return nil }
        let longest: CGFloat = 180
        let w = min(longest, longest * aspect)
        let h = w / aspect
        // Match the headset's 18–230 mm side limits, even for tall panoramas.
        guard min(w, h) >= 18 else { return nil }
        size = NSSize(width: w * screen.frame.width / width, height: h * screen.frame.height / height)
        estimatedMillimetres = NSSize(width: w, height: h)
    }
}

final class MarkedPhoto: NSView {
    static let margin: CGFloat = 18
    let photo: NSImage
    init(photo: NSImage) {
        self.photo = photo
        super.init(frame: .zero)
        setAccessibilityElement(true)
        setAccessibilityLabel("对齐相框，1 左上、2 右上、3 右下")
    }
    required init?(coder: NSCoder) { nil }

    override func draw(_ dirtyRect: NSRect) {
        NSColor(calibratedWhite: 0.12, alpha: 1).setFill()
        bounds.fill()
        let area = bounds.insetBy(dx: Self.margin, dy: Self.margin)
        photo.draw(in: area)
        // The badge centres are the measured corners. Leave them in the frame
        // across both light and dark photos, without modifying the source file.
        let marks = [
            (1, NSPoint(x: area.minX, y: area.maxY)),
            (2, NSPoint(x: area.maxX, y: area.maxY)),
            (3, NSPoint(x: area.maxX, y: area.minY))
        ]
        for (number, point) in marks {
            let radius: CGFloat = 9
            let badge = NSBezierPath(ovalIn: NSRect(x: point.x - radius, y: point.y - radius,
                                                     width: radius * 2, height: radius * 2))
            NSColor.black.setFill()
            badge.fill()
            NSColor.white.setStroke()
            badge.lineWidth = 1.8
            badge.stroke()
            let value = NSAttributedString(string: String(number), attributes: [
                .font: NSFont.monospacedDigitSystemFont(ofSize: 12, weight: .bold), .foregroundColor: NSColor.white
            ])
            let size = value.size()
            value.draw(at: NSPoint(x: point.x - size.width / 2, y: point.y - size.height / 2))
        }
    }
}

final class PhotoWindow: NSObject, NSApplicationDelegate, NSWindowDelegate {
    let photo: NSImage
    let name: String
    let aspect: CGFloat
    var window: NSWindow?

    init(photo: NSImage, name: String) {
        self.photo = photo
        self.name = name
        self.aspect = photo.size.width / photo.size.height
    }

    func applicationDidFinishLaunching(_ notification: Notification) {
        guard let screen = NSScreen.main, let target = DisplayTarget(screen: screen, aspect: aspect) else {
            fputs("无法取得有效的屏幕尺寸，或照片太窄，不能在该屏幕上标定。\n", stderr)
            NSApp.terminate(nil)
            return
        }
        let window = NSWindow(contentRect: NSRect(origin: .zero, size: target.size),
                              styleMask: [.titled, .closable, .miniaturizable],
                              backing: .buffered, defer: false, screen: screen)
        window.title = "拾景 · " + name
        window.contentView = MarkedPhoto(photo: photo)
        resize(window, for: target)
        window.delegate = self
        window.isReleasedWhenClosed = false
        window.center()
        self.window = window
        NSApp.activate(ignoringOtherApps: true)
        window.makeKeyAndOrderFront(nil)
    }

    func windowDidChangeScreen(_ notification: Notification) {
        guard let window, let screen = window.screen, let target = DisplayTarget(screen: screen, aspect: aspect) else { return }
        resize(window, for: target)
    }

    private func resize(_ window: NSWindow, for target: DisplayTarget) {
        let margin = 2 * MarkedPhoto.margin
        window.setContentSize(NSSize(width: target.size.width + margin, height: target.size.height + margin))
    }

    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }
}

let args = CommandLine.arguments.dropFirst()
let paths = args.filter { $0 != "--measure" }
guard paths.count <= 1 else { fputs("Usage: swift macos/display-photo.swift [--measure] [photo]\n", stderr); exit(2) }
let root = URL(fileURLWithPath: #filePath).deletingLastPathComponent().deletingLastPathComponent()
let url = paths.first.map { URL(fileURLWithPath: $0) } ?? root.appendingPathComponent("assets/naiwa-laugh.jpg")
guard let photo = NSImage(contentsOf: url), photo.size.width > 0, photo.size.height > 0 else {
    fputs("无法打开指定照片。\n", stderr)
    exit(1)
}
let app = NSApplication.shared
if args.contains("--measure") {
    guard let screen = NSScreen.main, let target = DisplayTarget(screen: screen, aspect: photo.size.width / photo.size.height) else { exit(1) }
    print(String(format: "%.1f × %.1f mm (%.1f × %.1f pt)", target.estimatedMillimetres.width,
                 target.estimatedMillimetres.height, target.size.width, target.size.height))
} else {
    let title = url.lastPathComponent == "naiwa-laugh.jpg" ? "奶蛙捧腹大笑" : url.deletingPathExtension().lastPathComponent
    let delegate = PhotoWindow(photo: photo, name: title)
    app.setActivationPolicy(.regular)
    app.delegate = delegate
    withExtendedLifetime(delegate) { app.run() }
}
