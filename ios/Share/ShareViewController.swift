import UIKit

final class ShareViewController: UIViewController {
    private let titleLabel = UILabel()
    private let detail = UILabel()
    private let spinner = UIActivityIndicatorView(style: .medium)
    private let close = UIButton(type: .system)
    private var transfer: Task<Void, Never>?
    private var finished = false

    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .systemBackground
        titleLabel.text = "投送到拾景"
        titleLabel.font = .preferredFont(forTextStyle: .title2)
        titleLabel.textAlignment = .center
        detail.font = .preferredFont(forTextStyle: .body)
        detail.numberOfLines = 0
        detail.textAlignment = .center
        close.setTitle("关闭", for: .normal)
        close.addTarget(self, action: #selector(finish), for: .touchUpInside)
        close.isHidden = true
        let layout = UIStackView(arrangedSubviews: [titleLabel, spinner, detail, close])
        layout.axis = .vertical
        layout.spacing = 16
        layout.alignment = .center
        layout.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(layout)
        NSLayoutConstraint.activate([
            layout.centerYAnchor.constraint(equalTo: view.safeAreaLayoutGuide.centerYAnchor),
            layout.leftAnchor.constraint(equalTo: view.safeAreaLayoutGuide.leftAnchor, constant: 24),
            layout.rightAnchor.constraint(equalTo: view.safeAreaLayoutGuide.rightAnchor, constant: -24),
            detail.widthAnchor.constraint(equalTo: layout.widthAnchor)
        ])
        preferredContentSize = CGSize(width: 400, height: 240)
    }

    override func viewDidAppear(_ animated: Bool) {
        super.viewDidAppear(animated)
        guard transfer == nil, !finished else { return }
        detail.text = "正在投送照片…"
        spinner.startAnimating()
        transfer = Task { @MainActor [weak self] in
            guard let self else { return }
            do {
                guard let pairing = try PairingStore.load() else { throw PortalError.noPairing }
                let items = extensionContext?.inputItems.compactMap { $0 as? NSExtensionItem } ?? []
                let attachments = items.flatMap { $0.attachments ?? [] }
                guard attachments.count == 1, let provider = attachments.first else { throw PortalError.image }
                let known: Set<String>
                if let pull = pairing.pull {
                    guard pull.active else { throw PortalError.expired }
                    known = pull.samples
                } else { known = Set(((try? await Relay.catalog(pairing)) ?? []).map(\.sha256)) }
                let photo = try await PhotoPreparation.prepare(provider: provider, knownDigests: known)
                try Task.checkCancellation()
                guard try PairingStore.load() == pairing else { throw PortalError.expired }
                if pairing.pull != nil {
                    _ = try SharedPhoto.save(photo, for: pairing)
                    spinner.stopAnimating()
                    detail.text = "已选好这张照片。请返回「拾景」保持打开，等头显确认收到。"
                    close.setTitle("完成", for: .normal)
                    close.isHidden = false
                    return
                }
                _ = try await Relay.stage(photo, pairing: pairing)
                spinner.stopAnimating()
                detail.text = "照片已就位，可在头显中捏起。"
                try await Task.sleep(for: .milliseconds(700))
                finish()
            } catch {
                if Task.isCancelled { return }
                spinner.stopAnimating()
                detail.text = (error as? PortalError)?.localizedDescription ?? PortalError.image.localizedDescription
                close.isHidden = false
            }
        }
    }

    override func viewDidDisappear(_ animated: Bool) {
        super.viewDidDisappear(animated)
        transfer?.cancel()
    }

    @objc private func finish() {
        guard !finished else { return }
        finished = true
        extensionContext?.completeRequest(returningItems: nil)
    }
}
