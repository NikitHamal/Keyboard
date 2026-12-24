import NepaliKeyboardTLM
import SwiftUI

@main
struct NepaliKeyboardApp: App {
    @State private var isDictationPresented = false
    @State private var autoStartDictation = false

    var body: some Scene {
        WindowGroup {
            ContentView(
                isDictationPresented: $isDictationPresented,
                autoStartDictation: $autoStartDictation
            )
            .onOpenURL { url in
                if DictationHandoffStore.isDictationURL(url) {
                    autoStartDictation = true
                    isDictationPresented = true
                }
            }
        }
    }
}
