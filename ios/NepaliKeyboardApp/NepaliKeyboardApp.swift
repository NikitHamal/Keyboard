import SwiftUI

@main
struct NepaliKeyboardApp: App {
    @StateObject private var preferences = KeyboardPreferences()

    var body: some Scene {
        WindowGroup {
            ContentView()
                .environmentObject(preferences)
        }
    }
}
