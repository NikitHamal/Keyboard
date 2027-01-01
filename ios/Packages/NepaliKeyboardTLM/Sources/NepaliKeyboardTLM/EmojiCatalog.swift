import Foundation

/// Emoji keyboard categories in tab order, mirroring Android's `EmojiCategory`.
public enum EmojiCategory: String, CaseIterable, Identifiable, Equatable, Sendable {
    case recent
    case smileys
    case people
    case animals
    case food
    case travel
    case activities
    case objects
    case symbols
    case flags

    public var id: String { rawValue }

    public var displayName: String {
        switch self {
        case .recent: return "Recent"
        case .smileys: return "Smileys"
        case .people: return "People"
        case .animals: return "Animals"
        case .food: return "Food"
        case .travel: return "Travel"
        case .activities: return "Activities"
        case .objects: return "Objects"
        case .symbols: return "Symbols"
        case .flags: return "Flags"
        }
    }

    public var systemImage: String {
        switch self {
        case .recent: return "clock"
        case .smileys: return "face.smiling"
        case .people: return "person"
        case .animals: return "pawprint"
        case .food: return "cup.and.saucer"
        case .travel: return "car"
        case .activities: return "soccerball"
        case .objects: return "lightbulb"
        case .symbols: return "number"
        case .flags: return "flag"
        }
    }
}

/// A single emoji entry in the compiled-in offline catalog.
public struct EmojiEntry: Identifiable, Equatable, Sendable {
    public let id: String
    public let emoji: String
    public let accessibilityLabel: String

    public init(id: String, emoji: String, accessibilityLabel: String) {
        self.id = id
        self.emoji = emoji
        self.accessibilityLabel = accessibilityLabel
    }
}

/// Compiled-in offline emoji catalog mirroring Android's `EmojiCatalog.kt`.
/// Uses system emoji glyphs with zero bundled font files or disk assets.
public enum EmojiCatalog {
    public static let maxRecentCount = 32

    public static let smileys: [EmojiEntry] = [
        EmojiEntry(id: "smileys-0", emoji: "😀", accessibilityLabel: "grinning face"),
        EmojiEntry(id: "smileys-1", emoji: "😃", accessibilityLabel: "grinning face with big eyes"),
        EmojiEntry(id: "smileys-2", emoji: "😄", accessibilityLabel: "grinning face with smiling eyes"),
        EmojiEntry(id: "smileys-3", emoji: "😁", accessibilityLabel: "beaming face with smiling eyes"),
        EmojiEntry(id: "smileys-4", emoji: "😆", accessibilityLabel: "grinning squinting face"),
        EmojiEntry(id: "smileys-5", emoji: "😅", accessibilityLabel: "grinning face with sweat"),
        EmojiEntry(id: "smileys-6", emoji: "🤣", accessibilityLabel: "rolling on the floor laughing"),
        EmojiEntry(id: "smileys-7", emoji: "😂", accessibilityLabel: "face with tears of joy"),
        EmojiEntry(id: "smileys-8", emoji: "🙂", accessibilityLabel: "slightly smiling face"),
        EmojiEntry(id: "smileys-9", emoji: "🙃", accessibilityLabel: "upside-down face"),
        EmojiEntry(id: "smileys-10", emoji: "😉", accessibilityLabel: "winking face"),
        EmojiEntry(id: "smileys-11", emoji: "😊", accessibilityLabel: "smiling face with smiling eyes"),
        EmojiEntry(id: "smileys-12", emoji: "😇", accessibilityLabel: "smiling face with halo"),
        EmojiEntry(id: "smileys-13", emoji: "🥰", accessibilityLabel: "smiling face with hearts"),
        EmojiEntry(id: "smileys-14", emoji: "😍", accessibilityLabel: "smiling face with heart-eyes"),
        EmojiEntry(id: "smileys-15", emoji: "🥳", accessibilityLabel: "partying face"),
        EmojiEntry(id: "smileys-16", emoji: "😋", accessibilityLabel: "face savoring food"),
        EmojiEntry(id: "smileys-17", emoji: "😜", accessibilityLabel: "winking face with tongue"),
        EmojiEntry(id: "smileys-18", emoji: "😝", accessibilityLabel: "squinting face with tongue"),
        EmojiEntry(id: "smileys-19", emoji: "🤪", accessibilityLabel: "zany face"),
        EmojiEntry(id: "smileys-20", emoji: "💰", accessibilityLabel: "money bag"),
        EmojiEntry(id: "smileys-21", emoji: "🤑", accessibilityLabel: "money-mouth face"),
        EmojiEntry(id: "smileys-22", emoji: "🤭", accessibilityLabel: "face with hand over mouth"),
        EmojiEntry(id: "smileys-23", emoji: "🤫", accessibilityLabel: "shushing face"),
        EmojiEntry(id: "smileys-24", emoji: "🤗", accessibilityLabel: "smiling face with open hands"),
        EmojiEntry(id: "smileys-25", emoji: "🤔", accessibilityLabel: "thinking face"),
        EmojiEntry(id: "smileys-26", emoji: "😐", accessibilityLabel: "neutral face"),
        EmojiEntry(id: "smileys-27", emoji: "😑", accessibilityLabel: "expressionless face"),
        EmojiEntry(id: "smileys-28", emoji: "😶", accessibilityLabel: "face without mouth"),
        EmojiEntry(id: "smileys-29", emoji: "🙄", accessibilityLabel: "face with rolling eyes"),
        EmojiEntry(id: "smileys-30", emoji: "😏", accessibilityLabel: "smirking face"),
        EmojiEntry(id: "smileys-31", emoji: "😒", accessibilityLabel: "unamused face"),
        EmojiEntry(id: "smileys-32", emoji: "😓", accessibilityLabel: "downcast face with sweat"),
        EmojiEntry(id: "smileys-33", emoji: "🤥", accessibilityLabel: "lying face"),
        EmojiEntry(id: "smileys-34", emoji: "🤤", accessibilityLabel: "drooling face"),
        EmojiEntry(id: "smileys-35", emoji: "😬", accessibilityLabel: "grimacing face"),
        EmojiEntry(id: "smileys-36", emoji: "😴", accessibilityLabel: "sleeping face"),
        EmojiEntry(id: "smileys-37", emoji: "😷", accessibilityLabel: "face with medical mask"),
        EmojiEntry(id: "smileys-38", emoji: "🤒", accessibilityLabel: "face with thermometer"),
        EmojiEntry(id: "smileys-39", emoji: "🤕", accessibilityLabel: "face with head-bandage"),
        EmojiEntry(id: "smileys-40", emoji: "🤢", accessibilityLabel: "nauseated face"),
        EmojiEntry(id: "smileys-41", emoji: "🤧", accessibilityLabel: "sneezing face"),
        EmojiEntry(id: "smileys-42", emoji: "😵", accessibilityLabel: "face with crossed-out eyes"),
        EmojiEntry(id: "smileys-43", emoji: "🥴", accessibilityLabel: "woozy face"),
        EmojiEntry(id: "smileys-44", emoji: "😰", accessibilityLabel: "anxious face with sweat"),
        EmojiEntry(id: "smileys-45", emoji: "😥", accessibilityLabel: "sad but relieved face"),
        EmojiEntry(id: "smileys-46", emoji: "😢", accessibilityLabel: "crying face"),
        EmojiEntry(id: "smileys-47", emoji: "😭", accessibilityLabel: "loudly crying face"),
        EmojiEntry(id: "smileys-48", emoji: "😱", accessibilityLabel: "face screaming in fear"),
        EmojiEntry(id: "smileys-49", emoji: "😨", accessibilityLabel: "fearful face"),
        EmojiEntry(id: "smileys-50", emoji: "😦", accessibilityLabel: "frowning face with open mouth"),
        EmojiEntry(id: "smileys-51", emoji: "😧", accessibilityLabel: "anguished face"),
        EmojiEntry(id: "smileys-52", emoji: "😩", accessibilityLabel: "weary face"),
        EmojiEntry(id: "smileys-53", emoji: "😮", accessibilityLabel: "face with open mouth"),
        EmojiEntry(id: "smileys-54", emoji: "😤", accessibilityLabel: "face with steam from nose"),
        EmojiEntry(id: "smileys-55", emoji: "😠", accessibilityLabel: "angry face"),
        EmojiEntry(id: "smileys-56", emoji: "😡", accessibilityLabel: "enraged face"),
        EmojiEntry(id: "smileys-57", emoji: "🤬", accessibilityLabel: "face with symbols on mouth"),
        EmojiEntry(id: "smileys-58", emoji: "😈", accessibilityLabel: "smiling face with horns"),
        EmojiEntry(id: "smileys-59", emoji: "👿", accessibilityLabel: "angry face with horns"),
        EmojiEntry(id: "smileys-60", emoji: "👻", accessibilityLabel: "ghost"),
        EmojiEntry(id: "smileys-61", emoji: "👽", accessibilityLabel: "alien"),
        EmojiEntry(id: "smileys-62", emoji: "🤖", accessibilityLabel: "robot"),
        EmojiEntry(id: "smileys-63", emoji: "💩", accessibilityLabel: "pile of poo"),
        EmojiEntry(id: "smileys-64", emoji: "😺", accessibilityLabel: "grinning cat"),
        EmojiEntry(id: "smileys-65", emoji: "😸", accessibilityLabel: "grinning cat with smiling eyes"),
        EmojiEntry(id: "smileys-66", emoji: "😹", accessibilityLabel: "cat with tears of joy"),
        EmojiEntry(id: "smileys-67", emoji: "😻", accessibilityLabel: "smiling cat with heart-eyes"),
        EmojiEntry(id: "smileys-68", emoji: "😼", accessibilityLabel: "cat with wry smile"),
        EmojiEntry(id: "smileys-69", emoji: "🙀", accessibilityLabel: "weary cat"),
        EmojiEntry(id: "smileys-70", emoji: "😿", accessibilityLabel: "crying cat"),
        EmojiEntry(id: "smileys-71", emoji: "😾", accessibilityLabel: "pouting cat"),
        EmojiEntry(id: "smileys-72", emoji: "😳", accessibilityLabel: "flushed face"),
        EmojiEntry(id: "smileys-73", emoji: "😲", accessibilityLabel: "astonished face"),
        EmojiEntry(id: "smileys-74", emoji: "😌", accessibilityLabel: "relieved face"),
        EmojiEntry(id: "smileys-75", emoji: "😎", accessibilityLabel: "smiling face with sunglasses"),
        EmojiEntry(id: "smileys-76", emoji: "🤓", accessibilityLabel: "nerd face"),
        EmojiEntry(id: "smileys-77", emoji: "🥸", accessibilityLabel: "disguised face"),
        EmojiEntry(id: "smileys-78", emoji: "🥹", accessibilityLabel: "face holding back tears"),
        EmojiEntry(id: "smileys-79", emoji: "🤯", accessibilityLabel: "exploding head"),
        EmojiEntry(id: "smileys-80", emoji: "🥵", accessibilityLabel: "hot face"),
        EmojiEntry(id: "smileys-81", emoji: "🥶", accessibilityLabel: "cold face"),
        EmojiEntry(id: "smileys-82", emoji: "😕", accessibilityLabel: "confused face"),
        EmojiEntry(id: "smileys-83", emoji: "😖", accessibilityLabel: "confounded face"),
        EmojiEntry(id: "smileys-84", emoji: "😟", accessibilityLabel: "worried face"),
        EmojiEntry(id: "smileys-85", emoji: "😣", accessibilityLabel: "persevering face"),
        EmojiEntry(id: "smileys-86", emoji: "😗", accessibilityLabel: "kissing face"),
        EmojiEntry(id: "smileys-87", emoji: "😙", accessibilityLabel: "kissing face with smiling eyes"),
        EmojiEntry(id: "smileys-88", emoji: "😚", accessibilityLabel: "kissing face with closed eyes"),
        EmojiEntry(id: "smileys-89", emoji: "😘", accessibilityLabel: "face blowing a kiss"),
        EmojiEntry(id: "smileys-90", emoji: "🥲", accessibilityLabel: "smiling face with tear"),
        EmojiEntry(id: "smileys-91", emoji: "😞", accessibilityLabel: "disappointed face"),
        EmojiEntry(id: "smileys-92", emoji: "🙁", accessibilityLabel: "slightly frowning face"),
        EmojiEntry(id: "smileys-93", emoji: "😫", accessibilityLabel: "tired face"),
        EmojiEntry(id: "smileys-94", emoji: "🥱", accessibilityLabel: "yawning face"),
        EmojiEntry(id: "smileys-95", emoji: "😔", accessibilityLabel: "pensive face"),
        EmojiEntry(id: "smileys-96", emoji: "😛", accessibilityLabel: "face with tongue"),
    ]

