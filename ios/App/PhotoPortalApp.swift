import CoreTransferable
import PhotosUI
import SwiftUI
import UniformTypeIdentifiers

@main
struct PhotoPortalApp: App {
    var body: some Scene { WindowGroup { PhotoStage() } }
}

private struct PickedImage: Transferable {
    let data: Data
    static var transferRepresentation: some TransferRepresentation {
        FileRepresentation(importedContentType: .image) { received in
            // The picker owns its temporary URL. Keep a read-only mapping after the callback returns.
            PickedImage(data: try Data(contentsOf: received.file, options: .alwaysMapped))
        }
    }
}

@MainActor
private final class StageModel: ObservableObject {
    @Published var pairing: Pairing?
    @Published var image: UIImage?
    @Published var phase = "idle"
    @Published var busy = false
    @Published var samples: [CatalogPhoto] = []
    @Published var notice: String?
    private var photoID: String?
    private var seq = -1

    init() {
        do { pairing = try PairingStore.load() }
        catch { notice = error.localizedDescription }
    }

    func pair(_ value: Pairing) throws {
        try PairingStore.save(value)
        reset()
        pairing = value
    }

    func forget() throws {
        try PairingStore.remove()
        reset()
        pairing = nil
    }

    private func reset() {
        image = nil
        photoID = nil
        seq = -1
        samples = []
        phase = "idle"
        notice = nil
    }

    func reloadSamples() async {
        guard let target = pairing else { return }
        if let list = try? await Relay.catalog(target), pairing == target { samples = list }
    }

    func stage(picked: PhotosPickerItem) async {
        await stage {
            if self.samples.isEmpty { await self.reloadSamples() }

            guard let item = try await picked.loadTransferable(type: PickedImage.self) else { throw PortalError.image }
            let known = Set(self.samples.map(\.sha256))
            return try await Task.detached(priority: .userInitiated) {
                try PhotoPreparation.prepare(data: item.data, knownDigests: known)
            }.value
        }
    }

    func stage(sample: CatalogPhoto) async {
        guard let pairing else { return }
        await stage { try await Relay.sample(sample, pairing: pairing) }
    }

    private func stage(_ prepare: () async throws -> UploadPhoto) async {
        guard !busy, let target = pairing else { return }
        busy = true
        notice = nil
        defer { busy = false }
        do {
            let selected = try await prepare()
            let result = try await Relay.stage(selected, pairing: target)
            guard pairing == target else { return }
            if result.seq >= seq || photoID == result.state.photo?.id {
                apply(result)
                image = UIImage(data: selected.data)
            }
        } catch {
            guard pairing == target else { return }
            notice = (error as? PortalError)?.localizedDescription ?? "读取所选照片失败，请重试。"
        }
    }

    func watch(_ target: Pairing) async {
        var after: Int?
        while !Task.isCancelled && pairing == target {
            do {
                let snapshot = try await Relay.snapshot(target, after: after)
                try Task.checkCancellation()
                guard pairing == target else { return }
                if snapshot.seq >= seq {
                    apply(snapshot)
                    if image == nil, let id = photoID {
                        // A Photos share extension can stage a new photo while the app is in the background.
                        let data = try await Relay.currentPhoto(id, pairing: target)
                        guard !Task.isCancelled, pairing == target else { return }
                        if photoID == id { image = UIImage(data: data) }
                    }
                }
                if after == snapshot.seq { try await Task.sleep(for: .milliseconds(250)) }
                after = snapshot.seq
            } catch {
                if Task.isCancelled || pairing != target { return }
                if error as? PortalError == .expired {
                    notice = PortalError.expired.localizedDescription
                    return
                }
                // Another sender can replace the image between the snapshot and image requests.
                if error as? PortalError != .replacedPhoto { try? await Task.sleep(for: .seconds(2)) }
                after = nil
            }
        }
    }

    private func apply(_ snapshot: RelaySnapshot) {
        guard snapshot.seq >= seq else { return }
        seq = snapshot.seq
        phase = snapshot.state.phase
        if photoID != snapshot.state.photo?.id {
            photoID = snapshot.state.photo?.id
            image = nil
        }
    }
}

