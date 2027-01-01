import NepaliKeyboardTLM
import SwiftUI

@main
struct NepaliKeyboardApp: App {
    @State private var isDictationPresented = false
    @State private var autoStartDictation = false
    @State private var dictationRequestID: UInt64 = 0

    var body: some Scene {
        WindowGroup {
            ContentView(
                isDictationPresented: $isDictationPresented,
                autoStartDictation: $autoStartDictation,
                dictationRequestID: $dictationRequestID
            )
            .onOpenURL { url in
                if DictationHandoffStore.isDictationURL(url) {
                    autoStartDictation = true
                    dictationRequestID &+= 1
                    isDictationPresented = true
                }
            }
        }
    }
}