    public static let people: [EmojiEntry] = [
        EmojiEntry(id: "people-0", emoji: "👋", accessibilityLabel: "waving hand"),
        EmojiEntry(id: "people-1", emoji: "🤚", accessibilityLabel: "raised back of hand"),
        EmojiEntry(id: "people-2", emoji: "🖐️", accessibilityLabel: "hand with fingers splayed"),
        EmojiEntry(id: "people-3", emoji: "✋", accessibilityLabel: "raised hand"),
        EmojiEntry(id: "people-4", emoji: "👌", accessibilityLabel: "OK hand"),
        EmojiEntry(id: "people-5", emoji: "🤌", accessibilityLabel: "pinched fingers"),
        EmojiEntry(id: "people-6", emoji: "✌️", accessibilityLabel: "victory hand"),
        EmojiEntry(id: "people-7", emoji: "🤞", accessibilityLabel: "crossed fingers"),
        EmojiEntry(id: "people-8", emoji: "🤟", accessibilityLabel: "love-you gesture"),
        EmojiEntry(id: "people-9", emoji: "🤘", accessibilityLabel: "sign of the horns"),
        EmojiEntry(id: "people-10", emoji: "👍", accessibilityLabel: "thumbs up"),
        EmojiEntry(id: "people-11", emoji: "👎", accessibilityLabel: "thumbs down"),
        EmojiEntry(id: "people-12", emoji: "✊", accessibilityLabel: "raised fist"),
        EmojiEntry(id: "people-13", emoji: "👊", accessibilityLabel: "oncoming fist"),
        EmojiEntry(id: "people-14", emoji: "🤛", accessibilityLabel: "left-facing fist"),
        EmojiEntry(id: "people-15", emoji: "👏", accessibilityLabel: "clapping hands"),
        EmojiEntry(id: "people-16", emoji: "🙌", accessibilityLabel: "raising hands"),
        EmojiEntry(id: "people-17", emoji: "👐", accessibilityLabel: "open hands"),
        EmojiEntry(id: "people-18", emoji: "🤲", accessibilityLabel: "palms up together"),
        EmojiEntry(id: "people-19", emoji: "🤝", accessibilityLabel: "handshake"),
        EmojiEntry(id: "people-20", emoji: "🙏", accessibilityLabel: "folded hands"),
        EmojiEntry(id: "people-21", emoji: "💅", accessibilityLabel: "nail polish"),
        EmojiEntry(id: "people-22", emoji: "🤳", accessibilityLabel: "selfie"),
        EmojiEntry(id: "people-23", emoji: "👆", accessibilityLabel: "backhand index pointing up"),
        EmojiEntry(id: "people-24", emoji: "👇", accessibilityLabel: "backhand index pointing down"),
        EmojiEntry(id: "people-25", emoji: "👈", accessibilityLabel: "backhand index pointing left"),
        EmojiEntry(id: "people-26", emoji: "👉", accessibilityLabel: "backhand index pointing right"),
        EmojiEntry(id: "people-27", emoji: "🤜", accessibilityLabel: "right-facing fist"),
        EmojiEntry(id: "people-28", emoji: "👤", accessibilityLabel: "bust in silhouette"),
        EmojiEntry(id: "people-29", emoji: "👥", accessibilityLabel: "busts in silhouette"),
        EmojiEntry(id: "people-30", emoji: "🧑", accessibilityLabel: "person"),
        EmojiEntry(id: "people-31", emoji: "👶", accessibilityLabel: "baby"),
        EmojiEntry(id: "people-32", emoji: "👧", accessibilityLabel: "girl"),
        EmojiEntry(id: "people-33", emoji: "👦", accessibilityLabel: "boy"),
        EmojiEntry(id: "people-34", emoji: "👩", accessibilityLabel: "woman"),
        EmojiEntry(id: "people-35", emoji: "👨", accessibilityLabel: "man"),
        EmojiEntry(id: "people-36", emoji: "👴", accessibilityLabel: "old man"),
        EmojiEntry(id: "people-37", emoji: "👵", accessibilityLabel: "old woman"),
        EmojiEntry(id: "people-38", emoji: "🙍", accessibilityLabel: "person frowning"),
        EmojiEntry(id: "people-39", emoji: "🙎", accessibilityLabel: "person pouting"),
        EmojiEntry(id: "people-40", emoji: "🙅", accessibilityLabel: "person gesturing NO"),
        EmojiEntry(id: "people-41", emoji: "🙆", accessibilityLabel: "person gesturing OK"),
        EmojiEntry(id: "people-42", emoji: "👷", accessibilityLabel: "construction worker"),
        EmojiEntry(id: "people-43", emoji: "👩‍⚕️", accessibilityLabel: "woman health worker"),
        EmojiEntry(id: "people-44", emoji: "👨‍⚕️", accessibilityLabel: "man health worker"),
        EmojiEntry(id: "people-45", emoji: "👩‍🏫", accessibilityLabel: "woman teacher"),
        EmojiEntry(id: "people-46", emoji: "👨‍🏫", accessibilityLabel: "man teacher"),
        EmojiEntry(id: "people-47", emoji: "👩‍🎓", accessibilityLabel: "woman student"),
        EmojiEntry(id: "people-48", emoji: "👨‍🎓", accessibilityLabel: "man student"),
        EmojiEntry(id: "people-49", emoji: "👩‍🍳", accessibilityLabel: "woman cook"),
        EmojiEntry(id: "people-50", emoji: "👨‍🍳", accessibilityLabel: "man cook"),
        EmojiEntry(id: "people-51", emoji: "👩‍💻", accessibilityLabel: "woman technologist"),
        EmojiEntry(id: "people-52", emoji: "👨‍💻", accessibilityLabel: "man technologist"),
        EmojiEntry(id: "people-53", emoji: "🕵️", accessibilityLabel: "detective"),
        EmojiEntry(id: "people-54", emoji: "👮", accessibilityLabel: "police officer"),
        EmojiEntry(id: "people-55", emoji: "💂", accessibilityLabel: "guard"),
        EmojiEntry(id: "people-56", emoji: "👷‍♂️", accessibilityLabel: "man construction worker"),
        EmojiEntry(id: "people-57", emoji: "🧑‍🌾", accessibilityLabel: "farmer"),
        EmojiEntry(id: "people-58", emoji: "👸", accessibilityLabel: "princess"),
        EmojiEntry(id: "people-59", emoji: "🤴", accessibilityLabel: "prince"),
        EmojiEntry(id: "people-60", emoji: "🧙", accessibilityLabel: "mage"),
        EmojiEntry(id: "people-61", emoji: "🧝", accessibilityLabel: "elf"),
        EmojiEntry(id: "people-62", emoji: "👻", accessibilityLabel: "ghost"),
        EmojiEntry(id: "people-63", emoji: "💀", accessibilityLabel: "skull"),
        EmojiEntry(id: "people-64", emoji: "🧛", accessibilityLabel: "vampire"),
        EmojiEntry(id: "people-65", emoji: "💃", accessibilityLabel: "woman dancing"),
        EmojiEntry(id: "people-66", emoji: "🕺", accessibilityLabel: "man dancing"),
        EmojiEntry(id: "people-67", emoji: "👯", accessibilityLabel: "people with bunny ears"),
        EmojiEntry(id: "people-68", emoji: "💑", accessibilityLabel: "couple with heart"),
        EmojiEntry(id: "people-69", emoji: "💏", accessibilityLabel: "kiss"),
        EmojiEntry(id: "people-70", emoji: "👪", accessibilityLabel: "family"),
    ]