private struct PhotoStage: View {
    @StateObject private var model = StageModel()
    @Environment(\.scenePhase) private var scenePhase
    @State private var selection: PhotosPickerItem?
    @State private var pairingOpen = false
    @State private var samplesOpen = false
    @State private var controls = true

    var body: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if let image = model.image {
                // The headset fits the photo against three calibrated screen corners.
                GeometryReader { screen in
                    Image(uiImage: image).resizable().scaledToFit()
                        .frame(width: screen.size.width, height: screen.size.height)
                        .accessibilityLabel("已投送的照片")
                }.ignoresSafeArea()
            }
            Color.clear.ignoresSafeArea().contentShape(Rectangle()).onTapGesture {
                if model.image != nil { withAnimation(.easeOut(duration: 0.18)) { controls.toggle() } }
            }
            if model.image == nil || controls {
                VStack(spacing: 12) {
                    HStack {
                        Text("拾景").font(.headline)
                        Spacer()
                        Button { pairingOpen = true } label: {
                            Label(model.pairing == nil ? "配对头显" : "配对设置",
                                  systemImage: model.pairing == nil ? "qrcode.viewfinder" : "link")
                        }.disabled(model.busy).accessibilityIdentifier("showPairing")
                    }.padding().background(LinearGradient(colors: [.black.opacity(0.8), .clear],
                                                          startPoint: .top, endPoint: .bottom))
                    Spacer()
                    if model.image == nil && model.pairing == nil {
                        Text("从相册拿起一张照片").font(.title2.weight(.medium))
                        Button("配对头显") { pairingOpen = true }.buttonStyle(.borderedProminent)
                        Spacer()
                    } else {
                        VStack(spacing: 10) {
                            if model.busy { ProgressView("正在投送…").tint(.white) }
                            else if model.image != nil { Text(status).font(.footnote) }
                            HStack(spacing: 22) {
                                PhotosPicker(selection: $selection, matching: .images,
                                             preferredItemEncoding: .current) {
                                    Label("从相册选择", systemImage: "photo.on.rectangle")
                                }.accessibilityIdentifier("pickPhoto").disabled(model.busy)
                                if !model.samples.isEmpty {
                                    Button("样片") { samplesOpen = true }.disabled(model.busy)
                                }
                            }
                        }.padding().frame(maxWidth: .infinity)
                            .background(LinearGradient(colors: [.clear, .black.opacity(0.9)],
                                                       startPoint: .top, endPoint: .bottom))
                    }
                }
            }
        }
        .foregroundStyle(.white).tint(.teal).preferredColorScheme(.dark)
        .statusBarHidden(model.image != nil && !controls)
        .persistentSystemOverlays(model.image != nil && !controls ? .hidden : .automatic)
        .onChange(of: selection) { picked in
            guard let picked else { return }
            Task { await model.stage(picked: picked); selection = nil }
        }
        .onChange(of: model.image) { image in controls = image == nil }
        .onChange(of: model.image != nil && scenePhase == .active) { showing in
            UIApplication.shared.isIdleTimerDisabled = showing
        }
        .onDisappear { UIApplication.shared.isIdleTimerDisabled = false }
        .task(id: model.pairing) { await model.reloadSamples() }
        .task(id: WatchKey(pairing: model.pairing, active: scenePhase == .active)) {
            if scenePhase == .active, let target = model.pairing { await model.watch(target) }
        }
        .sheet(isPresented: $pairingOpen) { PairingView(prior: model.pairing, onPair: model.pair, onForget: model.forget) }
        .confirmationDialog("选择样片", isPresented: $samplesOpen) {
            ForEach(model.samples) { sample in Button(sample.title) { Task { await model.stage(sample: sample) } } }
        }
        .alert("拾景", isPresented: Binding(get: { model.notice != nil }, set: { if !$0 { model.notice = nil } })) {
            Button("好") { model.notice = nil }
        } message: { Text(model.notice ?? "") }
    }

    private struct WatchKey: Equatable { let pairing: Pairing?; let active: Bool }

    private var status: String {
        switch model.phase {
        case "placed": return "已放入空间"
        case "lifted": return "头显已拿起照片"
        default: return "照片已就位，可在头显中捏起"
        }
    }
}
