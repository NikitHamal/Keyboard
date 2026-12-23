import Foundation
import NepaliKeyboardTLM

public extension InputFieldProfile {
    /// Convenience accessor for the contextual Return key descriptor used by `KeyboardLayoutCatalog`.
    var layoutReturnKey: ReturnKeyDescriptor {
        returnKeyDescriptor
    }
}
