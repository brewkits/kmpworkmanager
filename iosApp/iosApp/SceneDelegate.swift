import UIKit
import ComposeApp

/// Shows the Compose UI. Apps built with the iOS 27 SDK do not launch without a scene delegate.
class SceneDelegate: UIResponder, UIWindowSceneDelegate {

    var window: UIWindow?

    func scene(_ scene: UIScene, willConnectTo session: UISceneSession, options: UIScene.ConnectionOptions) {
        guard let windowScene = scene as? UIWindowScene,
              let koin = (UIApplication.shared.delegate as? AppDelegate)?.koinIos else { return }

        let window = UIWindow(windowScene: windowScene)
        window.backgroundColor = .systemBackground
        window.rootViewController = MainViewControllerKt.MainViewController(
            scheduler: koin.getScheduler(),
            pushHandler: koin.getPushHandler()
        )
        window.makeKeyAndVisible()
        self.window = window
    }
}
