import SwiftUI

struct PhotoFrame: View {
    let image: UIImage
    let deliveryStatus: String
    let busy: Bool
    let onExit: () -> Void
    let onPick: () -> Void
    let onEnd: () -> Void

    var body: some View {
        VStack(spacing: 2) {
            HStack {
                Button(action: onExit) { Label("退出查看", systemImage: "xmark") }
                    .buttonStyle(.bordered).accessibilityIdentifier("exitPhotoFrame")
                Spacer()
                VStack(alignment: .trailing, spacing: 2) {
                    Text(deliveryStatus).font(.subheadline.weight(.semibold)).lineLimit(1)
                    Text("1 左上 · 2 右上 · 3 右下").font(.caption).foregroundStyle(.secondary)
                }
            }.padding(.horizontal, 10).frame(height: 44)
            GeometryReader { area in
                let inset: CGFloat = 9
                let frame = CGRect(origin: .zero, size: area.size).insetBy(dx: inset, dy: inset)
                ZStack {
                    Color.black
                    // Use the same fixed rectangle for both aspect-fit and all three calibration points.
                    Image(uiImage: image).resizable().scaledToFit()
                        .frame(width: max(0, frame.width), height: max(0, frame.height))
                        .accessibilityLabel("当前选中的照片")
                    Canvas { context, _ in
                        let border = Path(frame)
                        context.stroke(border, with: .color(.black), lineWidth: 5)
                        context.stroke(border, with: .color(.white), lineWidth: 2)
                        let arm = min(34, max(8, min(frame.width, frame.height) / 5))
                        var corners = Path()
                        for (x, y, dx, dy) in [(frame.minX, frame.minY, arm, arm),
                                              (frame.maxX, frame.minY, -arm, arm),
                                              (frame.maxX, frame.maxY, -arm, -arm)] {
                            corners.move(to: CGPoint(x: x + dx, y: y))
                            corners.addLine(to: CGPoint(x: x, y: y))
                            corners.addLine(to: CGPoint(x: x, y: y + dy))
                        }
                        context.stroke(corners, with: .color(.black), style: StrokeStyle(lineWidth: 10, lineCap: .square, lineJoin: .miter))
                        context.stroke(corners, with: .color(.white), style: StrokeStyle(lineWidth: 4, lineCap: .square, lineJoin: .miter))
                    }.accessibilityHidden(true)
                    corner(1, "左上").position(x: frame.minX + 22, y: frame.minY + 23)
                    corner(2, "右上").position(x: frame.maxX - 22, y: frame.minY + 23)
                    corner(3, "右下").position(x: frame.maxX - 22, y: frame.maxY - 23)
                }
            }.padding(.horizontal, 2)
            HStack(spacing: 12) {
                Button(action: onPick) { Label("换一张照片", systemImage: "photo.on.rectangle") }
                    .buttonStyle(.borderedProminent).foregroundStyle(.black).disabled(busy).accessibilityIdentifier("pickPhoto")
                Spacer()
                Button("结束连接", action: onEnd).buttonStyle(.bordered).accessibilityIdentifier("endFrameConnection")
            }.padding(.horizontal, 10).frame(height: 44)
        }
    }

    private func corner(_ number: Int, _ name: String) -> some View {
        Text(String(number)).font(.system(size: 19, weight: .bold, design: .rounded)).monospacedDigit()
            .foregroundStyle(.white).frame(width: 29, height: 29).background(.black, in: Circle())
            .overlay(Circle().stroke(.white, lineWidth: 2)).overlay(Circle().inset(by: -2).stroke(.black, lineWidth: 2))
            .accessibilityLabel("\(number) \(name)").accessibilityIdentifier("frameCorner\(number)")
    }
}
