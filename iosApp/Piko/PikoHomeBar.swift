import UIKit
import PikoKit

@available(iOS 26.0, *)
final class PikoHomeFactory: NSObject, IosHomeFactory {
    static let shared = PikoHomeFactory()

    func install() {
        let center = NotificationCenter.default
        for name in [
            UIAccessibility.reduceTransparencyStatusDidChangeNotification,
            UIAccessibility.darkerSystemColorsStatusDidChangeNotification,
            UIContentSizeCategory.didChangeNotification,
            UIApplication.didBecomeActiveNotification
        ] {
            center.addObserver(self, selector: #selector(refresh), name: name, object: nil)
        }
        refresh()
    }

    private var enabled: Bool?
    @objc private func refresh() {
        let available = !UIAccessibility.isReduceTransparencyEnabled &&
            !UIAccessibility.isDarkerSystemColorsEnabled &&
            !UIApplication.shared.preferredContentSizeCategory.isAccessibilityCategory
        guard enabled != available else { return }
        enabled = available
        IosHomeBridge.shared.registerFactory(factory: available ? self : nil)
    }

    func createBar(actions: IosHomeActions) -> UIViewController {
        HomeTabs(actions: actions)
    }

    func renderBar(view: UIViewController, selected: Int32, files: String, transfers: String,
                   profile: String, badge: String) {
        (view as? HomeTabs)?.applySelection(Int(selected), titles: [files, transfers, profile],
                                            badge: badge)
    }
}

/// Only UIKit owns the selection lens, pan recognizer and tab item layout.
/// The transparent child surfaces allow the single Compose scene to remain
/// visible below the bar, without duplicating Compose or its navigation stack.
@available(iOS 26.0, *)
private final class HomeTabs: UITabBarController, UITabBarControllerDelegate {
    private let actions: IosHomeActions

    init(actions: IosHomeActions) {
        self.actions = actions
        super.init(nibName: nil, bundle: nil)
        mode = .tabBar
        let symbols = ["folder", "arrow.up.arrow.down.circle", "person"]
        let pages = symbols.enumerated().map { index, symbol -> UIViewController in
            let page = UIViewController()
            page.view.backgroundColor = .clear
            page.view.isOpaque = false
            page.tabBarItem = UITabBarItem(title: nil, image: UIImage(systemName: symbol),
                                          selectedImage: UIImage(systemName: symbol + ".fill"))
            page.tabBarItem.tag = index
            page.tabBarItem.accessibilityIdentifier = "piko.home.\(index)"
            return page
        }
        setViewControllers(pages, animated: false)
        delegate = self
        view.backgroundColor = .clear
        view.isOpaque = false
    }

    required init?(coder: NSCoder) { fatalError("Programmatic view") }

    func tabBarController(_ tabBarController: UITabBarController, didSelect viewController: UIViewController) {
        // Also forward reselection so Piko can scroll the current page to the top.
        actions.activate(index: Int32(viewController.tabBarItem.tag))
    }

    func applySelection(_ index: Int, titles: [String], badge: String) {
        guard let pages = viewControllers, pages.indices.contains(index) else { return }
        for (page, title) in zip(pages, titles) where page.tabBarItem.title != title {
            page.tabBarItem.title = title
            page.tabBarItem.accessibilityLabel = title
        }
        let value = badge.isEmpty ? nil : badge
        if pages[1].tabBarItem.badgeValue != value { pages[1].tabBarItem.badgeValue = value }
        if selectedIndex != index { selectedIndex = index }
    }
}