    public static let animals: [EmojiEntry] = [
        EmojiEntry(id: "animals-0", emoji: "🐶", accessibilityLabel: "dog face"),
        EmojiEntry(id: "animals-1", emoji: "🐱", accessibilityLabel: "cat face"),
        EmojiEntry(id: "animals-2", emoji: "🐭", accessibilityLabel: "mouse face"),
        EmojiEntry(id: "animals-3", emoji: "🐹", accessibilityLabel: "hamster"),
        EmojiEntry(id: "animals-4", emoji: "🐰", accessibilityLabel: "rabbit face"),
        EmojiEntry(id: "animals-5", emoji: "🦊", accessibilityLabel: "fox"),
        EmojiEntry(id: "animals-6", emoji: "🐻", accessibilityLabel: "bear"),
        EmojiEntry(id: "animals-7", emoji: "🐼", accessibilityLabel: "panda"),
        EmojiEntry(id: "animals-8", emoji: "🐨", accessibilityLabel: "koala"),
        EmojiEntry(id: "animals-9", emoji: "🐯", accessibilityLabel: "tiger face"),
        EmojiEntry(id: "animals-10", emoji: "🦁", accessibilityLabel: "lion"),
        EmojiEntry(id: "animals-11", emoji: "🐮", accessibilityLabel: "cow face"),
        EmojiEntry(id: "animals-12", emoji: "🐷", accessibilityLabel: "pig face"),
        EmojiEntry(id: "animals-13", emoji: "🐾", accessibilityLabel: "paw prints"),
        EmojiEntry(id: "animals-14", emoji: "🐸", accessibilityLabel: "frog"),
        EmojiEntry(id: "animals-15", emoji: "🐵", accessibilityLabel: "monkey face"),
        EmojiEntry(id: "animals-16", emoji: "🙈", accessibilityLabel: "see-no-evil monkey"),
        EmojiEntry(id: "animals-17", emoji: "🐒", accessibilityLabel: "monkey"),
        EmojiEntry(id: "animals-18", emoji: "🐐", accessibilityLabel: "goat"),
        EmojiEntry(id: "animals-19", emoji: "🐪", accessibilityLabel: "camel"),
        EmojiEntry(id: "animals-20", emoji: "🦄", accessibilityLabel: "unicorn"),
        EmojiEntry(id: "animals-21", emoji: "🐝", accessibilityLabel: "honeybee"),
        EmojiEntry(id: "animals-22", emoji: "🦋", accessibilityLabel: "butterfly"),
        EmojiEntry(id: "animals-23", emoji: "🐛", accessibilityLabel: "bug"),
        EmojiEntry(id: "animals-24", emoji: "🐜", accessibilityLabel: "ant"),
        EmojiEntry(id: "animals-25", emoji: "🕷️", accessibilityLabel: "spider"),
        EmojiEntry(id: "animals-26", emoji: "🐢", accessibilityLabel: "turtle"),
        EmojiEntry(id: "animals-27", emoji: "🐍", accessibilityLabel: "snake"),
        EmojiEntry(id: "animals-28", emoji: "🦎", accessibilityLabel: "lizard"),
        EmojiEntry(id: "animals-29", emoji: "🐊", accessibilityLabel: "crocodile"),
        EmojiEntry(id: "animals-30", emoji: "🐬", accessibilityLabel: "dolphin"),
        EmojiEntry(id: "animals-31", emoji: "🐳", accessibilityLabel: "spouting whale"),
        EmojiEntry(id: "animals-32", emoji: "🐟", accessibilityLabel: "fish"),
        EmojiEntry(id: "animals-33", emoji: "🐠", accessibilityLabel: "tropical fish"),
        EmojiEntry(id: "animals-34", emoji: "🐙", accessibilityLabel: "octopus"),
        EmojiEntry(id: "animals-35", emoji: "🐚", accessibilityLabel: "spiral shell"),
        EmojiEntry(id: "animals-36", emoji: "🦀", accessibilityLabel: "crab"),
        EmojiEntry(id: "animals-37", emoji: "🐞", accessibilityLabel: "lady beetle"),
        EmojiEntry(id: "animals-38", emoji: "🐓", accessibilityLabel: "rooster"),
        EmojiEntry(id: "animals-39", emoji: "🐤", accessibilityLabel: "baby chick"),
        EmojiEntry(id: "animals-40", emoji: "🐥", accessibilityLabel: "front-facing baby chick"),
        EmojiEntry(id: "animals-41", emoji: "🐦", accessibilityLabel: "bird"),
        EmojiEntry(id: "animals-42", emoji: "🐧", accessibilityLabel: "penguin"),
        EmojiEntry(id: "animals-43", emoji: "🕊️", accessibilityLabel: "dove"),
        EmojiEntry(id: "animals-44", emoji: "🦅", accessibilityLabel: "eagle"),
        EmojiEntry(id: "animals-45", emoji: "🦆", accessibilityLabel: "duck"),
        EmojiEntry(id: "animals-46", emoji: "🦉", accessibilityLabel: "owl"),
        EmojiEntry(id: "animals-47", emoji: "🦜", accessibilityLabel: "parrot"),
        EmojiEntry(id: "animals-48", emoji: "🦚", accessibilityLabel: "peacock"),
        EmojiEntry(id: "animals-49", emoji: "🐘", accessibilityLabel: "elephant"),
        EmojiEntry(id: "animals-50", emoji: "🦏", accessibilityLabel: "rhinoceros"),
        EmojiEntry(id: "animals-51", emoji: "🐫", accessibilityLabel: "two-hump camel"),
        EmojiEntry(id: "animals-52", emoji: "🐃", accessibilityLabel: "water buffalo"),
        EmojiEntry(id: "animals-53", emoji: "🐎", accessibilityLabel: "horse"),
        EmojiEntry(id: "animals-54", emoji: "🦓", accessibilityLabel: "zebra"),
        EmojiEntry(id: "animals-55", emoji: "🦌", accessibilityLabel: "deer"),
        EmojiEntry(id: "animals-56", emoji: "🐺", accessibilityLabel: "wolf"),
        EmojiEntry(id: "animals-57", emoji: "🐿️", accessibilityLabel: "chipmunk"),
        EmojiEntry(id: "animals-58", emoji: "🦥", accessibilityLabel: "sloth"),
        EmojiEntry(id: "animals-59", emoji: "🐈", accessibilityLabel: "cat"),
        EmojiEntry(id: "animals-60", emoji: "🐕", accessibilityLabel: "dog"),
        EmojiEntry(id: "animals-61", emoji: "🐩", accessibilityLabel: "poodle"),
        EmojiEntry(id: "animals-62", emoji: "🦈", accessibilityLabel: "shark"),
    ]

