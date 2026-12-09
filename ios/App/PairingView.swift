import SwiftUI

struct PairingView: View {
    @Environment(\.dismiss) private var dismiss
    @StateObject private var discovery = RelayDiscovery()
    @State private var link = ""
    @State private var address = ""
    @State private var code = ""
    @State private var scanning = false
    @State private var working = false
    @State private var manual = false
    @State private var error: String?
    let prior: Pairing?
    let onPair: (Pairing) throws -> Void
    let onForget: () throws -> Void

    var body: some View {
        NavigationStack {
            Form {
                if let prior {
                    Section("当前头显") {
                        Text(prior.origin.host() ?? "").font(.body.monospaced())
                        Button("解除配对", role: .destructive) {
                            do { try onForget(); dismiss() }
                            catch { self.error = error.localizedDescription }
                        }
                    }
                }
                Section {
                    Button { scanning = true } label: {
                        Label("扫描头显二维码", systemImage: "qrcode.viewfinder")
                    }
                    HStack {
                        SecureField("粘贴配对链接", text: $link)
                            .keyboardType(.URL).textInputAutocapitalization(.never).autocorrectionDisabled()
                            .accessibilityIdentifier("pairingLink")
                        PasteButton(payloadType: String.self) { values in
                            if let value = values.first { link = value }
                        }
                        .labelStyle(.iconOnly).accessibilityLabel("粘贴链接").accessibilityIdentifier("pastePairLink")
                    }
                    Button("连接头显") { connect(link: link) }
                        .disabled(link.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty)
                        .accessibilityIdentifier("connectLink")
                } footer: {
                    Text("在同一 Wi-Fi 下，打开头显里的配对页。")
                }
                Section {
                    DisclosureGroup("使用八位配对码", isExpanded: $manual) {
                        ForEach(discovery.results) { relay in
                            Button { address = relay.address } label: {
                                Label(relay.id, systemImage: "network")
                            }
                        }
                        Button(discovery.searching ? "正在查找附近的中继…" : "查找附近的中继") { discovery.start() }
                            .disabled(discovery.searching)
                        if let message = discovery.message { Text(message).font(.footnote) }
                        TextField("中继地址，如 192.168.1.20:8787", text: $address).keyboardType(.URL)
                            .autocorrectionDisabled().textInputAutocapitalization(.never)
                        SecureField("配对码 XXXX-XXXX", text: $code)
                            .textInputAutocapitalization(.characters).autocorrectionDisabled()
                        Button("使用配对码连接") { connect(link: nil) }
                            .disabled(address.isEmpty || code.isEmpty)
                    }
                }
                if working { ProgressView("正在配对…") }
                if let error { Text(error).foregroundStyle(.red) }
            }
            .disabled(working)
            .navigationTitle("配对头显")
            .toolbar { ToolbarItem(placement: .cancellationAction) { Button("关闭") { dismiss() }.disabled(working) } }
        }
        .interactiveDismissDisabled(working)
        .onDisappear { discovery.stop() }
        .sheet(isPresented: $scanning) {
            NavigationStack {
                QRScanner { value in
                    scanning = false
                    connect(link: value)
                } failed: { message in
                    scanning = false
                    error = message
                }
                .ignoresSafeArea(edges: .bottom)
                .navigationTitle("扫描头显二维码").navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .cancellationAction) { Button("取消") { scanning = false } } }
            }
        }
    }

    private func connect(link: String?) {
        guard !working else { return }
        error = nil
        working = true
        Task { @MainActor in
            defer { working = false }
            do {
                let pairing: Pairing
                if let link {
                    pairing = try Pairing.link(link)
                } else {
                    pairing = try await Relay.pair(address: LocalRelay.address(address), code: code)
                }
                _ = try await Relay.snapshot(pairing)
                try onPair(pairing)
                dismiss()
            } catch { self.error = error.localizedDescription }
        }
    }
}
