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
    @Published private(set) var pairing: Pairing?
    @Published private(set) var image: UIImage?
    @Published private(set) var phase = "idle"
    @Published private(set) var busy = false
    @Published private(set) var outgoing: SharedPhoto?
    @Published private(set) var awaitingSend = false
    @Published private(set) var samples: [CatalogPhoto] = []
    @Published var notice: String?
    private var source: Data?
    private var displayedID: String?
    private var remoteID: String?
    private var seq = -1

    init() {
        do { pairing = try PairingStore.load() }
        catch { notice = error.localizedDescription }
    }

    func pair(_ value: Pairing) throws {
        let previous = pairing
        try PairingStore.save(value)
        if let previous, previous.pull != nil, previous != value { try? SharedPhoto.clear(previous) }
        resetSession()
        pairing = value
        awaitingSend = source != nil
    }

    func forget() throws {
        try PairingStore.remove()
        if let pairing, pairing.pull != nil { try? SharedPhoto.clear(pairing) }
        resetSession()
        pairing = nil
        source = nil
        image = nil
        awaitingSend = false
    }

    private func resetSession() {
        outgoing = nil
        displayedID = nil
        remoteID = nil
        seq = -1
        samples = []
        phase = "idle"
        notice = nil
    }

    func reloadSamples() async {
        guard let target = pairing, target.pull == nil else { return }
        if let list = try? await Relay.catalog(target), pairing == target { samples = list }
    }

    func connectNearby(_ value: Pairing) async -> Bool {
        // Keep an existing pairing if the accepted headset has already closed its room.
        await work {
            _ = try await Relay.snapshot(value)
            try pair(value)
            try await sendCurrent(to: value)
        }
        return pairing == value
    }

    func sendCurrent() async {
        guard awaitingSend, let target = pairing else { return }
        await work { try await sendCurrent(to: target) }
    }

    private func sendCurrent(to target: Pairing) async throws {
        guard let source else { return }
        let photo = try await prepare(source)
        try await upload(photo, to: target)
    }

    func select(_ picked: PhotosPickerItem) async {
        await work {
            guard let item = try await picked.loadTransferable(type: PickedImage.self) else { throw PortalError.image }
            let photo = try await prepare(item.data)
            // Keep the selected source only in memory. A new headset may recognize its exact sample bytes.
            try show(photo, source: item.data)
            if let target = pairing { try await upload(photo, to: target) }
        }
    }

    func select(_ sample: CatalogPhoto) async {
        guard let target = pairing else { return }
        await work {
            let photo = try await Relay.sample(sample, pairing: target)
            try show(photo, source: photo.data)
            try await upload(photo, to: target)
        }
    }

    private func prepare(_ data: Data) async throws -> UploadPhoto {
        if samples.isEmpty { await reloadSamples() }
        let known = pairing?.pull?.samples ?? Set(samples.map(\.sha256))
        return try await Task.detached(priority: .userInitiated) {
            try PhotoPreparation.prepare(data: data, knownDigests: known)
        }.value
    }

    private func show(_ photo: UploadPhoto, source: Data) throws {
        guard let preview = UIImage(data: photo.data) else { throw PortalError.image }
        self.source = source
        image = preview
        displayedID = nil
        awaitingSend = true
    }

    private func upload(_ photo: UploadPhoto, to target: Pairing) async throws {
        if let grant = target.pull {
            guard grant.active else { throw PortalError.expired }
            outgoing = try SharedPhoto.save(photo, for: target)
            awaitingSend = true
            return
        }
        let staged = try await Relay.stage(photo, pairing: target)
        guard pairing == target else { return }
        apply(staged)
        displayedID = staged.state.photo?.id
        awaitingSend = false
    }

    func disconnect(_ target: Pairing) throws {
        guard pairing == target else { return }
        try PairingStore.remove()
        try? SharedPhoto.clear(target)
        resetSession()
        pairing = nil
        // Keep the visible image in memory so the user can approve it for a new headset.
        awaitingSend = source != nil
    }

    func expire(_ target: Pairing) {
        guard let grant = target.pull, !grant.active else { return }
        do { try disconnect(target) } catch { notice = error.localizedDescription }
    }

    func restoreSharedPhoto() {
        guard let target = pairing, target.pull != nil, !busy else { return }
        do {
            guard let shared = try SharedPhoto.load(target), shared.revision != outgoing?.revision,
                  let preview = UIImage(data: shared.data) else { return }
            outgoing = shared
            source = shared.data
            image = preview
            awaitingSend = UserDefaults.standard.string(forKey: "receivedPhotoRevision") != shared.revision
        } catch { notice = PortalError.sharedPhoto.localizedDescription }
    }

    func acknowledge(_ revision: String) {
        guard revision == outgoing?.revision else { return }
        UserDefaults.standard.set(revision, forKey: "receivedPhotoRevision")
        awaitingSend = false
        phase = "staged"
    }

    private func work(_ operation: () async throws -> Void) async {
        guard !busy else { return }
        busy = true
        notice = nil
        defer { busy = false }
        do { try await operation() }
        catch { notice = (error as? PortalError)?.localizedDescription ?? PortalError.image.localizedDescription }
    }

    func watch(_ target: Pairing) async {
        var after: Int?
        while !Task.isCancelled && pairing == target {
            do {
                let snapshot = try await Relay.snapshot(target, after: after)
                try Task.checkCancellation()
                guard pairing == target else { return }
                apply(snapshot)
                // A Photos share extension can replace the picture while this app is in the background.
                // A local unsent choice stays visible until an upload succeeds or the user replaces it.
                if !busy && !awaitingSend && displayedID != remoteID {
                    if let id = remoteID {
                        let data = try await Relay.currentPhoto(id, pairing: target)
                        guard !Task.isCancelled, pairing == target else { return }
                        if id == remoteID && !busy && !awaitingSend, let preview = UIImage(data: data) {
                            source = data
                            image = preview
                            displayedID = id
                        }
                    } else { source = nil; image = nil; displayedID = nil }
                }
                if after == snapshot.seq { try await Task.sleep(for: .milliseconds(250)) }
                after = snapshot.seq
            } catch {
                if Task.isCancelled || pairing != target { return }
                if error as? PortalError == .expired { notice = PortalError.expired.localizedDescription; return }
                if error as? PortalError != .replacedPhoto { try? await Task.sleep(for: .seconds(2)) }
                after = nil
            }
        }
    }

    private func apply(_ snapshot: RelaySnapshot) {
        guard snapshot.seq >= seq else { return }
        seq = snapshot.seq
        phase = snapshot.state.phase
        remoteID = snapshot.state.photo?.id
    }
}

