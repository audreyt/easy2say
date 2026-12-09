import AppKit
import SwiftUI

@main
struct V2SApp: App {
    @NSApplicationDelegateAdaptor(AppDelegate.self) private var appDelegate

    var body: some Scene {
        // A SwiftUI App needs a scene, but Easy2Say's settings live in SettingsWindowController.
        // Anything that opens this scene (the app menu's Settings…, Command-comma) is sent to
        // that window instead of showing an empty one, which App Review rejected.
        Settings {
            SettingsSceneRedirect { [appDelegate] in appDelegate.showAdvancedSettings() }
        }
    }
}

/// Keeps the SwiftUI Settings window invisible and hands every appearance of it to the app's own settings window.
private struct SettingsSceneRedirect: NSViewRepresentable {
    let showAdvancedSettings: () -> Void

    func makeNSView(context: Context) -> RedirectView {
        RedirectView(showAdvancedSettings: showAdvancedSettings)
    }

    func updateNSView(_ nsView: RedirectView, context: Context) {}

    final class RedirectView: NSView {
        private let showAdvancedSettings: () -> Void
        private var keyObserver: NSObjectProtocol?

        init(showAdvancedSettings: @escaping () -> Void) {
            self.showAdvancedSettings = showAdvancedSettings
            super.init(frame: .zero)
        }

        @available(*, unavailable)
        required init?(coder: NSCoder) {
            fatalError("init(coder:) is not supported")
        }

        override func viewDidMoveToWindow() {
            super.viewDidMoveToWindow()
            if let keyObserver {
                NotificationCenter.default.removeObserver(keyObserver)
                self.keyObserver = nil
            }
            guard let window else { return }
            window.alphaValue = 0
            keyObserver = NotificationCenter.default.addObserver(
                forName: NSWindow.didBecomeKeyNotification,
                object: window,
                queue: .main
            ) { [weak self] _ in
                self?.redirect()
            }
            redirect()
        }

        private func redirect() {
            DispatchQueue.main.async { [weak self] in
                guard let self, let window = self.window else { return }
                window.orderOut(nil)
                self.showAdvancedSettings()
            }
        }
    }
}