    public static let food: [EmojiEntry] = [
        EmojiEntry(id: "food-0", emoji: "🍏", accessibilityLabel: "green apple"),
        EmojiEntry(id: "food-1", emoji: "🍎", accessibilityLabel: "red apple"),
        EmojiEntry(id: "food-2", emoji: "🍐", accessibilityLabel: "pear"),
        EmojiEntry(id: "food-3", emoji: "🍑", accessibilityLabel: "peach"),
        EmojiEntry(id: "food-4", emoji: "🍉", accessibilityLabel: "watermelon"),
        EmojiEntry(id: "food-5", emoji: "🍓", accessibilityLabel: "strawberry"),
        EmojiEntry(id: "food-6", emoji: "🍈", accessibilityLabel: "melon"),
        EmojiEntry(id: "food-7", emoji: "🍌", accessibilityLabel: "banana"),
        EmojiEntry(id: "food-8", emoji: "🍊", accessibilityLabel: "tangerine"),
        EmojiEntry(id: "food-9", emoji: "🍇", accessibilityLabel: "grapes"),
        EmojiEntry(id: "food-10", emoji: "🍒", accessibilityLabel: "cherries"),
        EmojiEntry(id: "food-11", emoji: "🥥", accessibilityLabel: "coconut"),
        EmojiEntry(id: "food-12", emoji: "🍍", accessibilityLabel: "pineapple"),
        EmojiEntry(id: "food-13", emoji: "🥑", accessibilityLabel: "avocado"),
        EmojiEntry(id: "food-14", emoji: "🍅", accessibilityLabel: "tomato"),
        EmojiEntry(id: "food-15", emoji: "🍆", accessibilityLabel: "eggplant"),
        EmojiEntry(id: "food-16", emoji: "🥕", accessibilityLabel: "carrot"),
        EmojiEntry(id: "food-17", emoji: "🧅", accessibilityLabel: "onion"),
        EmojiEntry(id: "food-18", emoji: "🧄", accessibilityLabel: "garlic"),
        EmojiEntry(id: "food-19", emoji: "🥦", accessibilityLabel: "broccoli"),
        EmojiEntry(id: "food-20", emoji: "🥬", accessibilityLabel: "leafy green"),
        EmojiEntry(id: "food-21", emoji: "🌽", accessibilityLabel: "ear of corn"),
        EmojiEntry(id: "food-22", emoji: "🍚", accessibilityLabel: "cooked rice"),
        EmojiEntry(id: "food-23", emoji: "🍛", accessibilityLabel: "curry rice"),
        EmojiEntry(id: "food-24", emoji: "🍜", accessibilityLabel: "steaming bowl"),
        EmojiEntry(id: "food-25", emoji: "🌵", accessibilityLabel: "cactus"),
        EmojiEntry(id: "food-26", emoji: "🍝", accessibilityLabel: "spaghetti"),
        EmojiEntry(id: "food-27", emoji: "🍣", accessibilityLabel: "sushi"),
        EmojiEntry(id: "food-28", emoji: "🍤", accessibilityLabel: "fried shrimp"),
        EmojiEntry(id: "food-29", emoji: "🍼", accessibilityLabel: "baby bottle"),
        EmojiEntry(id: "food-30", emoji: "🥐", accessibilityLabel: "croissant"),
        EmojiEntry(id: "food-31", emoji: "🥖", accessibilityLabel: "baguette bread"),
        EmojiEntry(id: "food-32", emoji: "🥨", accessibilityLabel: "pretzel"),
        EmojiEntry(id: "food-33", emoji: "🧀", accessibilityLabel: "cheese wedge"),
        EmojiEntry(id: "food-34", emoji: "🥩", accessibilityLabel: "cut of meat"),
        EmojiEntry(id: "food-35", emoji: "🍖", accessibilityLabel: "meat on bone"),
        EmojiEntry(id: "food-36", emoji: "🍗", accessibilityLabel: "poultry leg"),
        EmojiEntry(id: "food-37", emoji: "🍞", accessibilityLabel: "bread"),
        EmojiEntry(id: "food-38", emoji: "🍟", accessibilityLabel: "french fries"),
        EmojiEntry(id: "food-39", emoji: "🍔", accessibilityLabel: "hamburger"),
        EmojiEntry(id: "food-40", emoji: "🍕", accessibilityLabel: "pizza"),
        EmojiEntry(id: "food-41", emoji: "🌭", accessibilityLabel: "hot dog"),
        EmojiEntry(id: "food-42", emoji: "🥪", accessibilityLabel: "sandwich"),
        EmojiEntry(id: "food-43", emoji: "🥫", accessibilityLabel: "canned food"),
        EmojiEntry(id: "food-44", emoji: "🌮", accessibilityLabel: "taco"),
        EmojiEntry(id: "food-45", emoji: "🍩", accessibilityLabel: "doughnut"),
        EmojiEntry(id: "food-46", emoji: "🍪", accessibilityLabel: "cookie"),
        EmojiEntry(id: "food-47", emoji: "🍫", accessibilityLabel: "chocolate bar"),
        EmojiEntry(id: "food-48", emoji: "🍰", accessibilityLabel: "shortcake"),
        EmojiEntry(id: "food-49", emoji: "🧁", accessibilityLabel: "cupcake"),
        EmojiEntry(id: "food-50", emoji: "🍭", accessibilityLabel: "lollipop"),
        EmojiEntry(id: "food-51", emoji: "🍬", accessibilityLabel: "candy"),
        EmojiEntry(id: "food-52", emoji: "🍦", accessibilityLabel: "soft ice cream"),
        EmojiEntry(id: "food-53", emoji: "🍮", accessibilityLabel: "custard"),
        EmojiEntry(id: "food-54", emoji: "🍯", accessibilityLabel: "honey pot"),
        EmojiEntry(id: "food-55", emoji: "☕", accessibilityLabel: "hot beverage"),
        EmojiEntry(id: "food-56", emoji: "🍵", accessibilityLabel: "teacup without handle"),
        EmojiEntry(id: "food-57", emoji: "🧃", accessibilityLabel: "beverage box"),
        EmojiEntry(id: "food-58", emoji: "🥛", accessibilityLabel: "glass of milk"),
        EmojiEntry(id: "food-59", emoji: "🥚", accessibilityLabel: "egg"),
        EmojiEntry(id: "food-60", emoji: "🧈", accessibilityLabel: "butter"),
        EmojiEntry(id: "food-61", emoji: "🍺", accessibilityLabel: "beer mug"),
        EmojiEntry(id: "food-62", emoji: "🥂", accessibilityLabel: "clinking glasses"),
        EmojiEntry(id: "food-63", emoji: "🥤", accessibilityLabel: "cup with straw"),
        EmojiEntry(id: "food-64", emoji: "🥃", accessibilityLabel: "tumbler glass"),
    ]

    public static let travel: [EmojiEntry] = [
        EmojiEntry(id: "travel-0", emoji: "🚗", accessibilityLabel: "automobile"),
        EmojiEntry(id: "travel-1", emoji: "🚕", accessibilityLabel: "taxi"),
        EmojiEntry(id: "travel-2", emoji: "🚙", accessibilityLabel: "sport utility vehicle"),
        EmojiEntry(id: "travel-3", emoji: "🚌", accessibilityLabel: "bus"),
        EmojiEntry(id: "travel-4", emoji: "🚎", accessibilityLabel: "trolleybus"),
        EmojiEntry(id: "travel-5", emoji: "🚓", accessibilityLabel: "police car"),
        EmojiEntry(id: "travel-6", emoji: "🚒", accessibilityLabel: "fire engine"),
        EmojiEntry(id: "travel-7", emoji: "🚑", accessibilityLabel: "ambulance"),
        EmojiEntry(id: "travel-8", emoji: "🚚", accessibilityLabel: "delivery truck"),
        EmojiEntry(id: "travel-9", emoji: "🚛", accessibilityLabel: "articulated lorry"),
        EmojiEntry(id: "travel-10", emoji: "🚜", accessibilityLabel: "tractor"),
        EmojiEntry(id: "travel-11", emoji: "🏍️", accessibilityLabel: "motorcycle"),
        EmojiEntry(id: "travel-12", emoji: "🚲", accessibilityLabel: "bicycle"),
        EmojiEntry(id: "travel-13", emoji: "🛴", accessibilityLabel: "kick scooter"),
        EmojiEntry(id: "travel-14", emoji: "🚴", accessibilityLabel: "person biking"),
        EmojiEntry(id: "travel-15", emoji: "🏃", accessibilityLabel: "person running"),
        EmojiEntry(id: "travel-16", emoji: "🚂", accessibilityLabel: "locomotive"),
        EmojiEntry(id: "travel-17", emoji: "🚅", accessibilityLabel: "bullet train"),
        EmojiEntry(id: "travel-18", emoji: "🚇", accessibilityLabel: "metro"),
        EmojiEntry(id: "travel-19", emoji: "🚉", accessibilityLabel: "station"),
        EmojiEntry(id: "travel-20", emoji: "🚋", accessibilityLabel: "tram car"),
        EmojiEntry(id: "travel-21", emoji: "✈️", accessibilityLabel: "airplane"),
        EmojiEntry(id: "travel-22", emoji: "🛩️", accessibilityLabel: "small airplane"),
        EmojiEntry(id: "travel-23", emoji: "🚁", accessibilityLabel: "helicopter"),
        EmojiEntry(id: "travel-24", emoji: "🚀", accessibilityLabel: "rocket"),
        EmojiEntry(id: "travel-25", emoji: "🛸", accessibilityLabel: "flying saucer"),
        EmojiEntry(id: "travel-26", emoji: "🚢", accessibilityLabel: "ship"),
        EmojiEntry(id: "travel-27", emoji: "⛵", accessibilityLabel: "sailboat"),
        EmojiEntry(id: "travel-28", emoji: "🛶", accessibilityLabel: "canoe"),
        EmojiEntry(id: "travel-29", emoji: "🛵", accessibilityLabel: "motor scooter"),
        EmojiEntry(id: "travel-30", emoji: "🏍", accessibilityLabel: "motorcycle"),
        EmojiEntry(id: "travel-31", emoji: "🚡", accessibilityLabel: "aerial tramway"),
        EmojiEntry(id: "travel-32", emoji: "🚠", accessibilityLabel: "mountain cableway"),
        EmojiEntry(id: "travel-33", emoji: "🚞", accessibilityLabel: "mountain railway"),
        EmojiEntry(id: "travel-34", emoji: "⛽", accessibilityLabel: "fuel pump"),
        EmojiEntry(id: "travel-35", emoji: "🚦", accessibilityLabel: "vertical traffic light"),
        EmojiEntry(id: "travel-36", emoji: "🚧", accessibilityLabel: "construction"),
        EmojiEntry(id: "travel-37", emoji: "🗿", accessibilityLabel: "moai"),
        EmojiEntry(id: "travel-38", emoji: "🗺️", accessibilityLabel: "world map"),
        EmojiEntry(id: "travel-39", emoji: "📌", accessibilityLabel: "pushpin"),
        EmojiEntry(id: "travel-40", emoji: "🏔️", accessibilityLabel: "snow-capped mountain"),
        EmojiEntry(id: "travel-41", emoji: "⛰️", accessibilityLabel: "mountain"),
        EmojiEntry(id: "travel-42", emoji: "🏕️", accessibilityLabel: "camping"),
        EmojiEntry(id: "travel-43", emoji: "🏖️", accessibilityLabel: "beach with umbrella"),
        EmojiEntry(id: "travel-44", emoji: "🏝️", accessibilityLabel: "desert island"),
        EmojiEntry(id: "travel-45", emoji: "🏞️", accessibilityLabel: "national park"),
        EmojiEntry(id: "travel-46", emoji: "🏗️", accessibilityLabel: "building construction"),
        EmojiEntry(id: "travel-47", emoji: "🏠", accessibilityLabel: "house"),
        EmojiEntry(id: "travel-48", emoji: "🏡", accessibilityLabel: "house with garden"),
        EmojiEntry(id: "travel-49", emoji: "🏢", accessibilityLabel: "office building"),
        EmojiEntry(id: "travel-50", emoji: "🏥", accessibilityLabel: "hospital"),
        EmojiEntry(id: "travel-51", emoji: "🏫", accessibilityLabel: "school"),
        EmojiEntry(id: "travel-52", emoji: "🏨", accessibilityLabel: "hotel"),
        EmojiEntry(id: "travel-53", emoji: "🏯", accessibilityLabel: "Japanese castle"),
        EmojiEntry(id: "travel-54", emoji: "💒", accessibilityLabel: "wedding"),
        EmojiEntry(id: "travel-55", emoji: "🕌", accessibilityLabel: "mosque"),
        EmojiEntry(id: "travel-56", emoji: "🗼", accessibilityLabel: "Tokyo tower"),
        EmojiEntry(id: "travel-57", emoji: "⛩️", accessibilityLabel: "shinto shrine"),
        EmojiEntry(id: "travel-58", emoji: "🌉", accessibilityLabel: "bridge at night"),
        EmojiEntry(id: "travel-59", emoji: "🗽", accessibilityLabel: "Statue of Liberty"),
        EmojiEntry(id: "travel-60", emoji: "🌋", accessibilityLabel: "volcano"),
        EmojiEntry(id: "travel-61", emoji: "🌌", accessibilityLabel: "milky way"),
        EmojiEntry(id: "travel-62", emoji: "🌞", accessibilityLabel: "sun with face"),
        EmojiEntry(id: "travel-63", emoji: "⭐", accessibilityLabel: "star"),
        EmojiEntry(id: "travel-64", emoji: "🌈", accessibilityLabel: "rainbow"),
        EmojiEntry(id: "travel-65", emoji: "☀️", accessibilityLabel: "sun"),
        EmojiEntry(id: "travel-66", emoji: "🌤️", accessibilityLabel: "sun behind small cloud"),
        EmojiEntry(id: "travel-67", emoji: "⛅", accessibilityLabel: "sun behind cloud"),
        EmojiEntry(id: "travel-68", emoji: "🌥️", accessibilityLabel: "sun behind large cloud"),
        EmojiEntry(id: "travel-69", emoji: "☁️", accessibilityLabel: "cloud"),
        EmojiEntry(id: "travel-70", emoji: "🌦️", accessibilityLabel: "sun behind rain cloud"),
        EmojiEntry(id: "travel-71", emoji: "🌧️", accessibilityLabel: "cloud with rain"),
        EmojiEntry(id: "travel-72", emoji: "⛈️", accessibilityLabel: "cloud with lightning and rain"),
        EmojiEntry(id: "travel-73", emoji: "❄️", accessibilityLabel: "snowflake"),
        EmojiEntry(id: "travel-74", emoji: "⚡", accessibilityLabel: "high voltage"),
        EmojiEntry(id: "travel-75", emoji: "🌪️", accessibilityLabel: "tornado"),
        EmojiEntry(id: "travel-76", emoji: "🌊", accessibilityLabel: "water wave"),
        EmojiEntry(id: "travel-77", emoji: "🏔", accessibilityLabel: "snow-capped mountain"),
    ]