private struct PhotoStage: View {
    @StateObject private var model = StageModel()
    @StateObject private var nearby = NearbyPhone()
    @Environment(\.scenePhase) private var scenePhase
    @State private var selection: PhotosPickerItem?
    @State private var choosing = false
    @State private var pairingOpen = false
    @State private var samplesOpen = false
    @State private var viewing = false
    @State private var showSteps = false
    @State private var ending = false

    private var stage: some View {
        ZStack {
            Color.black.ignoresSafeArea()
            if viewing, model.pairing != nil, let image = model.image {
                PhotoFrame(image: image, deliveryStatus: receipt, busy: model.busy,
                           onExit: { viewing = false }, onPick: { choosing = true }, onEnd: { ending = true })
            } else {
                VStack(spacing: 0) {
                    HStack {
                        Text("拾景").font(.headline)
                        Spacer()
                        Button { pairingOpen = true } label: { Label("连接设置", systemImage: "gearshape") }
                            .disabled(model.busy).accessibilityIdentifier("showPairing")
                    }.padding(.horizontal, 20).frame(height: 46)
                    GeometryReader { area in
                        ScrollView {
                            if area.size.width > area.size.height && area.size.width > 520 {
                                HStack(alignment: .center, spacing: 32) {
                                    selectionStatus.frame(maxWidth: .infinity, alignment: .leading)
                                    stageActions.frame(maxWidth: .infinity, alignment: .leading)
                                }.padding(22).frame(minHeight: area.size.height)
                            } else {
                                VStack(alignment: .leading, spacing: 28) {
                                    selectionStatus
                                    stageActions
                                }.padding(24).frame(maxWidth: 600, minHeight: area.size.height, alignment: .center)
                                    .frame(maxWidth: .infinity)
                            }
                        }
                    }
                }
            }
        }.foregroundStyle(.white).tint(.teal).preferredColorScheme(.dark)
    }

