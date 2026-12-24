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
        EmojiEntry(id: "smileys-0", emoji: "😀", accessibilityLabel: "grinning smile face"),
        EmojiEntry(id: "smileys-1", emoji: "😃", accessibilityLabel: "smile happy face"),
        EmojiEntry(id: "smileys-2", emoji: "😄", accessibilityLabel: "smile eyes happy"),
        EmojiEntry(id: "smileys-3", emoji: "😁", accessibilityLabel: "grin beaming"),
        EmojiEntry(id: "smileys-4", emoji: "😆", accessibilityLabel: "laugh squint laughing"),
        EmojiEntry(id: "smileys-5", emoji: "😅", accessibilityLabel: "sweat smile relief"),
        EmojiEntry(id: "smileys-6", emoji: "🤣", accessibilityLabel: "joy tears laughing"),
        EmojiEntry(id: "smileys-7", emoji: "😂", accessibilityLabel: "joy laugh crying"),
        EmojiEntry(id: "smileys-8", emoji: "🙂", accessibilityLabel: "slight smile fine"),
        EmojiEntry(id: "smileys-9", emoji: "🙃", accessibilityLabel: "upside down silly"),
        EmojiEntry(id: "smileys-10", emoji: "😉", accessibilityLabel: "wink"),
        EmojiEntry(id: "smileys-11", emoji: "😊", accessibilityLabel: "blush smile love"),
        EmojiEntry(id: "smileys-12", emoji: "😇", accessibilityLabel: "halo angel"),
        EmojiEntry(id: "smileys-13", emoji: "🥰", accessibilityLabel: "smiling hearts love"),
        EmojiEntry(id: "smileys-14", emoji: "😍", accessibilityLabel: "heart eyes love"),
        EmojiEntry(id: "smileys-15", emoji: "🥳", accessibilityLabel: "star struck wow"),
        EmojiEntry(id: "smileys-16", emoji: "😋", accessibilityLabel: "yum tasty delicious"),
        EmojiEntry(id: "smileys-17", emoji: "😜", accessibilityLabel: "zany tongue silly"),
        EmojiEntry(id: "smileys-18", emoji: "😝", accessibilityLabel: "tongue squint playful"),
        EmojiEntry(id: "smileys-19", emoji: "🤪", accessibilityLabel: "squint tongue silly"),
        EmojiEntry(id: "smileys-20", emoji: "💰", accessibilityLabel: "money bag rich"),
        EmojiEntry(id: "smileys-21", emoji: "🤑", accessibilityLabel: "money mouth"),
        EmojiEntry(id: "smileys-22", emoji: "🤭", accessibilityLabel: "hand over mouth"),
        EmojiEntry(id: "smileys-23", emoji: "🤫", accessibilityLabel: "hugging hug warm"),
        EmojiEntry(id: "smileys-24", emoji: "🤗", accessibilityLabel: "thinking soch hmm"),
        EmojiEntry(id: "smileys-25", emoji: "🤔", accessibilityLabel: "thinking hmm soch"),
        EmojiEntry(id: "smileys-26", emoji: "😐", accessibilityLabel: "neutral meh"),
        EmojiEntry(id: "smileys-27", emoji: "😑", accessibilityLabel: "expressionless flat"),
        EmojiEntry(id: "smileys-28", emoji: "😶", accessibilityLabel: "no mouth silent"),
        EmojiEntry(id: "smileys-29", emoji: "🙄", accessibilityLabel: "smirk"),
        EmojiEntry(id: "smileys-30", emoji: "😏", accessibilityLabel: "unamused meh"),
        EmojiEntry(id: "smileys-31", emoji: "😒", accessibilityLabel: "rolling eyes"),
        EmojiEntry(id: "smileys-32", emoji: "😓", accessibilityLabel: "grimace awkward"),
        EmojiEntry(id: "smileys-33", emoji: "🤥", accessibilityLabel: "lying pinocchio"),
        EmojiEntry(id: "smileys-34", emoji: "🤤", accessibilityLabel: "relieved peaceful"),
        EmojiEntry(id: "smileys-35", emoji: "😬", accessibilityLabel: "sleeping sleep"),
        EmojiEntry(id: "smileys-36", emoji: "😴", accessibilityLabel: "sleeping zzz"),
        EmojiEntry(id: "smileys-37", emoji: "😷", accessibilityLabel: "mask sick"),
        EmojiEntry(id: "smileys-38", emoji: "🤒", accessibilityLabel: "thermometer sick jworo"),
        EmojiEntry(id: "smileys-39", emoji: "🤕", accessibilityLabel: "head bandage hurt"),
        EmojiEntry(id: "smileys-40", emoji: "🤢", accessibilityLabel: "nauseated sick"),
        EmojiEntry(id: "smileys-41", emoji: "🤧", accessibilityLabel: "sneezing"),
        EmojiEntry(id: "smileys-42", emoji: "😵", accessibilityLabel: "dizzy tired"),
        EmojiEntry(id: "smileys-43", emoji: "🥴", accessibilityLabel: "woozy drunk"),
        EmojiEntry(id: "smileys-44", emoji: "😰", accessibilityLabel: "worried"),
        EmojiEntry(id: "smileys-45", emoji: "😥", accessibilityLabel: "sad relieved"),
        EmojiEntry(id: "smileys-46", emoji: "😢", accessibilityLabel: "cry sad"),
        EmojiEntry(id: "smileys-47", emoji: "😭", accessibilityLabel: "loudly crying sad"),
        EmojiEntry(id: "smileys-48", emoji: "😱", accessibilityLabel: "screaming fear"),
        EmojiEntry(id: "smileys-49", emoji: "😨", accessibilityLabel: "fearful"),
        EmojiEntry(id: "smileys-50", emoji: "😦", accessibilityLabel: "frowning sad"),
        EmojiEntry(id: "smileys-51", emoji: "😧", accessibilityLabel: "anguished"),
        EmojiEntry(id: "smileys-52", emoji: "😩", accessibilityLabel: "open mouth wow"),
        EmojiEntry(id: "smileys-53", emoji: "😮", accessibilityLabel: "hushed surprise"),
        EmojiEntry(id: "smileys-54", emoji: "😤", accessibilityLabel: "angry anger"),
        EmojiEntry(id: "smileys-55", emoji: "😠", accessibilityLabel: "angry rage"),
        EmojiEntry(id: "smileys-56", emoji: "😡", accessibilityLabel: "pouting mad"),
        EmojiEntry(id: "smileys-57", emoji: "🤬", accessibilityLabel: "cursing swearing"),
        EmojiEntry(id: "smileys-58", emoji: "😈", accessibilityLabel: "devil"),
        EmojiEntry(id: "smileys-59", emoji: "👿", accessibilityLabel: "imp goblin"),
        EmojiEntry(id: "smileys-60", emoji: "👻", accessibilityLabel: "ghost bhut"),
        EmojiEntry(id: "smileys-61", emoji: "👽", accessibilityLabel: "alien"),
        EmojiEntry(id: "smileys-62", emoji: "🤖", accessibilityLabel: "robot"),
        EmojiEntry(id: "smileys-63", emoji: "💩", accessibilityLabel: "poop"),
        EmojiEntry(id: "smileys-64", emoji: "😺", accessibilityLabel: "cat smile"),
        EmojiEntry(id: "smileys-65", emoji: "😸", accessibilityLabel: "cat grin"),
        EmojiEntry(id: "smileys-66", emoji: "😹", accessibilityLabel: "cat joy"),
        EmojiEntry(id: "smileys-67", emoji: "😻", accessibilityLabel: "heart cat love"),
        EmojiEntry(id: "smileys-68", emoji: "😼", accessibilityLabel: "cat smirk"),
        EmojiEntry(id: "smileys-69", emoji: "🙀", accessibilityLabel: "cat wow"),
        EmojiEntry(id: "smileys-70", emoji: "😿", accessibilityLabel: "cat cry"),
        EmojiEntry(id: "smileys-71", emoji: "😾", accessibilityLabel: "cat scream"),
        EmojiEntry(id: "smileys-72", emoji: "😳", accessibilityLabel: "flushed shy"),
        EmojiEntry(id: "smileys-73", emoji: "😲", accessibilityLabel: "dizzy star"),
        EmojiEntry(id: "smileys-74", emoji: "😌", accessibilityLabel: "relaxed relief"),
        EmojiEntry(id: "smileys-75", emoji: "😎", accessibilityLabel: "cool sunglasses"),
        EmojiEntry(id: "smileys-76", emoji: "🤓", accessibilityLabel: "nerd"),
        EmojiEntry(id: "smileys-77", emoji: "🥸", accessibilityLabel: "monocle"),
        EmojiEntry(id: "smileys-78", emoji: "🥹", accessibilityLabel: "exploding head mind"),
        EmojiEntry(id: "smileys-79", emoji: "🤯", accessibilityLabel: "cowboy"),
        EmojiEntry(id: "smileys-80", emoji: "🥵", accessibilityLabel: "partying party"),
        EmojiEntry(id: "smileys-81", emoji: "🥶", accessibilityLabel: "hot melting"),
        EmojiEntry(id: "smileys-82", emoji: "😕", accessibilityLabel: "confused"),
        EmojiEntry(id: "smileys-83", emoji: "😖", accessibilityLabel: "worried sad"),
        EmojiEntry(id: "smileys-84", emoji: "😟", accessibilityLabel: "worried sad"),
        EmojiEntry(id: "smileys-85", emoji: "😣", accessibilityLabel: "persevere tired"),
        EmojiEntry(id: "smileys-86", emoji: "😗", accessibilityLabel: "kissing"),
        EmojiEntry(id: "smileys-87", emoji: "😙", accessibilityLabel: "kissing smiling"),
        EmojiEntry(id: "smileys-88", emoji: "😚", accessibilityLabel: "kiss"),
        EmojiEntry(id: "smileys-89", emoji: "😘", accessibilityLabel: "kissing closed eyes"),
        EmojiEntry(id: "smileys-90", emoji: "🥲", accessibilityLabel: "star eyes"),
        EmojiEntry(id: "smileys-91", emoji: "😞", accessibilityLabel: "disappointed sad"),
        EmojiEntry(id: "smileys-92", emoji: "🙁", accessibilityLabel: "upset sad"),
        EmojiEntry(id: "smileys-93", emoji: "😫", accessibilityLabel: "tired exhausted"),
        EmojiEntry(id: "smileys-94", emoji: "🥱", accessibilityLabel: "yawn sleepy"),
        EmojiEntry(id: "smileys-95", emoji: "😔", accessibilityLabel: "pensive soch"),
        EmojiEntry(id: "smileys-96", emoji: "😛", accessibilityLabel: "tongue out"),
    ]

    public static let people: [EmojiEntry] = [
        EmojiEntry(id: "people-0", emoji: "👋", accessibilityLabel: "wave hello hi"),
        EmojiEntry(id: "people-1", emoji: "🤚", accessibilityLabel: "raised back hand"),
        EmojiEntry(id: "people-2", emoji: "🖐️", accessibilityLabel: "raised hand palm"),
        EmojiEntry(id: "people-3", emoji: "✋", accessibilityLabel: "raised hand high"),
        EmojiEntry(id: "people-4", emoji: "👌", accessibilityLabel: "ok perfect"),
        EmojiEntry(id: "people-5", emoji: "🤌", accessibilityLabel: "pinched fingers"),
        EmojiEntry(id: "people-6", emoji: "✌️", accessibilityLabel: "victory"),
        EmojiEntry(id: "people-7", emoji: "🤞", accessibilityLabel: "crossed fingers luck"),
        EmojiEntry(id: "people-8", emoji: "🤟", accessibilityLabel: "love you sign"),
        EmojiEntry(id: "people-9", emoji: "🤘", accessibilityLabel: "metal rock"),
        EmojiEntry(id: "people-10", emoji: "👍", accessibilityLabel: "thumbs up like"),
        EmojiEntry(id: "people-11", emoji: "👎", accessibilityLabel: "thumbs down dislike"),
        EmojiEntry(id: "people-12", emoji: "✊", accessibilityLabel: "fist"),
        EmojiEntry(id: "people-13", emoji: "👊", accessibilityLabel: "fist bump punch"),
        EmojiEntry(id: "people-14", emoji: "🤛", accessibilityLabel: "left fist"),
        EmojiEntry(id: "people-15", emoji: "👏", accessibilityLabel: "clap applause"),
        EmojiEntry(id: "people-16", emoji: "🙌", accessibilityLabel: "raised hands hooray"),
        EmojiEntry(id: "people-17", emoji: "👐", accessibilityLabel: "open hands"),
        EmojiEntry(id: "people-18", emoji: "🤲", accessibilityLabel: "palms up"),
        EmojiEntry(id: "people-19", emoji: "🤝", accessibilityLabel: "handshake meet"),
        EmojiEntry(id: "people-20", emoji: "🙏", accessibilityLabel: "folded hands pranam"),
        EmojiEntry(id: "people-21", emoji: "💅", accessibilityLabel: "nail polish"),
        EmojiEntry(id: "people-22", emoji: "🤳", accessibilityLabel: "flex muscle strong"),
        EmojiEntry(id: "people-23", emoji: "👆", accessibilityLabel: "point up"),
        EmojiEntry(id: "people-24", emoji: "👇", accessibilityLabel: "point down"),
        EmojiEntry(id: "people-25", emoji: "👈", accessibilityLabel: "point left"),
        EmojiEntry(id: "people-26", emoji: "👉", accessibilityLabel: "point right"),
        EmojiEntry(id: "people-27", emoji: "🤜", accessibilityLabel: "rock paper scissors"),
        EmojiEntry(id: "people-28", emoji: "👤", accessibilityLabel: "person"),
        EmojiEntry(id: "people-29", emoji: "👥", accessibilityLabel: "people group"),
        EmojiEntry(id: "people-30", emoji: "🧑", accessibilityLabel: "person adult"),
        EmojiEntry(id: "people-31", emoji: "👶", accessibilityLabel: "baby"),
        EmojiEntry(id: "people-32", emoji: "👧", accessibilityLabel: "girl"),
        EmojiEntry(id: "people-33", emoji: "👦", accessibilityLabel: "boy"),
        EmojiEntry(id: "people-34", emoji: "👩", accessibilityLabel: "woman"),
        EmojiEntry(id: "people-35", emoji: "👨", accessibilityLabel: "man"),
        EmojiEntry(id: "people-36", emoji: "👴", accessibilityLabel: "older woman"),
        EmojiEntry(id: "people-37", emoji: "👵", accessibilityLabel: "older man"),
        EmojiEntry(id: "people-38", emoji: "🙍", accessibilityLabel: "person gesturing no"),
        EmojiEntry(id: "people-39", emoji: "🙎", accessibilityLabel: "person gesturing ok"),
        EmojiEntry(id: "people-40", emoji: "🙅", accessibilityLabel: "person facepalm"),
        EmojiEntry(id: "people-41", emoji: "🙆", accessibilityLabel: "person shrugging"),
        EmojiEntry(id: "people-42", emoji: "👷", accessibilityLabel: "office worker"),
        EmojiEntry(id: "people-43", emoji: "👩‍⚕️", accessibilityLabel: "doctor"),
        EmojiEntry(id: "people-44", emoji: "👨‍⚕️", accessibilityLabel: "doctor"),
        EmojiEntry(id: "people-45", emoji: "👩‍🏫", accessibilityLabel: "teacher"),
        EmojiEntry(id: "people-46", emoji: "👨‍🏫", accessibilityLabel: "teacher"),
        EmojiEntry(id: "people-47", emoji: "👩‍🎓", accessibilityLabel: "student"),
        EmojiEntry(id: "people-48", emoji: "👨‍🎓", accessibilityLabel: "student"),
        EmojiEntry(id: "people-49", emoji: "👩‍🍳", accessibilityLabel: "cook"),
        EmojiEntry(id: "people-50", emoji: "👨‍🍳", accessibilityLabel: "cook"),
        EmojiEntry(id: "people-51", emoji: "👩‍💻", accessibilityLabel: "developer programmer code"),
        EmojiEntry(id: "people-52", emoji: "👨‍💻", accessibilityLabel: "developer programmer code"),
        EmojiEntry(id: "people-53", emoji: "🕵️", accessibilityLabel: "detective police"),
        EmojiEntry(id: "people-54", emoji: "👮", accessibilityLabel: "police officer"),
        EmojiEntry(id: "people-55", emoji: "💂", accessibilityLabel: "guard"),
        EmojiEntry(id: "people-56", emoji: "👷‍♂️", accessibilityLabel: "construction worker"),
        EmojiEntry(id: "people-57", emoji: "🧑‍🌾", accessibilityLabel: "farmer"),
        EmojiEntry(id: "people-58", emoji: "👸", accessibilityLabel: "princess"),
        EmojiEntry(id: "people-59", emoji: "🤴", accessibilityLabel: "superhero"),
        EmojiEntry(id: "people-60", emoji: "🧙", accessibilityLabel: "mage wizard"),
        EmojiEntry(id: "people-61", emoji: "🧝", accessibilityLabel: "elf"),
        EmojiEntry(id: "people-62", emoji: "👻", accessibilityLabel: "ghost"),
        EmojiEntry(id: "people-63", emoji: "💀", accessibilityLabel: "skull death"),
        EmojiEntry(id: "people-64", emoji: "🧛", accessibilityLabel: "zombie"),
        EmojiEntry(id: "people-65", emoji: "💃", accessibilityLabel: "dancer dance"),
        EmojiEntry(id: "people-66", emoji: "🕺", accessibilityLabel: "dancer man"),
        EmojiEntry(id: "people-67", emoji: "👯", accessibilityLabel: "people with bunny"),
        EmojiEntry(id: "people-68", emoji: "💑", accessibilityLabel: "couple love"),
        EmojiEntry(id: "people-69", emoji: "💏", accessibilityLabel: "couple kiss"),
        EmojiEntry(id: "people-70", emoji: "👪", accessibilityLabel: "family"),
    ]

    public static let animals: [EmojiEntry] = [
        EmojiEntry(id: "animals-0", emoji: "🐶", accessibilityLabel: "dog"),
        EmojiEntry(id: "animals-1", emoji: "🐱", accessibilityLabel: "cat"),
        EmojiEntry(id: "animals-2", emoji: "🐭", accessibilityLabel: "mouse"),
        EmojiEntry(id: "animals-3", emoji: "🐹", accessibilityLabel: "hamster"),
        EmojiEntry(id: "animals-4", emoji: "🐰", accessibilityLabel: "rabbit"),
        EmojiEntry(id: "animals-5", emoji: "🦊", accessibilityLabel: "fox"),
        EmojiEntry(id: "animals-6", emoji: "🐻", accessibilityLabel: "bear"),
        EmojiEntry(id: "animals-7", emoji: "🐼", accessibilityLabel: "panda"),
        EmojiEntry(id: "animals-8", emoji: "🐨", accessibilityLabel: "koala"),
        EmojiEntry(id: "animals-9", emoji: "🐯", accessibilityLabel: "tiger"),
        EmojiEntry(id: "animals-10", emoji: "🦁", accessibilityLabel: "lion"),
        EmojiEntry(id: "animals-11", emoji: "🐮", accessibilityLabel: "cow"),
        EmojiEntry(id: "animals-12", emoji: "🐷", accessibilityLabel: "pig"),
        EmojiEntry(id: "animals-13", emoji: "🐾", accessibilityLabel: "boar"),
        EmojiEntry(id: "animals-14", emoji: "🐸", accessibilityLabel: "frog"),
        EmojiEntry(id: "animals-15", emoji: "🐵", accessibilityLabel: "monkey"),
        EmojiEntry(id: "animals-16", emoji: "🙈", accessibilityLabel: "monkey see no"),
        EmojiEntry(id: "animals-17", emoji: "🐒", accessibilityLabel: "sheep"),
        EmojiEntry(id: "animals-18", emoji: "🐐", accessibilityLabel: "goat"),
        EmojiEntry(id: "animals-19", emoji: "🐪", accessibilityLabel: "horse"),
        EmojiEntry(id: "animals-20", emoji: "🦄", accessibilityLabel: "unicorn"),
        EmojiEntry(id: "animals-21", emoji: "🐝", accessibilityLabel: "bee"),
        EmojiEntry(id: "animals-22", emoji: "🦋", accessibilityLabel: "butterfly"),
        EmojiEntry(id: "animals-23", emoji: "🐛", accessibilityLabel: "bug"),
        EmojiEntry(id: "animals-24", emoji: "🐜", accessibilityLabel: "ant"),
        EmojiEntry(id: "animals-25", emoji: "🕷️", accessibilityLabel: "spider"),
        EmojiEntry(id: "animals-26", emoji: "🐢", accessibilityLabel: "turtle"),
        EmojiEntry(id: "animals-27", emoji: "🐍", accessibilityLabel: "snake"),
        EmojiEntry(id: "animals-28", emoji: "🦎", accessibilityLabel: "lizard"),
        EmojiEntry(id: "animals-29", emoji: "🐊", accessibilityLabel: "crocodile"),
        EmojiEntry(id: "animals-30", emoji: "🐬", accessibilityLabel: "dolphin"),
        EmojiEntry(id: "animals-31", emoji: "🐳", accessibilityLabel: "whale"),
        EmojiEntry(id: "animals-32", emoji: "🐟", accessibilityLabel: "fish"),
        EmojiEntry(id: "animals-33", emoji: "🐠", accessibilityLabel: "tropical fish"),
        EmojiEntry(id: "animals-34", emoji: "🐙", accessibilityLabel: "octopus"),
        EmojiEntry(id: "animals-35", emoji: "🐚", accessibilityLabel: "shell"),
        EmojiEntry(id: "animals-36", emoji: "🦀", accessibilityLabel: "crab"),
        EmojiEntry(id: "animals-37", emoji: "🐞", accessibilityLabel: "bee bug"),
        EmojiEntry(id: "animals-38", emoji: "🐓", accessibilityLabel: "bird"),
        EmojiEntry(id: "animals-39", emoji: "🐤", accessibilityLabel: "baby chick"),
        EmojiEntry(id: "animals-40", emoji: "🐥", accessibilityLabel: "hatching chick"),
        EmojiEntry(id: "animals-41", emoji: "🐦", accessibilityLabel: "chicken"),
        EmojiEntry(id: "animals-42", emoji: "🐧", accessibilityLabel: "penguin"),
        EmojiEntry(id: "animals-43", emoji: "🕊️", accessibilityLabel: "dove peace"),
        EmojiEntry(id: "animals-44", emoji: "🦅", accessibilityLabel: "eagle"),
        EmojiEntry(id: "animals-45", emoji: "🦆", accessibilityLabel: "duck"),
        EmojiEntry(id: "animals-46", emoji: "🦉", accessibilityLabel: "owl"),
        EmojiEntry(id: "animals-47", emoji: "🦜", accessibilityLabel: "parrot"),
        EmojiEntry(id: "animals-48", emoji: "🦚", accessibilityLabel: "swan"),
        EmojiEntry(id: "animals-49", emoji: "🐘", accessibilityLabel: "elephant"),
        EmojiEntry(id: "animals-50", emoji: "🦏", accessibilityLabel: "rhino"),
        EmojiEntry(id: "animals-51", emoji: "🐫", accessibilityLabel: "buffalo"),
        EmojiEntry(id: "animals-52", emoji: "🐃", accessibilityLabel: "ox"),
        EmojiEntry(id: "animals-53", emoji: "🐎", accessibilityLabel: "horse race"),
        EmojiEntry(id: "animals-54", emoji: "🦓", accessibilityLabel: "deer"),
        EmojiEntry(id: "animals-55", emoji: "🦌", accessibilityLabel: "leopard"),
        EmojiEntry(id: "animals-56", emoji: "🐺", accessibilityLabel: "wolf"),
        EmojiEntry(id: "animals-57", emoji: "🐿️", accessibilityLabel: "raccoon"),
        EmojiEntry(id: "animals-58", emoji: "🦥", accessibilityLabel: "otter"),
        EmojiEntry(id: "animals-59", emoji: "🐈", accessibilityLabel: "cat face"),
        EmojiEntry(id: "animals-60", emoji: "🐕", accessibilityLabel: "dog face"),
        EmojiEntry(id: "animals-61", emoji: "🐩", accessibilityLabel: "tiger face"),
        EmojiEntry(id: "animals-62", emoji: "🦈", accessibilityLabel: "swan bird"),
    ]

    public static let food: [EmojiEntry] = [
        EmojiEntry(id: "food-0", emoji: "🍏", accessibilityLabel: "apple"),
        EmojiEntry(id: "food-1", emoji: "🍎", accessibilityLabel: "orange"),
        EmojiEntry(id: "food-2", emoji: "🍐", accessibilityLabel: "pear"),
        EmojiEntry(id: "food-3", emoji: "🍑", accessibilityLabel: "peach"),
        EmojiEntry(id: "food-4", emoji: "🍉", accessibilityLabel: "grapes"),
        EmojiEntry(id: "food-5", emoji: "🍓", accessibilityLabel: "strawberry"),
        EmojiEntry(id: "food-6", emoji: "🍈", accessibilityLabel: "melon"),
        EmojiEntry(id: "food-7", emoji: "🍌", accessibilityLabel: "banana"),
        EmojiEntry(id: "food-8", emoji: "🍊", accessibilityLabel: "tangerine"),
        EmojiEntry(id: "food-9", emoji: "🍇", accessibilityLabel: "lemon"),
        EmojiEntry(id: "food-10", emoji: "🍒", accessibilityLabel: "cherry"),
        EmojiEntry(id: "food-11", emoji: "🥥", accessibilityLabel: "mango"),
        EmojiEntry(id: "food-12", emoji: "🍍", accessibilityLabel: "pineapple"),
        EmojiEntry(id: "food-13", emoji: "🥑", accessibilityLabel: "avocado"),
        EmojiEntry(id: "food-14", emoji: "🍅", accessibilityLabel: "tomato"),
        EmojiEntry(id: "food-15", emoji: "🍆", accessibilityLabel: "eggplant"),
        EmojiEntry(id: "food-16", emoji: "🥕", accessibilityLabel: "potato"),
        EmojiEntry(id: "food-17", emoji: "🧅", accessibilityLabel: "onion"),
        EmojiEntry(id: "food-18", emoji: "🧄", accessibilityLabel: "cucumber"),
        EmojiEntry(id: "food-19", emoji: "🥦", accessibilityLabel: "broccoli"),
        EmojiEntry(id: "food-20", emoji: "🥬", accessibilityLabel: "leafy green"),
        EmojiEntry(id: "food-21", emoji: "🌽", accessibilityLabel: "rice"),
        EmojiEntry(id: "food-22", emoji: "🍚", accessibilityLabel: "cooked rice"),
        EmojiEntry(id: "food-23", emoji: "🍛", accessibilityLabel: "curry"),
        EmojiEntry(id: "food-24", emoji: "🍜", accessibilityLabel: "steaming bowl"),
        EmojiEntry(id: "food-25", emoji: "🌵", accessibilityLabel: "ramen noodle"),
        EmojiEntry(id: "food-26", emoji: "🍝", accessibilityLabel: "spaghetti"),
        EmojiEntry(id: "food-27", emoji: "🍣", accessibilityLabel: "roasted sweet potato"),
        EmojiEntry(id: "food-28", emoji: "🍤", accessibilityLabel: "oden momo"),
        EmojiEntry(id: "food-29", emoji: "🍼", accessibilityLabel: "bread"),
        EmojiEntry(id: "food-30", emoji: "🥐", accessibilityLabel: "baguette bread"),
        EmojiEntry(id: "food-31", emoji: "🥖", accessibilityLabel: "croissant"),
        EmojiEntry(id: "food-32", emoji: "🥨", accessibilityLabel: "flatbread roti"),
        EmojiEntry(id: "food-33", emoji: "🧀", accessibilityLabel: "cheese"),
        EmojiEntry(id: "food-34", emoji: "🥩", accessibilityLabel: "bacon"),
        EmojiEntry(id: "food-35", emoji: "🍖", accessibilityLabel: "meat"),
        EmojiEntry(id: "food-36", emoji: "🍗", accessibilityLabel: "poultry"),
        EmojiEntry(id: "food-37", emoji: "🍞", accessibilityLabel: "hamburger"),
        EmojiEntry(id: "food-38", emoji: "🍟", accessibilityLabel: "fries"),
        EmojiEntry(id: "food-39", emoji: "🍔", accessibilityLabel: "burger"),
        EmojiEntry(id: "food-40", emoji: "🍕", accessibilityLabel: "pizza"),
        EmojiEntry(id: "food-41", emoji: "🌭", accessibilityLabel: "hot dog"),
        EmojiEntry(id: "food-42", emoji: "🥪", accessibilityLabel: "sandwich"),
        EmojiEntry(id: "food-43", emoji: "🥫", accessibilityLabel: "taco"),
        EmojiEntry(id: "food-44", emoji: "🌮", accessibilityLabel: "burrito"),
        EmojiEntry(id: "food-45", emoji: "🍩", accessibilityLabel: "dumpling"),
        EmojiEntry(id: "food-46", emoji: "🍪", accessibilityLabel: "doughnut"),
        EmojiEntry(id: "food-47", emoji: "🍫", accessibilityLabel: "cookie"),
        EmojiEntry(id: "food-48", emoji: "🍰", accessibilityLabel: "cake"),
        EmojiEntry(id: "food-49", emoji: "🧁", accessibilityLabel: "cupcake"),
        EmojiEntry(id: "food-50", emoji: "🍭", accessibilityLabel: "candy"),
        EmojiEntry(id: "food-51", emoji: "🍬", accessibilityLabel: "ice cream"),
        EmojiEntry(id: "food-52", emoji: "🍦", accessibilityLabel: "shaved ice"),
        EmojiEntry(id: "food-53", emoji: "🍮", accessibilityLabel: "custard"),
        EmojiEntry(id: "food-54", emoji: "🍯", accessibilityLabel: "honey"),
        EmojiEntry(id: "food-55", emoji: "☕", accessibilityLabel: "coffee tea hot"),
        EmojiEntry(id: "food-56", emoji: "🍵", accessibilityLabel: "tea"),
        EmojiEntry(id: "food-57", emoji: "🧃", accessibilityLabel: "teapot"),
        EmojiEntry(id: "food-58", emoji: "🥛", accessibilityLabel: "milk"),
        EmojiEntry(id: "food-59", emoji: "🥚", accessibilityLabel: "egg"),
        EmojiEntry(id: "food-60", emoji: "🧈", accessibilityLabel: "salt"),
        EmojiEntry(id: "food-61", emoji: "🍺", accessibilityLabel: "beer"),
        EmojiEntry(id: "food-62", emoji: "🥂", accessibilityLabel: "water"),
        EmojiEntry(id: "food-63", emoji: "🥤", accessibilityLabel: "cup straw juice"),
        EmojiEntry(id: "food-64", emoji: "🥃", accessibilityLabel: "bubble tea"),
    ]

    public static let travel: [EmojiEntry] = [
        EmojiEntry(id: "travel-0", emoji: "🚗", accessibilityLabel: "car"),
        EmojiEntry(id: "travel-1", emoji: "🚕", accessibilityLabel: "taxi"),
        EmojiEntry(id: "travel-2", emoji: "🚙", accessibilityLabel: "bus"),
        EmojiEntry(id: "travel-3", emoji: "🚌", accessibilityLabel: "bus"),
        EmojiEntry(id: "travel-4", emoji: "🚎", accessibilityLabel: "minibus"),
        EmojiEntry(id: "travel-5", emoji: "🚓", accessibilityLabel: "ambulance"),
        EmojiEntry(id: "travel-6", emoji: "🚒", accessibilityLabel: "fire engine"),
        EmojiEntry(id: "travel-7", emoji: "🚑", accessibilityLabel: "police car"),
        EmojiEntry(id: "travel-8", emoji: "🚚", accessibilityLabel: "truck"),
        EmojiEntry(id: "travel-9", emoji: "🚛", accessibilityLabel: "truck"),
        EmojiEntry(id: "travel-10", emoji: "🚜", accessibilityLabel: "tractor"),
        EmojiEntry(id: "travel-11", emoji: "🏍️", accessibilityLabel: "motorcycle"),
        EmojiEntry(id: "travel-12", emoji: "🚲", accessibilityLabel: "bicycle"),
        EmojiEntry(id: "travel-13", emoji: "🛴", accessibilityLabel: "scooter"),
        EmojiEntry(id: "travel-14", emoji: "🚴", accessibilityLabel: "person walking"),
        EmojiEntry(id: "travel-15", emoji: "🏃", accessibilityLabel: "person running"),
        EmojiEntry(id: "travel-16", emoji: "🚂", accessibilityLabel: "train"),
        EmojiEntry(id: "travel-17", emoji: "🚅", accessibilityLabel: "bullet train"),
        EmojiEntry(id: "travel-18", emoji: "🚇", accessibilityLabel: "metro"),
        EmojiEntry(id: "travel-19", emoji: "🚉", accessibilityLabel: "station"),
        EmojiEntry(id: "travel-20", emoji: "🚋", accessibilityLabel: "tram"),
        EmojiEntry(id: "travel-21", emoji: "✈️", accessibilityLabel: "airplane"),
        EmojiEntry(id: "travel-22", emoji: "🛩️", accessibilityLabel: "airplane departure"),
        EmojiEntry(id: "travel-23", emoji: "🚁", accessibilityLabel: "small airplane"),
        EmojiEntry(id: "travel-24", emoji: "🚀", accessibilityLabel: "rocket"),
        EmojiEntry(id: "travel-25", emoji: "🛸", accessibilityLabel: "flying saucer"),
        EmojiEntry(id: "travel-26", emoji: "🚢", accessibilityLabel: "ship"),
        EmojiEntry(id: "travel-27", emoji: "⛵", accessibilityLabel: "sailboat"),
        EmojiEntry(id: "travel-28", emoji: "🛶", accessibilityLabel: "canoe"),
        EmojiEntry(id: "travel-29", emoji: "🛵", accessibilityLabel: "canoe"),
        EmojiEntry(id: "travel-30", emoji: "🏍", accessibilityLabel: "motorcycle"),
        EmojiEntry(id: "travel-31", emoji: "🚡", accessibilityLabel: "helicopter"),
        EmojiEntry(id: "travel-32", emoji: "🚠", accessibilityLabel: "cable car"),
        EmojiEntry(id: "travel-33", emoji: "🚞", accessibilityLabel: "trolleybus"),
        EmojiEntry(id: "travel-34", emoji: "⛽", accessibilityLabel: "fuel pump"),
        EmojiEntry(id: "travel-35", emoji: "🚦", accessibilityLabel: "traffic light"),
        EmojiEntry(id: "travel-36", emoji: "🚧", accessibilityLabel: "construction"),
        EmojiEntry(id: "travel-37", emoji: "🗿", accessibilityLabel: "world map"),
        EmojiEntry(id: "travel-38", emoji: "🗺️", accessibilityLabel: "map"),
        EmojiEntry(id: "travel-39", emoji: "📌", accessibilityLabel: "pin location"),
        EmojiEntry(id: "travel-40", emoji: "🏔️", accessibilityLabel: "snow mountain"),
        EmojiEntry(id: "travel-41", emoji: "⛰️", accessibilityLabel: "mountain"),
        EmojiEntry(id: "travel-42", emoji: "🏕️", accessibilityLabel: "camping"),
        EmojiEntry(id: "travel-43", emoji: "🏖️", accessibilityLabel: "beach"),
        EmojiEntry(id: "travel-44", emoji: "🏝️", accessibilityLabel: "desert"),
        EmojiEntry(id: "travel-45", emoji: "🏞️", accessibilityLabel: "island"),
        EmojiEntry(id: "travel-46", emoji: "🏗️", accessibilityLabel: "national park"),
        EmojiEntry(id: "travel-47", emoji: "🏠", accessibilityLabel: "house"),
        EmojiEntry(id: "travel-48", emoji: "🏡", accessibilityLabel: "house with garden"),
        EmojiEntry(id: "travel-49", emoji: "🏢", accessibilityLabel: "office building"),
        EmojiEntry(id: "travel-50", emoji: "🏥", accessibilityLabel: "hospital"),
        EmojiEntry(id: "travel-51", emoji: "🏫", accessibilityLabel: "school"),
        EmojiEntry(id: "travel-52", emoji: "🏨", accessibilityLabel: "hotel"),
        EmojiEntry(id: "travel-53", emoji: "🏯", accessibilityLabel: "castle"),
        EmojiEntry(id: "travel-54", emoji: "💒", accessibilityLabel: "temple"),
        EmojiEntry(id: "travel-55", emoji: "🕌", accessibilityLabel: "place of worship"),
        EmojiEntry(id: "travel-56", emoji: "🗼", accessibilityLabel: "shrine"),
        EmojiEntry(id: "travel-57", emoji: "⛩️", accessibilityLabel: "shinto shrine"),
        EmojiEntry(id: "travel-58", emoji: "🌉", accessibilityLabel: "mount fuji"),
        EmojiEntry(id: "travel-59", emoji: "🗽", accessibilityLabel: "tokyo tower"),
        EmojiEntry(id: "travel-60", emoji: "🌋", accessibilityLabel: "fountain"),
        EmojiEntry(id: "travel-61", emoji: "🌌", accessibilityLabel: "moon"),
        EmojiEntry(id: "travel-62", emoji: "🌞", accessibilityLabel: "sun"),
        EmojiEntry(id: "travel-63", emoji: "⭐", accessibilityLabel: "star"),
        EmojiEntry(id: "travel-64", emoji: "🌈", accessibilityLabel: "rainbow"),
        EmojiEntry(id: "travel-65", emoji: "☀️", accessibilityLabel: "sun"),
        EmojiEntry(id: "travel-66", emoji: "🌤️", accessibilityLabel: "sun clouds"),
        EmojiEntry(id: "travel-67", emoji: "⛅", accessibilityLabel: "partly cloudy"),
        EmojiEntry(id: "travel-68", emoji: "🌥️", accessibilityLabel: "cloud sun"),
        EmojiEntry(id: "travel-69", emoji: "☁️", accessibilityLabel: "cloud"),
        EmojiEntry(id: "travel-70", emoji: "🌦️", accessibilityLabel: "rain clouds"),
        EmojiEntry(id: "travel-71", emoji: "🌧️", accessibilityLabel: "rain"),
        EmojiEntry(id: "travel-72", emoji: "⛈️", accessibilityLabel: "thunder"),
        EmojiEntry(id: "travel-73", emoji: "❄️", accessibilityLabel: "snow"),
        EmojiEntry(id: "travel-74", emoji: "⚡", accessibilityLabel: "lightning"),
        EmojiEntry(id: "travel-75", emoji: "🌪️", accessibilityLabel: "tornado"),
        EmojiEntry(id: "travel-76", emoji: "🌊", accessibilityLabel: "wave"),
        EmojiEntry(id: "travel-77", emoji: "🏔", accessibilityLabel: "mountain"),
    ]

    public static let activities: [EmojiEntry] = [
        EmojiEntry(id: "activities-0", emoji: "⚽", accessibilityLabel: "football"),
        EmojiEntry(id: "activities-1", emoji: "🏀", accessibilityLabel: "basketball"),
        EmojiEntry(id: "activities-2", emoji: "🏈", accessibilityLabel: "volleyball"),
        EmojiEntry(id: "activities-3", emoji: "⚾", accessibilityLabel: "baseball"),
        EmojiEntry(id: "activities-4", emoji: "🎾", accessibilityLabel: "tennis"),
        EmojiEntry(id: "activities-5", emoji: "🏐", accessibilityLabel: "cricket"),
        EmojiEntry(id: "activities-6", emoji: "🏑", accessibilityLabel: "field hockey"),
        EmojiEntry(id: "activities-7", emoji: "🏓", accessibilityLabel: "ping pong"),
        EmojiEntry(id: "activities-8", emoji: "🏸", accessibilityLabel: "badminton"),
        EmojiEntry(id: "activities-9", emoji: "🥊", accessibilityLabel: "boxing"),
        EmojiEntry(id: "activities-10", emoji: "🥋", accessibilityLabel: "martial arts"),
        EmojiEntry(id: "activities-11", emoji: "⛳", accessibilityLabel: "golf"),
        EmojiEntry(id: "activities-12", emoji: "🏹", accessibilityLabel: "fishing"),
        EmojiEntry(id: "activities-13", emoji: "🎣", accessibilityLabel: "fishing pole"),
        EmojiEntry(id: "activities-14", emoji: "🎽", accessibilityLabel: "running shirt race"),
        EmojiEntry(id: "activities-15", emoji: "⛷️", accessibilityLabel: "skier"),
        EmojiEntry(id: "activities-16", emoji: "🏂", accessibilityLabel: "snowboarder"),
        EmojiEntry(id: "activities-17", emoji: "🏋️", accessibilityLabel: "weight lifting"),
        EmojiEntry(id: "activities-18", emoji: "🤸", accessibilityLabel: "gymnastics"),
        EmojiEntry(id: "activities-19", emoji: "🏄", accessibilityLabel: "surfer"),
        EmojiEntry(id: "activities-20", emoji: "🏊", accessibilityLabel: "swimmer"),
        EmojiEntry(id: "activities-21", emoji: "🚵", accessibilityLabel: "cyclist"),
        EmojiEntry(id: "activities-22", emoji: "🏇", accessibilityLabel: "horse racing"),
        EmojiEntry(id: "activities-23", emoji: "🤼", accessibilityLabel: "wrestling"),
        EmojiEntry(id: "activities-24", emoji: "🤽", accessibilityLabel: "water polo"),
        EmojiEntry(id: "activities-25", emoji: "🤾", accessibilityLabel: "handball"),
        EmojiEntry(id: "activities-26", emoji: "🎯", accessibilityLabel: "direct hit target"),
        EmojiEntry(id: "activities-27", emoji: "🎱", accessibilityLabel: "video game"),
        EmojiEntry(id: "activities-28", emoji: "🕹️", accessibilityLabel: "video game"),
        EmojiEntry(id: "activities-29", emoji: "🎲", accessibilityLabel: "dice"),
        EmojiEntry(id: "activities-30", emoji: "🧩", accessibilityLabel: "puzzle"),
        EmojiEntry(id: "activities-31", emoji: "♟️", accessibilityLabel: "chess"),
        EmojiEntry(id: "activities-32", emoji: "🎭", accessibilityLabel: "theater"),
        EmojiEntry(id: "activities-33", emoji: "🎨", accessibilityLabel: "art"),
        EmojiEntry(id: "activities-34", emoji: "🎬", accessibilityLabel: "movie"),
        EmojiEntry(id: "activities-35", emoji: "🎤", accessibilityLabel: "microphone"),
        EmojiEntry(id: "activities-36", emoji: "🎧", accessibilityLabel: "headphones"),
        EmojiEntry(id: "activities-37", emoji: "🎵", accessibilityLabel: "music note"),
        EmojiEntry(id: "activities-38", emoji: "🎶", accessibilityLabel: "music notes"),
        EmojiEntry(id: "activities-39", emoji: "🎸", accessibilityLabel: "guitar"),
        EmojiEntry(id: "activities-40", emoji: "🥁", accessibilityLabel: "drum"),
        EmojiEntry(id: "activities-41", emoji: "🎹", accessibilityLabel: "piano"),
        EmojiEntry(id: "activities-42", emoji: "🏆", accessibilityLabel: "trophy"),
        EmojiEntry(id: "activities-43", emoji: "🥇", accessibilityLabel: "gold medal"),
        EmojiEntry(id: "activities-44", emoji: "🥈", accessibilityLabel: "silver medal"),
        EmojiEntry(id: "activities-45", emoji: "🥉", accessibilityLabel: "bronze medal"),
        EmojiEntry(id: "activities-46", emoji: "🏵", accessibilityLabel: "reminder ribbon"),
        EmojiEntry(id: "activities-47", emoji: "🎁", accessibilityLabel: "gift"),
        EmojiEntry(id: "activities-48", emoji: "🎉", accessibilityLabel: "party popper"),
        EmojiEntry(id: "activities-49", emoji: "🎊", accessibilityLabel: "confetti"),
        EmojiEntry(id: "activities-50", emoji: "🎈", accessibilityLabel: "balloon"),
        EmojiEntry(id: "activities-51", emoji: "🎆", accessibilityLabel: "fireworks"),
        EmojiEntry(id: "activities-52", emoji: "✨", accessibilityLabel: "sparkles"),
        EmojiEntry(id: "activities-53", emoji: "🌟", accessibilityLabel: "glowing star"),
        EmojiEntry(id: "activities-54", emoji: "🎇", accessibilityLabel: "sparkler"),
        EmojiEntry(id: "activities-55", emoji: "🪄", accessibilityLabel: "mirror ball"),
    ]

    public static let objects: [EmojiEntry] = [
        EmojiEntry(id: "objects-0", emoji: "📱", accessibilityLabel: "mobile phone"),
        EmojiEntry(id: "objects-1", emoji: "📲", accessibilityLabel: "phone call"),
        EmojiEntry(id: "objects-2", emoji: "☎️", accessibilityLabel: "telephone"),
        EmojiEntry(id: "objects-3", emoji: "💻", accessibilityLabel: "laptop"),
        EmojiEntry(id: "objects-4", emoji: "💻️", accessibilityLabel: "laptop"),
        EmojiEntry(id: "objects-5", emoji: "🖥️", accessibilityLabel: "desktop computer"),
        EmojiEntry(id: "objects-6", emoji: "🖨️", accessibilityLabel: "printer"),
        EmojiEntry(id: "objects-7", emoji: "⌨️", accessibilityLabel: "keyboard"),
        EmojiEntry(id: "objects-8", emoji: "🖱️", accessibilityLabel: "mouse"),
        EmojiEntry(id: "objects-9", emoji: "💽", accessibilityLabel: "computer disk"),
        EmojiEntry(id: "objects-10", emoji: "💾", accessibilityLabel: "floppy disk"),
        EmojiEntry(id: "objects-11", emoji: "💿", accessibilityLabel: "cd"),
        EmojiEntry(id: "objects-12", emoji: "📷", accessibilityLabel: "camera"),
        EmojiEntry(id: "objects-13", emoji: "📸", accessibilityLabel: "camera flash"),
        EmojiEntry(id: "objects-14", emoji: "📹", accessibilityLabel: "video camera"),
        EmojiEntry(id: "objects-15", emoji: "🎥", accessibilityLabel: "movie camera"),
        EmojiEntry(id: "objects-16", emoji: "📺", accessibilityLabel: "television"),
        EmojiEntry(id: "objects-17", emoji: "📻", accessibilityLabel: "radio"),
        EmojiEntry(id: "objects-18", emoji: "🎙️", accessibilityLabel: "studio microphone"),
        EmojiEntry(id: "objects-19", emoji: "⏰", accessibilityLabel: "alarm clock"),
        EmojiEntry(id: "objects-20", emoji: "⌚", accessibilityLabel: "watch"),
        EmojiEntry(id: "objects-21", emoji: "⏱️", accessibilityLabel: "stopwatch"),
        EmojiEntry(id: "objects-22", emoji: "⏲️", accessibilityLabel: "timer"),
        EmojiEntry(id: "objects-23", emoji: "🕰️", accessibilityLabel: "mantelpiece clock"),
        EmojiEntry(id: "objects-24", emoji: "🌗", accessibilityLabel: "hourglass"),
        EmojiEntry(id: "objects-25", emoji: "🔋", accessibilityLabel: "battery"),
        EmojiEntry(id: "objects-26", emoji: "🔌", accessibilityLabel: "electric plug"),
        EmojiEntry(id: "objects-27", emoji: "💡", accessibilityLabel: "light bulb idea"),
        EmojiEntry(id: "objects-28", emoji: "🔦", accessibilityLabel: "flashlight"),
        EmojiEntry(id: "objects-29", emoji: "🕯️", accessibilityLabel: "candle"),
        EmojiEntry(id: "objects-30", emoji: "🔑", accessibilityLabel: "key"),
        EmojiEntry(id: "objects-31", emoji: "🔒", accessibilityLabel: "locked lock"),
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
        EmojiEntry(id: "objects-42", emoji: "📖", accessibilityLabel: "book"),
        EmojiEntry(id: "objects-43", emoji: "📕", accessibilityLabel: "open book"),
        EmojiEntry(id: "objects-44", emoji: "📓", accessibilityLabel: "notebook"),
        EmojiEntry(id: "objects-45", emoji: "📝", accessibilityLabel: "memo"),
        EmojiEntry(id: "objects-46", emoji: "✏️", accessibilityLabel: "pencil"),
        EmojiEntry(id: "objects-47", emoji: "🖊️", accessibilityLabel: "pen"),
        EmojiEntry(id: "objects-48", emoji: "🖋️", accessibilityLabel: "paintbrush"),
        EmojiEntry(id: "objects-49", emoji: "🖌️", accessibilityLabel: "crayon"),
        EmojiEntry(id: "objects-50", emoji: "📄", accessibilityLabel: "page"),
        EmojiEntry(id: "objects-51", emoji: "📁", accessibilityLabel: "folder"),
        EmojiEntry(id: "objects-52", emoji: "🗂️", accessibilityLabel: "file cabinet"),
        EmojiEntry(id: "objects-53", emoji: "📅", accessibilityLabel: "calendar"),
        EmojiEntry(id: "objects-54", emoji: "📆", accessibilityLabel: "tear off calendar"),
        EmojiEntry(id: "objects-55", emoji: "📈", accessibilityLabel: "chart increasing"),
        EmojiEntry(id: "objects-56", emoji: "📉", accessibilityLabel: "chart decreasing"),
        EmojiEntry(id: "objects-57", emoji: "📊", accessibilityLabel: "bar chart"),
        EmojiEntry(id: "objects-58", emoji: "📋", accessibilityLabel: "clipboard"),
        EmojiEntry(id: "objects-59", emoji: "📌", accessibilityLabel: "pushpin"),
        EmojiEntry(id: "objects-60", emoji: "📎", accessibilityLabel: "paperclip"),
        EmojiEntry(id: "objects-61", emoji: "🗑️", accessibilityLabel: "wastebasket"),
        EmojiEntry(id: "objects-62", emoji: "💰", accessibilityLabel: "money bag"),
        EmojiEntry(id: "objects-63", emoji: "💵", accessibilityLabel: "dollar"),
        EmojiEntry(id: "objects-64", emoji: "💸", accessibilityLabel: "credit card"),
        EmojiEntry(id: "objects-65", emoji: "💳", accessibilityLabel: "gem"),
        EmojiEntry(id: "objects-66", emoji: "⚖️", accessibilityLabel: "balance scale"),
        EmojiEntry(id: "objects-67", emoji: "🧱", accessibilityLabel: "basketball hoops"),
        EmojiEntry(id: "objects-68", emoji: "🛒", accessibilityLabel: "shopping cart"),
        EmojiEntry(id: "objects-69", emoji: "🧺", accessibilityLabel: "shopping bags"),
        EmojiEntry(id: "objects-70", emoji: "🎒", accessibilityLabel: "backpack"),
        EmojiEntry(id: "objects-71", emoji: "🧳", accessibilityLabel: "toolbox"),
        EmojiEntry(id: "objects-72", emoji: "🧴", accessibilityLabel: "magnet"),
        EmojiEntry(id: "objects-73", emoji: "🧹", accessibilityLabel: "soap"),
        EmojiEntry(id: "objects-74", emoji: "🧸", accessibilityLabel: "toothbrush"),
        EmojiEntry(id: "objects-75", emoji: "🛁", accessibilityLabel: "shower"),
        EmojiEntry(id: "objects-76", emoji: "🛋️", accessibilityLabel: "bed"),
        EmojiEntry(id: "objects-77", emoji: "🛏️", accessibilityLabel: "toilet"),
        EmojiEntry(id: "objects-78", emoji: "🧷", accessibilityLabel: "chair"),
        EmojiEntry(id: "objects-79", emoji: "🕮", accessibilityLabel: "bell"),
        EmojiEntry(id: "objects-80", emoji: "🔔", accessibilityLabel: "bell"),
        EmojiEntry(id: "objects-81", emoji: "📣", accessibilityLabel: "loudspeaker"),
        EmojiEntry(id: "objects-82", emoji: "📢", accessibilityLabel: "loudspeaker announce"),
        EmojiEntry(id: "objects-83", emoji: "🕐", accessibilityLabel: "speech balloon"),
        EmojiEntry(id: "objects-84", emoji: "💬", accessibilityLabel: "speech"),
        EmojiEntry(id: "objects-85", emoji: "💭", accessibilityLabel: "thought bubble"),
        EmojiEntry(id: "objects-86", emoji: "🔍", accessibilityLabel: "magnifying glass"),
        EmojiEntry(id: "objects-87", emoji: "🔎", accessibilityLabel: "magnifying glass right"),
        EmojiEntry(id: "objects-88", emoji: "⚓", accessibilityLabel: "anchor"),
        EmojiEntry(id: "objects-89", emoji: "🧭", accessibilityLabel: "ring"),
        EmojiEntry(id: "objects-90", emoji: "💍", accessibilityLabel: "ring love"),
        EmojiEntry(id: "objects-91", emoji: "🏷️", accessibilityLabel: "label"),
        EmojiEntry(id: "objects-92", emoji: "🚀", accessibilityLabel: "rocket"),
    ]

    public static let symbols: [EmojiEntry] = [
        EmojiEntry(id: "symbols-0", emoji: "❤️", accessibilityLabel: "red heart love"),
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
        EmojiEntry(id: "symbols-14", emoji: "💗", accessibilityLabel: "heart decoration"),
        EmojiEntry(id: "symbols-15", emoji: "💖", accessibilityLabel: "sparkling heart"),
        EmojiEntry(id: "symbols-16", emoji: "💘", accessibilityLabel: "growing heart"),
        EmojiEntry(id: "symbols-17", emoji: "💝", accessibilityLabel: "heart with arrow"),
        EmojiEntry(id: "symbols-18", emoji: "💟", accessibilityLabel: "heart ribbon"),
        EmojiEntry(id: "symbols-19", emoji: "💋", accessibilityLabel: "kiss mark"),
        EmojiEntry(id: "symbols-20", emoji: "💯", accessibilityLabel: "hundred points"),
        EmojiEntry(id: "symbols-21", emoji: "💢", accessibilityLabel: "anger symbol"),
        EmojiEntry(id: "symbols-22", emoji: "💥", accessibilityLabel: "collision"),
        EmojiEntry(id: "symbols-23", emoji: "💦", accessibilityLabel: "dizzy symbol"),
        EmojiEntry(id: "symbols-24", emoji: "💨", accessibilityLabel: "sweat droplets"),
        EmojiEntry(id: "symbols-25", emoji: "💩", accessibilityLabel: "pile of poo"),
        EmojiEntry(id: "symbols-26", emoji: "💫", accessibilityLabel: "dash symbol"),
        EmojiEntry(id: "symbols-27", emoji: "🔥", accessibilityLabel: "fire hot"),
        EmojiEntry(id: "symbols-28", emoji: "⭐", accessibilityLabel: "star"),
        EmojiEntry(id: "symbols-29", emoji: "🌟", accessibilityLabel: "glowing star"),
        EmojiEntry(id: "symbols-30", emoji: "✨", accessibilityLabel: "sparkles"),
        EmojiEntry(id: "symbols-31", emoji: "⚡", accessibilityLabel: "high voltage"),
        EmojiEntry(id: "symbols-32", emoji: "💤", accessibilityLabel: "zzz sleep"),
        EmojiEntry(id: "symbols-33", emoji: "💣", accessibilityLabel: "bomb"),
        EmojiEntry(id: "symbols-34", emoji: "🆗", accessibilityLabel: "free button"),
        EmojiEntry(id: "symbols-35", emoji: "🆒", accessibilityLabel: "new button"),
        EmojiEntry(id: "symbols-36", emoji: "🆕", accessibilityLabel: "top button"),
        EmojiEntry(id: "symbols-37", emoji: "🆙", accessibilityLabel: "up button"),
        EmojiEntry(id: "symbols-38", emoji: "🔝", accessibilityLabel: "cool button"),
        EmojiEntry(id: "symbols-39", emoji: "✅", accessibilityLabel: "check mark"),
        EmojiEntry(id: "symbols-40", emoji: "❌", accessibilityLabel: "cross mark"),
        EmojiEntry(id: "symbols-41", emoji: "❎", accessibilityLabel: "cross mark box"),
        EmojiEntry(id: "symbols-42", emoji: "❗", accessibilityLabel: "exclamation"),
        EmojiEntry(id: "symbols-43", emoji: "❓", accessibilityLabel: "question"),
        EmojiEntry(id: "symbols-44", emoji: "❕", accessibilityLabel: "interrobang"),
        EmojiEntry(id: "symbols-45", emoji: "⚠️", accessibilityLabel: "warning"),
        EmojiEntry(id: "symbols-46", emoji: "🚫", accessibilityLabel: "prohibited"),
        EmojiEntry(id: "symbols-47", emoji: "⚖️", accessibilityLabel: "scales justice"),
        EmojiEntry(id: "symbols-48", emoji: "♻️", accessibilityLabel: "recycle"),
        EmojiEntry(id: "symbols-49", emoji: "🔱", accessibilityLabel: "peace"),
        EmojiEntry(id: "symbols-50", emoji: "☮️", accessibilityLabel: "peace symbol"),
        EmojiEntry(id: "symbols-51", emoji: "✝️", accessibilityLabel: "cross"),
        EmojiEntry(id: "symbols-52", emoji: "☯️", accessibilityLabel: "om"),
        EmojiEntry(id: "symbols-53", emoji: "☸️", accessibilityLabel: "wheel of dharma"),
        EmojiEntry(id: "symbols-54", emoji: "🕉️", accessibilityLabel: "star and crescent"),
        EmojiEntry(id: "symbols-55", emoji: "✡️", accessibilityLabel: "star of david"),
        EmojiEntry(id: "symbols-56", emoji: "☀️", accessibilityLabel: "sun"),
        EmojiEntry(id: "symbols-57", emoji: "🌙", accessibilityLabel: "crescent moon"),
        EmojiEntry(id: "symbols-58", emoji: "⬆️", accessibilityLabel: "arrow up"),
        EmojiEntry(id: "symbols-59", emoji: "⬇️", accessibilityLabel: "arrow down"),
        EmojiEntry(id: "symbols-60", emoji: "⬅️", accessibilityLabel: "arrow left"),
        EmojiEntry(id: "symbols-61", emoji: "➡️", accessibilityLabel: "arrow right"),
        EmojiEntry(id: "symbols-62", emoji: "🔁", accessibilityLabel: "repeat"),
        EmojiEntry(id: "symbols-63", emoji: "🔀", accessibilityLabel: "shuffle"),
        EmojiEntry(id: "symbols-64", emoji: "▶️", accessibilityLabel: "play"),
        EmojiEntry(id: "symbols-65", emoji: "⏸️", accessibilityLabel: "pause"),
        EmojiEntry(id: "symbols-66", emoji: "⏹️", accessibilityLabel: "stop"),
        EmojiEntry(id: "symbols-67", emoji: "🔺", accessibilityLabel: "speaker sound"),
        EmojiEntry(id: "symbols-68", emoji: "🔇", accessibilityLabel: "volume off"),
        EmojiEntry(id: "symbols-69", emoji: "🔈", accessibilityLabel: "volume low"),
        EmojiEntry(id: "symbols-70", emoji: "🔉", accessibilityLabel: "volume high"),
        EmojiEntry(id: "symbols-71", emoji: "🔊", accessibilityLabel: "loud sound"),
        EmojiEntry(id: "symbols-72", emoji: "📶", accessibilityLabel: "signal bars"),
        EmojiEntry(id: "symbols-73", emoji: "📵", accessibilityLabel: "vibration"),
        EmojiEntry(id: "symbols-74", emoji: "🔞", accessibilityLabel: "no mobile phones"),
        EmojiEntry(id: "symbols-75", emoji: "♿", accessibilityLabel: "wheelchair"),
        EmojiEntry(id: "symbols-76", emoji: "🚾", accessibilityLabel: "restroom"),
        EmojiEntry(id: "symbols-77", emoji: "🚻", accessibilityLabel: "restroom sign"),
        EmojiEntry(id: "symbols-78", emoji: "🎦", accessibilityLabel: "cinema"),
        EmojiEntry(id: "symbols-79", emoji: "#️⃣", accessibilityLabel: "hash keycap"),
        EmojiEntry(id: "symbols-80", emoji: "*️⃣", accessibilityLabel: "asterisk keycap"),
        EmojiEntry(id: "symbols-81", emoji: "0️⃣", accessibilityLabel: "zero keycap"),
        EmojiEntry(id: "symbols-82", emoji: "1️⃣", accessibilityLabel: "one keycap"),
        EmojiEntry(id: "symbols-83", emoji: "2️⃣", accessibilityLabel: "two keycap"),
        EmojiEntry(id: "symbols-84", emoji: "3️⃣", accessibilityLabel: "three keycap"),
        EmojiEntry(id: "symbols-85", emoji: "4️⃣", accessibilityLabel: "four keycap"),
        EmojiEntry(id: "symbols-86", emoji: "5️⃣", accessibilityLabel: "five keycap"),
        EmojiEntry(id: "symbols-87", emoji: "6️⃣", accessibilityLabel: "six keycap"),
        EmojiEntry(id: "symbols-88", emoji: "7️⃣", accessibilityLabel: "seven keycap"),
        EmojiEntry(id: "symbols-89", emoji: "8️⃣", accessibilityLabel: "eight keycap"),
        EmojiEntry(id: "symbols-90", emoji: "9️⃣", accessibilityLabel: "nine keycap"),
    ]

    public static let flags: [EmojiEntry] = [
        EmojiEntry(id: "flags-0", emoji: "🇳🇵", accessibilityLabel: "nepal flag"),
        EmojiEntry(id: "flags-1", emoji: "🇮🇳", accessibilityLabel: "india flag"),
        EmojiEntry(id: "flags-2", emoji: "🇺🇸", accessibilityLabel: "usa america flag"),
        EmojiEntry(id: "flags-3", emoji: "🇬🇧", accessibilityLabel: "uk britain flag"),
        EmojiEntry(id: "flags-4", emoji: "🇨🇳", accessibilityLabel: "china flag"),
        EmojiEntry(id: "flags-5", emoji: "🇯🇵", accessibilityLabel: "japan flag"),
        EmojiEntry(id: "flags-6", emoji: "🇰🇷", accessibilityLabel: "korea flag"),
        EmojiEntry(id: "flags-7", emoji: "🇦🇺", accessibilityLabel: "australia flag"),
        EmojiEntry(id: "flags-8", emoji: "🇨🇦", accessibilityLabel: "canada flag"),
        EmojiEntry(id: "flags-9", emoji: "🇩🇪", accessibilityLabel: "germany flag"),
        EmojiEntry(id: "flags-10", emoji: "🇫🇷", accessibilityLabel: "france flag"),
        EmojiEntry(id: "flags-11", emoji: "🇷🇺", accessibilityLabel: "russia flag"),
        EmojiEntry(id: "flags-12", emoji: "🇧🇷", accessibilityLabel: "brazil flag"),
        EmojiEntry(id: "flags-13", emoji: "🇿🇦", accessibilityLabel: "south africa flag"),
        EmojiEntry(id: "flags-14", emoji: "🇦🇪", accessibilityLabel: "uae dubai flag"),
        EmojiEntry(id: "flags-15", emoji: "🇸🇦", accessibilityLabel: "saudi arabia flag"),
        EmojiEntry(id: "flags-16", emoji: "🇶🇦", accessibilityLabel: "qatar flag"),
        EmojiEntry(id: "flags-17", emoji: "🇲🇾", accessibilityLabel: "malaysia flag"),
        EmojiEntry(id: "flags-18", emoji: "🇸🇬", accessibilityLabel: "singapore flag"),
        EmojiEntry(id: "flags-19", emoji: "🏳️", accessibilityLabel: "white flag"),
        EmojiEntry(id: "flags-20", emoji: "🏴", accessibilityLabel: "black flag"),
        EmojiEntry(id: "flags-21", emoji: "🏳️‍🌈", accessibilityLabel: "rainbow flag"),
        EmojiEntry(id: "flags-22", emoji: "🏁", accessibilityLabel: "chequered flag"),
        EmojiEntry(id: "flags-23", emoji: "🚩", accessibilityLabel: "triangular flag"),
        EmojiEntry(id: "flags-24", emoji: "🇱🇰", accessibilityLabel: "sri lanka flag"),
        EmojiEntry(id: "flags-25", emoji: "🇧🇩", accessibilityLabel: "bangladesh flag"),
        EmojiEntry(id: "flags-26", emoji: "🇵🇰", accessibilityLabel: "pakistan flag"),
        EmojiEntry(id: "flags-27", emoji: "🇧🇹", accessibilityLabel: "bhutan flag"),
        EmojiEntry(id: "flags-28", emoji: "🇹🇭", accessibilityLabel: "thailand flag"),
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