    public static let activities: [EmojiEntry] = [
        EmojiEntry(id: "activities-0", emoji: "⚽", accessibilityLabel: "soccer ball"),
        EmojiEntry(id: "activities-1", emoji: "🏀", accessibilityLabel: "basketball"),
        EmojiEntry(id: "activities-2", emoji: "🏈", accessibilityLabel: "american football"),
        EmojiEntry(id: "activities-3", emoji: "⚾", accessibilityLabel: "baseball"),
        EmojiEntry(id: "activities-4", emoji: "🎾", accessibilityLabel: "tennis"),
        EmojiEntry(id: "activities-5", emoji: "🏐", accessibilityLabel: "volleyball"),
        EmojiEntry(id: "activities-6", emoji: "🏑", accessibilityLabel: "field hockey"),
        EmojiEntry(id: "activities-7", emoji: "🏓", accessibilityLabel: "ping pong"),
        EmojiEntry(id: "activities-8", emoji: "🏸", accessibilityLabel: "badminton"),
        EmojiEntry(id: "activities-9", emoji: "🥊", accessibilityLabel: "boxing glove"),
        EmojiEntry(id: "activities-10", emoji: "🥋", accessibilityLabel: "martial arts uniform"),
        EmojiEntry(id: "activities-11", emoji: "⛳", accessibilityLabel: "flag in hole"),
        EmojiEntry(id: "activities-12", emoji: "🏹", accessibilityLabel: "bow and arrow"),
        EmojiEntry(id: "activities-13", emoji: "🎣", accessibilityLabel: "fishing pole"),
        EmojiEntry(id: "activities-14", emoji: "🎽", accessibilityLabel: "running shirt"),
        EmojiEntry(id: "activities-15", emoji: "⛷️", accessibilityLabel: "skier"),
        EmojiEntry(id: "activities-16", emoji: "🏂", accessibilityLabel: "snowboarder"),
        EmojiEntry(id: "activities-17", emoji: "🏋️", accessibilityLabel: "person lifting weights"),
        EmojiEntry(id: "activities-18", emoji: "🤸", accessibilityLabel: "person cartwheeling"),
        EmojiEntry(id: "activities-19", emoji: "🏄", accessibilityLabel: "person surfing"),
        EmojiEntry(id: "activities-20", emoji: "🏊", accessibilityLabel: "person swimming"),
        EmojiEntry(id: "activities-21", emoji: "🚵", accessibilityLabel: "person mountain biking"),
        EmojiEntry(id: "activities-22", emoji: "🏇", accessibilityLabel: "horse racing"),
        EmojiEntry(id: "activities-23", emoji: "🤼", accessibilityLabel: "people wrestling"),
        EmojiEntry(id: "activities-24", emoji: "🤽", accessibilityLabel: "person playing water polo"),
        EmojiEntry(id: "activities-25", emoji: "🤾", accessibilityLabel: "person playing handball"),
        EmojiEntry(id: "activities-26", emoji: "🎯", accessibilityLabel: "bullseye"),
        EmojiEntry(id: "activities-27", emoji: "🎱", accessibilityLabel: "pool 8 ball"),
        EmojiEntry(id: "activities-28", emoji: "🕹️", accessibilityLabel: "joystick"),
        EmojiEntry(id: "activities-29", emoji: "🎲", accessibilityLabel: "game die"),
        EmojiEntry(id: "activities-30", emoji: "🧩", accessibilityLabel: "puzzle piece"),
        EmojiEntry(id: "activities-31", emoji: "♟️", accessibilityLabel: "chess pawn"),
        EmojiEntry(id: "activities-32", emoji: "🎭", accessibilityLabel: "performing arts"),
        EmojiEntry(id: "activities-33", emoji: "🎨", accessibilityLabel: "artist palette"),
        EmojiEntry(id: "activities-34", emoji: "🎬", accessibilityLabel: "clapper board"),
        EmojiEntry(id: "activities-35", emoji: "🎤", accessibilityLabel: "microphone"),
        EmojiEntry(id: "activities-36", emoji: "🎧", accessibilityLabel: "headphone"),
        EmojiEntry(id: "activities-37", emoji: "🎵", accessibilityLabel: "musical note"),
        EmojiEntry(id: "activities-38", emoji: "🎶", accessibilityLabel: "musical notes"),
        EmojiEntry(id: "activities-39", emoji: "🎸", accessibilityLabel: "guitar"),
        EmojiEntry(id: "activities-40", emoji: "🥁", accessibilityLabel: "drum"),
        EmojiEntry(id: "activities-41", emoji: "🎹", accessibilityLabel: "musical keyboard"),
        EmojiEntry(id: "activities-42", emoji: "🏆", accessibilityLabel: "trophy"),
        EmojiEntry(id: "activities-43", emoji: "🥇", accessibilityLabel: "1st place medal"),
        EmojiEntry(id: "activities-44", emoji: "🥈", accessibilityLabel: "2nd place medal"),
        EmojiEntry(id: "activities-45", emoji: "🥉", accessibilityLabel: "3rd place medal"),
        EmojiEntry(id: "activities-46", emoji: "🏵", accessibilityLabel: "rosette"),
        EmojiEntry(id: "activities-47", emoji: "🎁", accessibilityLabel: "wrapped gift"),
        EmojiEntry(id: "activities-48", emoji: "🎉", accessibilityLabel: "party popper"),
        EmojiEntry(id: "activities-49", emoji: "🎊", accessibilityLabel: "confetti ball"),
        EmojiEntry(id: "activities-50", emoji: "🎈", accessibilityLabel: "balloon"),
        EmojiEntry(id: "activities-51", emoji: "🎆", accessibilityLabel: "fireworks"),
        EmojiEntry(id: "activities-52", emoji: "✨", accessibilityLabel: "sparkles"),
        EmojiEntry(id: "activities-53", emoji: "🌟", accessibilityLabel: "glowing star"),
        EmojiEntry(id: "activities-54", emoji: "🎇", accessibilityLabel: "sparkler"),
        EmojiEntry(id: "activities-55", emoji: "🪄", accessibilityLabel: "magic wand"),
    ]