    @ViewBuilder private var selectionStatus: some View {
        VStack(alignment: .leading, spacing: 12) {
            if let image = model.image {
                Image(uiImage: image).resizable().scaledToFit().frame(maxHeight: 112, alignment: .leading)
                    .accessibilityLabel("当前选中的照片")
            }
            if model.pairing == nil {
                Text(model.image == nil ? "先选一张照片" : "现在，在 PICO 上选手机").font(.title.bold())
                Text(model.image == nil ? "从 iPhone 系统相册选择你想在头显里打开的照片。" : "打开头显的「附近手机」，点下面这个名称。")
                    .font(.body).foregroundStyle(.secondary)
                phoneName
            } else if model.image == nil {
                Text("头显已连接").font(.title.bold())
                Text("从系统相册选一张照片，就会发送到这台 PICO。").foregroundStyle(.secondary)
            } else {
                Text(receipt).font(.title.bold())
                Text(model.awaitingSend ? "保持拾景打开，等待头显接收这张照片。" : "点「查看照片」，按头显提示依次对准相框的 1 左上、2 右上、3 右下。")
                    .foregroundStyle(.secondary)
            }
            if model.busy { ProgressView("正在准备照片…") }
        }.frame(maxWidth: .infinity, alignment: .leading)
    }

    @ViewBuilder private var phoneName: some View {
        if nearby.enabled, let name = nearby.advertisedName {
            VStack(alignment: .leading, spacing: 3) {
                Text("PICO 中的手机名称").font(.footnote).foregroundStyle(.secondary)
                Label(name, systemImage: "iphone").font(.title3.bold()).foregroundStyle(.teal)
            }
        } else if !nearby.enabled { Text("附近发现已关闭。请打开「连接设置」。").foregroundStyle(.secondary) }
        else { Text(nearby.problem ?? "连接同一 Wi-Fi，正在等待本地网络就绪…").foregroundStyle(.secondary) }
    }

    @ViewBuilder private var stageActions: some View {
        VStack(alignment: .leading, spacing: 10) {
            if model.image == nil {
                primaryAction("从相册选照片", symbol: "photo.on.rectangle", id: "pickPhoto") { choosing = true }
            } else if model.pairing == nil {
                primaryAction(showSteps ? "收起连接步骤" : "查看 PICO 连接步骤", symbol: "list.number", id: "showSteps") { showSteps.toggle() }
            } else {
                primaryAction("查看照片", symbol: "viewfinder", id: "viewPhoto") { viewing = true }
            }
            if model.pairing == nil {
                if model.image == nil {
                    Button(showSteps ? "收起连接步骤" : "查看 PICO 连接步骤") { showSteps.toggle() }.buttonStyle(.bordered)
                }
                if showSteps {
                    Text("1. 手机和 PICO 连到同一 Wi-Fi。\n2. 在头显打开「附近手机」，点击这部 iPhone 的名称。\n3. 手机弹出请求时，确认头显名称并点「连接」。")
                        .font(.subheadline).lineSpacing(3).padding(.vertical, 3)
                    Button("找不到手机？打开连接设置") { pairingOpen = true }.buttonStyle(.bordered)
                }
            }
            HStack(spacing: 10) {
                if model.image != nil {
                    Button { choosing = true } label: { Label("换一张照片", systemImage: "photo.on.rectangle") }
                        .buttonStyle(.bordered).disabled(model.busy).accessibilityIdentifier("pickPhoto")
                }
                if model.pairing != nil {
                    Button("结束连接") { ending = true }.buttonStyle(.bordered).accessibilityIdentifier("endConnection")
                }
            }
            if model.awaitingSend && model.pairing != nil && model.pairing?.pull == nil && !model.busy {
                Button("重新发送") { Task { await model.sendCurrent() } }.buttonStyle(.bordered)
            }
            if !model.samples.isEmpty { Button("选择样片") { samplesOpen = true }.buttonStyle(.bordered).disabled(model.busy) }
        }
    }