    public static let objects: [EmojiEntry] = [
        EmojiEntry(id: "objects-0", emoji: "📱", accessibilityLabel: "mobile phone"),
        EmojiEntry(id: "objects-1", emoji: "📲", accessibilityLabel: "mobile phone with arrow"),
        EmojiEntry(id: "objects-2", emoji: "☎️", accessibilityLabel: "telephone"),
        EmojiEntry(id: "objects-3", emoji: "💻", accessibilityLabel: "laptop"),
        EmojiEntry(id: "objects-4", emoji: "💻️", accessibilityLabel: "laptop"),
        EmojiEntry(id: "objects-5", emoji: "🖥️", accessibilityLabel: "desktop computer"),
        EmojiEntry(id: "objects-6", emoji: "🖨️", accessibilityLabel: "printer"),
        EmojiEntry(id: "objects-7", emoji: "⌨️", accessibilityLabel: "keyboard"),
        EmojiEntry(id: "objects-8", emoji: "🖱️", accessibilityLabel: "computer mouse"),
        EmojiEntry(id: "objects-9", emoji: "💽", accessibilityLabel: "computer disk"),
        EmojiEntry(id: "objects-10", emoji: "💾", accessibilityLabel: "floppy disk"),
        EmojiEntry(id: "objects-11", emoji: "💿", accessibilityLabel: "optical disk"),
        EmojiEntry(id: "objects-12", emoji: "📷", accessibilityLabel: "camera"),
        EmojiEntry(id: "objects-13", emoji: "📸", accessibilityLabel: "camera with flash"),
        EmojiEntry(id: "objects-14", emoji: "📹", accessibilityLabel: "video camera"),
        EmojiEntry(id: "objects-15", emoji: "🎥", accessibilityLabel: "movie camera"),
        EmojiEntry(id: "objects-16", emoji: "📺", accessibilityLabel: "television"),
        EmojiEntry(id: "objects-17", emoji: "📻", accessibilityLabel: "radio"),
        EmojiEntry(id: "objects-18", emoji: "🎙️", accessibilityLabel: "studio microphone"),
        EmojiEntry(id: "objects-19", emoji: "⏰", accessibilityLabel: "alarm clock"),
        EmojiEntry(id: "objects-20", emoji: "⌚", accessibilityLabel: "watch"),
        EmojiEntry(id: "objects-21", emoji: "⏱️", accessibilityLabel: "stopwatch"),
        EmojiEntry(id: "objects-22", emoji: "⏲️", accessibilityLabel: "timer clock"),
        EmojiEntry(id: "objects-23", emoji: "🕰️", accessibilityLabel: "mantelpiece clock"),
        EmojiEntry(id: "objects-24", emoji: "🌗", accessibilityLabel: "last quarter moon"),
        EmojiEntry(id: "objects-25", emoji: "🔋", accessibilityLabel: "battery"),
        EmojiEntry(id: "objects-26", emoji: "🔌", accessibilityLabel: "electric plug"),
        EmojiEntry(id: "objects-27", emoji: "💡", accessibilityLabel: "light bulb"),
        EmojiEntry(id: "objects-28", emoji: "🔦", accessibilityLabel: "flashlight"),
        EmojiEntry(id: "objects-29", emoji: "🕯️", accessibilityLabel: "candle"),
        EmojiEntry(id: "objects-30", emoji: "🔑", accessibilityLabel: "key"),
        EmojiEntry(id: "objects-31", emoji: "🔒", accessibilityLabel: "locked"),
        EmojiEntry(id: "objects-32", emoji: "🔓", accessibilityLabel: "unlocked"),
        EmojiEntry(id: "objects-33", emoji: "🔨", accessibilityLabel: "hammer"),
        EmojiEntry(id: "objects-34", emoji: "🪓", accessibilityLabel: "axe"),
        EmojiEntry(id: "objects-35", emoji: "🔧", accessibilityLabel: "wrench"),
        EmojiEntry(id: "objects-36", emoji: "🔩", accessibilityLabel: "nut and bolt"),
        EmojiEntry(id: "objects-37", emoji: "⚙️", accessibilityLabel: "gear"),
        EmojiEntry(id: "objects-38", emoji: "⚗️", accessibilityLabel: "alembic"),
        EmojiEntry(id: "objects-39", emoji: "🔬", accessibilityLabel: "microscope"),
        EmojiEntry(id: "objects-40", emoji: "🔭", accessibilityLabel: "telescope"),
        EmojiEntry(id: "objects-41", emoji: "📰", accessibilityLabel: "newspaper"),
        EmojiEntry(id: "objects-42", emoji: "📖", accessibilityLabel: "open book"),
        EmojiEntry(id: "objects-43", emoji: "📕", accessibilityLabel: "closed book"),
        EmojiEntry(id: "objects-44", emoji: "📓", accessibilityLabel: "notebook"),
        EmojiEntry(id: "objects-45", emoji: "📝", accessibilityLabel: "memo"),
        EmojiEntry(id: "objects-46", emoji: "✏️", accessibilityLabel: "pencil"),
        EmojiEntry(id: "objects-47", emoji: "🖊️", accessibilityLabel: "pen"),
        EmojiEntry(id: "objects-48", emoji: "🖋️", accessibilityLabel: "fountain pen"),
        EmojiEntry(id: "objects-49", emoji: "🖌️", accessibilityLabel: "paintbrush"),
        EmojiEntry(id: "objects-50", emoji: "📄", accessibilityLabel: "page facing up"),
        EmojiEntry(id: "objects-51", emoji: "📁", accessibilityLabel: "file folder"),
        EmojiEntry(id: "objects-52", emoji: "🗂️", accessibilityLabel: "card index dividers"),
        EmojiEntry(id: "objects-53", emoji: "📅", accessibilityLabel: "calendar"),
        EmojiEntry(id: "objects-54", emoji: "📆", accessibilityLabel: "tear-off calendar"),
        EmojiEntry(id: "objects-55", emoji: "📈", accessibilityLabel: "chart increasing"),
        EmojiEntry(id: "objects-56", emoji: "📉", accessibilityLabel: "chart decreasing"),
        EmojiEntry(id: "objects-57", emoji: "📊", accessibilityLabel: "bar chart"),
        EmojiEntry(id: "objects-58", emoji: "📋", accessibilityLabel: "clipboard"),
        EmojiEntry(id: "objects-59", emoji: "📌", accessibilityLabel: "pushpin"),
        EmojiEntry(id: "objects-60", emoji: "📎", accessibilityLabel: "paperclip"),
        EmojiEntry(id: "objects-61", emoji: "🗑️", accessibilityLabel: "wastebasket"),
        EmojiEntry(id: "objects-62", emoji: "💰", accessibilityLabel: "money bag"),
        EmojiEntry(id: "objects-63", emoji: "💵", accessibilityLabel: "dollar banknote"),
        EmojiEntry(id: "objects-64", emoji: "💸", accessibilityLabel: "money with wings"),
        EmojiEntry(id: "objects-65", emoji: "💳", accessibilityLabel: "credit card"),
        EmojiEntry(id: "objects-66", emoji: "⚖️", accessibilityLabel: "balance scale"),
        EmojiEntry(id: "objects-67", emoji: "🧱", accessibilityLabel: "brick"),
        EmojiEntry(id: "objects-68", emoji: "🛒", accessibilityLabel: "shopping cart"),
        EmojiEntry(id: "objects-69", emoji: "🧺", accessibilityLabel: "basket"),
        EmojiEntry(id: "objects-70", emoji: "🎒", accessibilityLabel: "backpack"),
        EmojiEntry(id: "objects-71", emoji: "🧳", accessibilityLabel: "luggage"),
        EmojiEntry(id: "objects-72", emoji: "🧴", accessibilityLabel: "lotion bottle"),
        EmojiEntry(id: "objects-73", emoji: "🧹", accessibilityLabel: "broom"),
        EmojiEntry(id: "objects-74", emoji: "🧸", accessibilityLabel: "teddy bear"),
        EmojiEntry(id: "objects-75", emoji: "🛁", accessibilityLabel: "bathtub"),
        EmojiEntry(id: "objects-76", emoji: "🛋️", accessibilityLabel: "couch and lamp"),
        EmojiEntry(id: "objects-77", emoji: "🛏️", accessibilityLabel: "bed"),
        EmojiEntry(id: "objects-78", emoji: "🧷", accessibilityLabel: "safety pin"),
        EmojiEntry(id: "objects-79", emoji: "🕮", accessibilityLabel: "book"),
        EmojiEntry(id: "objects-80", emoji: "🔔", accessibilityLabel: "bell"),
        EmojiEntry(id: "objects-81", emoji: "📣", accessibilityLabel: "megaphone"),
        EmojiEntry(id: "objects-82", emoji: "📢", accessibilityLabel: "loudspeaker"),
        EmojiEntry(id: "objects-83", emoji: "🕐", accessibilityLabel: "one o’clock"),
        EmojiEntry(id: "objects-84", emoji: "💬", accessibilityLabel: "speech balloon"),
        EmojiEntry(id: "objects-85", emoji: "💭", accessibilityLabel: "thought balloon"),
        EmojiEntry(id: "objects-86", emoji: "🔍", accessibilityLabel: "magnifying glass tilted left"),
        EmojiEntry(id: "objects-87", emoji: "🔎", accessibilityLabel: "magnifying glass tilted right"),
        EmojiEntry(id: "objects-88", emoji: "⚓", accessibilityLabel: "anchor"),
        EmojiEntry(id: "objects-89", emoji: "🧭", accessibilityLabel: "compass"),
        EmojiEntry(id: "objects-90", emoji: "💍", accessibilityLabel: "ring"),
        EmojiEntry(id: "objects-91", emoji: "🏷️", accessibilityLabel: "label"),
        EmojiEntry(id: "objects-92", emoji: "🚀", accessibilityLabel: "rocket"),
    ]