    private func primaryAction(_ name: String, symbol: String, id: String, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            Label(name, systemImage: symbol).font(.headline).frame(maxWidth: .infinity, minHeight: 34)
        }.buttonStyle(.borderedProminent).foregroundStyle(.black).disabled(model.busy).accessibilityIdentifier(id)
    }

    private var activeStage: some View {
        stage
        .onAppear { if scenePhase == .active { enterForeground() } }
        .onChange(of: scenePhase) { (phase: ScenePhase) in
            if phase == .active { enterForeground() }
            else if phase == .background { nearby.setForeground(false) }
            else { nearby.canPresent = false }
        }
        .onChange(of: model.pairing) { value in
            nearby.pairing = value
            nearby.photo = model.outgoing
            if value == nil { viewing = false }
            showSteps = false
        }
        .onChange(of: model.outgoing?.revision) { _ in nearby.photo = model.outgoing }
        .onChange(of: blocked) { nearby.canPresent = !$0 && scenePhase == .active }
        .onChange(of: selection) { picked in
            guard let picked else { return }
            Task { await model.select(picked); selection = nil }
        }
        .onChange(of: model.image != nil && scenePhase == .active) { showing in UIApplication.shared.isIdleTimerDisabled = showing }
        .onDisappear { nearby.setForeground(false); UIApplication.shared.isIdleTimerDisabled = false }
        .task(id: model.pairing) { await model.reloadSamples() }
        .task(id: WatchKey(pairing: model.pairing, active: scenePhase == .active)) {
            guard scenePhase == .active, let target = model.pairing else { return }
            if let grant = target.pull {
                do {
                    try await Task.sleep(for: .seconds(max(0, grant.expires.timeIntervalSinceNow)))
                    try Task.checkCancellation()
                    model.expire(target)
                } catch { return }
            } else { await model.watch(target) }
        }
    }

    var body: some View {
        activeStage
        .photosPicker(isPresented: $choosing, selection: $selection, matching: .images, preferredItemEncoding: .current)
        .sheet(isPresented: $pairingOpen) {
            PairingView(nearby: nearby, prior: model.pairing, onPair: { value in
                try model.pair(value)
                Task { await model.sendCurrent() }
            }, onForget: model.forget)
        }
        .confirmationDialog("结束与这台头显的连接？", isPresented: $ending, titleVisibility: .visible) {
            Button("结束连接", role: .destructive) {
                do { try model.forget(); viewing = false } catch { model.notice = error.localizedDescription }
            }
            Button("取消", role: .cancel) {}
        }
        .confirmationDialog("选择样片", isPresented: $samplesOpen) {
            ForEach(model.samples) { sample in Button(sample.title) { Task { await model.select(sample) } } }
        }
        .alert("拾景", isPresented: Binding(get: { model.notice != nil }, set: { if !$0 { model.notice = nil } })) {
            Button("好") { model.notice = nil }
        } message: { Text(model.notice ?? "") }
        .alert("允许这台头显连接？", isPresented: Binding(get: { nearby.invitation != nil }, set: { _ in }),
               presenting: nearby.invitation) { request in
            Button(model.image == nil ? "连接并选照片" : "连接并发送这张照片") {
                accept(request)
            }
            Button("拒绝", role: .cancel) { nearby.answer(request.id, status: 403) }
        } message: { request in
            Text("\(request.headsetName)（\(request.pairing.origin.host() ?? "")）请求连接。这次连接只发送你选中的照片。")
        }
    }

    private func enterForeground() {
        if let pairing = model.pairing { model.expire(pairing) }
        model.restoreSharedPhoto()
        nearby.pairing = model.pairing
        nearby.photo = model.outgoing
        nearby.onReceipt = model.acknowledge
        nearby.onDisconnect = model.disconnect
        nearby.canPresent = !blocked
        nearby.setForeground(true)
    }

    private func accept(_ request: NearbyInvitation) {
        if request.wantsPull {
            do {
                // Save the local grant before replying; the headset can poll immediately upon acceptance.
                let target = try nearby.pullPairing(for: request)
                try model.pair(target)
                nearby.pairing = target
                nearby.photo = nil
                guard nearby.answer(request.id, status: 200, pull: target.pull) else { return }
                if model.image == nil { choosing = true } else { Task { await model.sendCurrent() } }
            } catch {
                nearby.answer(request.id, status: 500)
                model.notice = error.localizedDescription
            }
        } else if nearby.answer(request.id, status: 200) {
            Task { if await model.connectNearby(request.pairing), model.image == nil { choosing = true } }
        }
    }

    private var blocked: Bool { choosing || pairingOpen || samplesOpen || ending || model.busy || model.notice != nil }
    private struct WatchKey: Equatable { let pairing: Pairing?; let active: Bool }

    private var receipt: String {
        if model.awaitingSend { return model.pairing?.pull != nil ? "等待 PICO 接收" : "照片尚未送达" }
        switch model.phase {
        case "placed": return "照片已放入空间"
        case "lifted": return "头显已拿起照片"
        default: return model.pairing?.pull != nil ? "PICO 已收到照片" : "照片已就位"
        }
    }
}