    public static let symbols: [EmojiEntry] = [
        EmojiEntry(id: "symbols-0", emoji: "❤️", accessibilityLabel: "red heart"),
        EmojiEntry(id: "symbols-1", emoji: "🧡", accessibilityLabel: "orange heart"),
        EmojiEntry(id: "symbols-2", emoji: "💛", accessibilityLabel: "yellow heart"),
        EmojiEntry(id: "symbols-3", emoji: "💚", accessibilityLabel: "green heart"),
        EmojiEntry(id: "symbols-4", emoji: "💙", accessibilityLabel: "blue heart"),
        EmojiEntry(id: "symbols-5", emoji: "💜", accessibilityLabel: "purple heart"),
        EmojiEntry(id: "symbols-6", emoji: "🖤", accessibilityLabel: "black heart"),
        EmojiEntry(id: "symbols-7", emoji: "🤍", accessibilityLabel: "white heart"),
        EmojiEntry(id: "symbols-8", emoji: "🤎", accessibilityLabel: "brown heart"),
        EmojiEntry(id: "symbols-9", emoji: "💔", accessibilityLabel: "broken heart"),
        EmojiEntry(id: "symbols-10", emoji: "❣️", accessibilityLabel: "heart exclamation"),
        EmojiEntry(id: "symbols-11", emoji: "💕", accessibilityLabel: "two hearts"),
        EmojiEntry(id: "symbols-12", emoji: "💞", accessibilityLabel: "revolving hearts"),
        EmojiEntry(id: "symbols-13", emoji: "💓", accessibilityLabel: "beating heart"),
        EmojiEntry(id: "symbols-14", emoji: "💗", accessibilityLabel: "growing heart"),
        EmojiEntry(id: "symbols-15", emoji: "💖", accessibilityLabel: "sparkling heart"),
        EmojiEntry(id: "symbols-16", emoji: "💘", accessibilityLabel: "heart with arrow"),
        EmojiEntry(id: "symbols-17", emoji: "💝", accessibilityLabel: "heart with ribbon"),
        EmojiEntry(id: "symbols-18", emoji: "💟", accessibilityLabel: "heart decoration"),
        EmojiEntry(id: "symbols-19", emoji: "💋", accessibilityLabel: "kiss mark"),
        EmojiEntry(id: "symbols-20", emoji: "💯", accessibilityLabel: "hundred points"),
        EmojiEntry(id: "symbols-21", emoji: "💢", accessibilityLabel: "anger symbol"),
        EmojiEntry(id: "symbols-22", emoji: "💥", accessibilityLabel: "collision"),
        EmojiEntry(id: "symbols-23", emoji: "💦", accessibilityLabel: "sweat droplets"),
        EmojiEntry(id: "symbols-24", emoji: "💨", accessibilityLabel: "dashing away"),
        EmojiEntry(id: "symbols-25", emoji: "💩", accessibilityLabel: "pile of poo"),
        EmojiEntry(id: "symbols-26", emoji: "💫", accessibilityLabel: "dizzy"),
        EmojiEntry(id: "symbols-27", emoji: "🔥", accessibilityLabel: "fire"),
        EmojiEntry(id: "symbols-28", emoji: "⭐", accessibilityLabel: "star"),
        EmojiEntry(id: "symbols-29", emoji: "🌟", accessibilityLabel: "glowing star"),
        EmojiEntry(id: "symbols-30", emoji: "✨", accessibilityLabel: "sparkles"),
        EmojiEntry(id: "symbols-31", emoji: "⚡", accessibilityLabel: "high voltage"),
        EmojiEntry(id: "symbols-32", emoji: "💤", accessibilityLabel: "ZZZ"),
        EmojiEntry(id: "symbols-33", emoji: "💣", accessibilityLabel: "bomb"),
        EmojiEntry(id: "symbols-34", emoji: "🆗", accessibilityLabel: "OK button"),
        EmojiEntry(id: "symbols-35", emoji: "🆒", accessibilityLabel: "COOL button"),
        EmojiEntry(id: "symbols-36", emoji: "🆕", accessibilityLabel: "NEW button"),
        EmojiEntry(id: "symbols-37", emoji: "🆙", accessibilityLabel: "UP! button"),
        EmojiEntry(id: "symbols-38", emoji: "🔝", accessibilityLabel: "TOP arrow"),
        EmojiEntry(id: "symbols-39", emoji: "✅", accessibilityLabel: "check mark button"),
        EmojiEntry(id: "symbols-40", emoji: "❌", accessibilityLabel: "cross mark"),
        EmojiEntry(id: "symbols-41", emoji: "❎", accessibilityLabel: "cross mark button"),
        EmojiEntry(id: "symbols-42", emoji: "❗", accessibilityLabel: "red exclamation mark"),
        EmojiEntry(id: "symbols-43", emoji: "❓", accessibilityLabel: "red question mark"),
        EmojiEntry(id: "symbols-44", emoji: "❕", accessibilityLabel: "white exclamation mark"),
        EmojiEntry(id: "symbols-45", emoji: "⚠️", accessibilityLabel: "warning"),
        EmojiEntry(id: "symbols-46", emoji: "🚫", accessibilityLabel: "prohibited"),
        EmojiEntry(id: "symbols-47", emoji: "⚖️", accessibilityLabel: "balance scale"),
        EmojiEntry(id: "symbols-48", emoji: "♻️", accessibilityLabel: "recycling symbol"),
        EmojiEntry(id: "symbols-49", emoji: "🔱", accessibilityLabel: "trident emblem"),
        EmojiEntry(id: "symbols-50", emoji: "☮️", accessibilityLabel: "peace symbol"),
        EmojiEntry(id: "symbols-51", emoji: "✝️", accessibilityLabel: "latin cross"),
        EmojiEntry(id: "symbols-52", emoji: "☯️", accessibilityLabel: "yin yang"),
        EmojiEntry(id: "symbols-53", emoji: "☸️", accessibilityLabel: "wheel of dharma"),
        EmojiEntry(id: "symbols-54", emoji: "🕉️", accessibilityLabel: "om"),
        EmojiEntry(id: "symbols-55", emoji: "✡️", accessibilityLabel: "star of David"),
        EmojiEntry(id: "symbols-56", emoji: "☀️", accessibilityLabel: "sun"),
        EmojiEntry(id: "symbols-57", emoji: "🌙", accessibilityLabel: "crescent moon"),
        EmojiEntry(id: "symbols-58", emoji: "⬆️", accessibilityLabel: "up arrow"),
        EmojiEntry(id: "symbols-59", emoji: "⬇️", accessibilityLabel: "down arrow"),
        EmojiEntry(id: "symbols-60", emoji: "⬅️", accessibilityLabel: "left arrow"),
        EmojiEntry(id: "symbols-61", emoji: "➡️", accessibilityLabel: "right arrow"),
        EmojiEntry(id: "symbols-62", emoji: "🔁", accessibilityLabel: "repeat button"),
        EmojiEntry(id: "symbols-63", emoji: "🔀", accessibilityLabel: "shuffle tracks button"),
        EmojiEntry(id: "symbols-64", emoji: "▶️", accessibilityLabel: "play button"),
        EmojiEntry(id: "symbols-65", emoji: "⏸️", accessibilityLabel: "pause button"),
        EmojiEntry(id: "symbols-66", emoji: "⏹️", accessibilityLabel: "stop button"),
        EmojiEntry(id: "symbols-67", emoji: "🔺", accessibilityLabel: "red triangle pointed up"),
        EmojiEntry(id: "symbols-68", emoji: "🔇", accessibilityLabel: "muted speaker"),
        EmojiEntry(id: "symbols-69", emoji: "🔈", accessibilityLabel: "speaker low volume"),
        EmojiEntry(id: "symbols-70", emoji: "🔉", accessibilityLabel: "speaker medium volume"),
        EmojiEntry(id: "symbols-71", emoji: "🔊", accessibilityLabel: "speaker high volume"),
        EmojiEntry(id: "symbols-72", emoji: "📶", accessibilityLabel: "antenna bars"),
        EmojiEntry(id: "symbols-73", emoji: "📵", accessibilityLabel: "no mobile phones"),
        EmojiEntry(id: "symbols-74", emoji: "🔞", accessibilityLabel: "no one under eighteen"),
        EmojiEntry(id: "symbols-75", emoji: "♿", accessibilityLabel: "wheelchair symbol"),
        EmojiEntry(id: "symbols-76", emoji: "🚾", accessibilityLabel: "water closet"),
        EmojiEntry(id: "symbols-77", emoji: "🚻", accessibilityLabel: "restroom"),
        EmojiEntry(id: "symbols-78", emoji: "🎦", accessibilityLabel: "cinema"),
        EmojiEntry(id: "symbols-79", emoji: "#️⃣", accessibilityLabel: "keycap: #"),
        EmojiEntry(id: "symbols-80", emoji: "*️⃣", accessibilityLabel: "keycap: *"),
        EmojiEntry(id: "symbols-81", emoji: "0️⃣", accessibilityLabel: "keycap: 0"),
        EmojiEntry(id: "symbols-82", emoji: "1️⃣", accessibilityLabel: "keycap: 1"),
        EmojiEntry(id: "symbols-83", emoji: "2️⃣", accessibilityLabel: "keycap: 2"),
        EmojiEntry(id: "symbols-84", emoji: "3️⃣", accessibilityLabel: "keycap: 3"),
        EmojiEntry(id: "symbols-85", emoji: "4️⃣", accessibilityLabel: "keycap: 4"),
        EmojiEntry(id: "symbols-86", emoji: "5️⃣", accessibilityLabel: "keycap: 5"),
        EmojiEntry(id: "symbols-87", emoji: "6️⃣", accessibilityLabel: "keycap: 6"),
        EmojiEntry(id: "symbols-88", emoji: "7️⃣", accessibilityLabel: "keycap: 7"),
        EmojiEntry(id: "symbols-89", emoji: "8️⃣", accessibilityLabel: "keycap: 8"),
        EmojiEntry(id: "symbols-90", emoji: "9️⃣", accessibilityLabel: "keycap: 9"),
    ]

    public static let flags: [EmojiEntry] = [
        EmojiEntry(id: "flags-0", emoji: "🇳🇵", accessibilityLabel: "flag: Nepal"),
        EmojiEntry(id: "flags-1", emoji: "🇮🇳", accessibilityLabel: "flag: India"),
        EmojiEntry(id: "flags-2", emoji: "🇺🇸", accessibilityLabel: "flag: United States"),
        EmojiEntry(id: "flags-3", emoji: "🇬🇧", accessibilityLabel: "flag: United Kingdom"),
        EmojiEntry(id: "flags-4", emoji: "🇨🇳", accessibilityLabel: "flag: China"),
        EmojiEntry(id: "flags-5", emoji: "🇯🇵", accessibilityLabel: "flag: Japan"),
        EmojiEntry(id: "flags-6", emoji: "🇰🇷", accessibilityLabel: "flag: South Korea"),
        EmojiEntry(id: "flags-7", emoji: "🇦🇺", accessibilityLabel: "flag: Australia"),
        EmojiEntry(id: "flags-8", emoji: "🇨🇦", accessibilityLabel: "flag: Canada"),
        EmojiEntry(id: "flags-9", emoji: "🇩🇪", accessibilityLabel: "flag: Germany"),
        EmojiEntry(id: "flags-10", emoji: "🇫🇷", accessibilityLabel: "flag: France"),
        EmojiEntry(id: "flags-11", emoji: "🇷🇺", accessibilityLabel: "flag: Russia"),
        EmojiEntry(id: "flags-12", emoji: "🇧🇷", accessibilityLabel: "flag: Brazil"),
        EmojiEntry(id: "flags-13", emoji: "🇿🇦", accessibilityLabel: "flag: South Africa"),
        EmojiEntry(id: "flags-14", emoji: "🇦🇪", accessibilityLabel: "flag: United Arab Emirates"),
        EmojiEntry(id: "flags-15", emoji: "🇸🇦", accessibilityLabel: "flag: Saudi Arabia"),
        EmojiEntry(id: "flags-16", emoji: "🇶🇦", accessibilityLabel: "flag: Qatar"),
        EmojiEntry(id: "flags-17", emoji: "🇲🇾", accessibilityLabel: "flag: Malaysia"),
        EmojiEntry(id: "flags-18", emoji: "🇸🇬", accessibilityLabel: "flag: Singapore"),
        EmojiEntry(id: "flags-19", emoji: "🏳️", accessibilityLabel: "white flag"),
        EmojiEntry(id: "flags-20", emoji: "🏴", accessibilityLabel: "black flag"),
        EmojiEntry(id: "flags-21", emoji: "🏳️‍🌈", accessibilityLabel: "rainbow flag"),
        EmojiEntry(id: "flags-22", emoji: "🏁", accessibilityLabel: "chequered flag"),
        EmojiEntry(id: "flags-23", emoji: "🚩", accessibilityLabel: "triangular flag"),
        EmojiEntry(id: "flags-24", emoji: "🇱🇰", accessibilityLabel: "flag: Sri Lanka"),
        EmojiEntry(id: "flags-25", emoji: "🇧🇩", accessibilityLabel: "flag: Bangladesh"),
        EmojiEntry(id: "flags-26", emoji: "🇵🇰", accessibilityLabel: "flag: Pakistan"),
        EmojiEntry(id: "flags-27", emoji: "🇧🇹", accessibilityLabel: "flag: Bhutan"),
        EmojiEntry(id: "flags-28", emoji: "🇹🇭", accessibilityLabel: "flag: Thailand"),
        EmojiEntry(id: "flags-29", emoji: "🏴‍☠️", accessibilityLabel: "pirate flag"),
    ]

    /// Returns the curated static entries for a category (empty for `.recent`, which is loaded from preferences).
    public static func entries(for category: EmojiCategory) -> [EmojiEntry] {
        switch category {
        case .recent: return []
        case .smileys: return smileys
        case .people: return people
        case .animals: return animals
        case .food: return food
        case .travel: return travel
        case .activities: return activities
        case .objects: return objects
        case .symbols: return symbols
        case .flags: return flags
        }
    }

    /// Converts a list of recent emoji strings into `EmojiEntry` values with VoiceOver labels.
    public static func recentEntries(from recents: [String]) -> [EmojiEntry] {
        recents.enumerated().map { index, emoji in
            EmojiEntry(id: "recent-\(index)-\(emoji)", emoji: emoji, accessibilityLabel: accessibilityLabel(for: emoji))
        }
    }

    /// Returns an updated MRU recent-emoji list with `emoji` moved to the front and capped at `maxCount`.
    public static func updatedRecents(inserting emoji: String, into current: [String], maxCount: Int = maxRecentCount) -> [String] {
        guard !emoji.isEmpty, maxCount > 0 else { return Array(current.prefix(max(0, maxCount))) }
        var updated = current.filter { $0 != emoji && !$0.isEmpty }
        updated.insert(emoji, at: 0)
        if updated.count > maxCount {
            updated.removeLast(updated.count - maxCount)
        }
        return updated
    }

    private static let labelsByEmoji: [String: String] = {
        var map: [String: String] = [:]
        let allLists = [smileys, people, animals, food, travel, activities, objects, symbols, flags]
        for list in allLists {
            for entry in list where map[entry.emoji] == nil {
                map[entry.emoji] = entry.accessibilityLabel
            }
        }
        return map
    }()

    /// Returns a human-readable VoiceOver label for an emoji, including skin-tone descriptions when present.
    public static func accessibilityLabel(for emoji: String) -> String {
        if let direct = labelsByEmoji[emoji] {
            return direct
        }
        let variants = skinToneVariants(for: emoji)
        if let base = variants.first, let baseLabel = labelsByEmoji[base] {
            if let toneName = skinToneName(in: emoji) {
                return "\(baseLabel), \(toneName)"
            }
            return baseLabel
        }
        return emoji
    }

    private static func skinToneName(in emoji: String) -> String? {
        for scalar in emoji.unicodeScalars {
            switch scalar.value {
            case 0x1F3FB: return "light skin tone"
            case 0x1F3FC: return "medium-light skin tone"
            case 0x1F3FD: return "medium skin tone"
            case 0x1F3FE: return "medium-dark skin tone"
            case 0x1F3FF: return "dark skin tone"
            default: continue
            }
        }
        return nil
    }

    private static let variationSelector16: UInt32 = 0xFE0F
    private static let zwj: UInt32 = 0x200D
    private static let fitzpatrickFirst: UInt32 = 0x1F3FB
    private static let fitzpatrickLast: UInt32 = 0x1F3FF

    private static let skinToneModifiers: [String] = [
        "\u{1F3FB}", // Light
        "\u{1F3FC}", // Medium-Light
        "\u{1F3FD}", // Medium
        "\u{1F3FE}", // Medium-Dark
        "\u{1F3FF}", // Dark
    ]

    private static let skinToneBases: Set<UInt32> = [
        0x261D, 0x270A, 0x270B, 0x270C, 0x270D, 0x1F446, 0x1F447, 0x1F448,
        0x1F449, 0x1F44A, 0x1F44B, 0x1F44C, 0x1F44D, 0x1F44E, 0x1F44F, 0x1F450,
        0x1F485, 0x1F4AA, 0x1F590, 0x1F64C, 0x1F64F, 0x1F90C, 0x1F918, 0x1F91A,
        0x1F91B, 0x1F91C, 0x1F91D, 0x1F91E, 0x1F91F, 0x1F932, 0x1F933, 0x1F466,
        0x1F467, 0x1F468, 0x1F469, 0x1F46E, 0x1F474, 0x1F475, 0x1F476, 0x1F477,
        0x1F478, 0x1F482, 0x1F483, 0x1F575, 0x1F57A, 0x1F645, 0x1F646, 0x1F64D,
        0x1F64E, 0x1F934, 0x1F9D1, 0x1F9D9, 0x1F9DD, 0x1F3C2, 0x1F3C4, 0x1F3C7,
        0x1F3CA, 0x1F3CB, 0x1F6B5, 0x1F938, 0x1F93D, 0x1F93E,
    ]

    private static let fe0fDefaultBases: Set<UInt32> = [
        0x261D, 0x270C, 0x270D, 0x1F575, 0x1F590, 0x1F3CB,
    ]

    /// Returns `true` if `emoji` supports Fitzpatrick skin-tone variants.
    public static func supportsSkinTone(_ emoji: String) -> Bool {
        !skinToneVariants(for: emoji).isEmpty
    }

    /// Returns `[default, light, mediumLight, medium, mediumDark, dark]` Fitzpatrick
    /// skin-tone variants (`U+1F3FB`..`U+1F3FF`) for eligible hand and person emojis,
    /// or an empty array if `emoji` does not support skin-tone modifiers.
    ///
    /// Handles trailing `U+FE0F` variation selectors (stripping `U+FE0F` before the
    /// modifier per UTS #51) and multi-scalar ZWJ sequences (inserting the modifier
    /// immediately before `U+200D` while preserving the rest of the sequence).
    public static func skinToneVariants(for emoji: String) -> [String] {
        let scalars = Array(emoji.unicodeScalars)
        guard let first = scalars.first, skinToneBases.contains(first.value) else {
            return []
        }

        let basePart = String(first)
        var index = 1
        var hadSkinTone = false
        while index < scalars.count {
            let value = scalars[index].value
            if value == variationSelector16 {
                index += 1
            } else if value >= fitzpatrickFirst && value <= fitzpatrickLast {
                hadSkinTone = true
                index += 1
            } else {
                break
            }
        }

        let restScalars = scalars[index...]
        if let firstRest = restScalars.first, firstRest.value != zwj {
            return []
        }
        let rest = String(String.UnicodeScalarView(restScalars))

        let defaultBase: String
        if !hadSkinTone {
            defaultBase = emoji
        } else {
            let vs = fe0fDefaultBases.contains(first.value) ? "\u{FE0F}" : ""
            defaultBase = basePart + vs + rest
        }

        var variants: [String] = []
        variants.reserveCapacity(1 + skinToneModifiers.count)
        variants.append(defaultBase)
        for modifier in skinToneModifiers {
            variants.append(basePart + modifier + rest)
        }
        return variants
    }
}
