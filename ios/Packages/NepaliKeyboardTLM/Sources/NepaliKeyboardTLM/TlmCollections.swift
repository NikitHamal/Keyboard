import Foundation

/// Pure-Swift IEEE 802.3 CRC32 (matches `java.util.zip.CRC32` with zero external dependencies).
public struct TlmCRC32: Sendable {
    private static let table: [UInt32] = {
        (0..<256).map { i -> UInt32 in
            var c = UInt32(i)
            for _ in 0..<8 {
                c = (c & 1) != 0 ? (0xEDB88320 ^ (c >> 1)) : (c >> 1)
            }
            return c
        }
    }()

    private var crc: UInt32 = 0xFFFF_FFFF

    public init() {}

    public mutating func update(_ byte: UInt8) {
        let idx = Int((crc ^ UInt32(byte)) & 0xFF)
        crc = Self.table[idx] ^ (crc >> 8)
    }

    public mutating func update(_ data: Data) {
        data.withUnsafeBytes { raw in
            guard let ptr = raw.bindMemory(to: UInt8.self).baseAddress else { return }
            update(ptr, count: raw.count)
        }
    }

    public mutating func update(_ ptr: UnsafePointer<UInt8>, count: Int) {
        var c = crc
        let tbl = Self.table
        for i in 0..<count {
            let idx = Int((c ^ UInt32(ptr[i])) & 0xFF)
            c = tbl[idx] ^ (c >> 8)
        }
        crc = c
    }

    public var value: UInt32 {
        crc ^ 0xFFFF_FFFF
    }
}

/// Insertion-order-preserving map mirroring Kotlin's `LinkedHashMap` for deterministic tie-breaking.
public struct OrderedMap<Key: Hashable, Value>: Sequence {
    private var keysArray: [Key] = []
    private var valuesArray: [Value] = []
    private var indexByKey: [Key: Int] = [:]

    public init() {}

    public init(minimumCapacity: Int) {
        keysArray.reserveCapacity(minimumCapacity)
        valuesArray.reserveCapacity(minimumCapacity)
        indexByKey.reserveCapacity(minimumCapacity)
    }

    public var count: Int { keysArray.count }
    public var isEmpty: Bool { keysArray.isEmpty }
    public var keys: [Key] { keysArray }
    public var values: [Value] { valuesArray }

    public func contains(_ key: Key) -> Bool {
        indexByKey[key] != nil
    }

    public subscript(key: Key) -> Value? {
        get {
            guard let idx = indexByKey[key] else { return nil }
            return valuesArray[idx]
        }
        set {
            if let value = newValue {
                if let idx = indexByKey[key] {
                    valuesArray[idx] = value
                } else {
                    indexByKey[key] = keysArray.count
                    keysArray.append(key)
                    valuesArray.append(value)
                }
            } else if let idx = indexByKey.removeValue(forKey: key) {
                keysArray.remove(at: idx)
                valuesArray.remove(at: idx)
                for i in idx..<keysArray.count {
                    indexByKey[keysArray[i]] = i
                }
            }
        }
    }

    public func makeIterator() -> IndexingIterator<[(Key, Value)]> {
        var pairs: [(Key, Value)] = []
        pairs.reserveCapacity(keysArray.count)
        for i in 0..<keysArray.count {
            pairs.append((keysArray[i], valuesArray[i]))
        }
        return pairs.makeIterator()
    }
}

/// Insertion-order-preserving set mirroring Kotlin's `LinkedHashSet`.
public struct OrderedSet<Element: Hashable>: Sequence {
    private var elements: [Element] = []
    private var seen: Set<Element> = []

    public init() {}

    public var count: Int { elements.count }
    public var isEmpty: Bool { elements.isEmpty }
    public var array: [Element] { elements }

    @discardableResult
    public mutating func insert(_ element: Element) -> Bool {
        if seen.insert(element).inserted {
            elements.append(element)
            return true
        }
        return false
    }

    public mutating func insert<S: Sequence>(contentsOf seq: S) where S.Element == Element {
        for e in seq {
            insert(e)
        }
    }

    public func makeIterator() -> IndexingIterator<[Element]> {
        elements.makeIterator()
    }
}

/// Simple bounded LRU cache mirroring Kotlin's access-ordered `LinkedHashMap`.
final class LRUCache<Key: Hashable, Value> {
    private final class Node {
        let key: Key
        var value: Value
        var prev: Node?
        var next: Node?
        init(key: Key, value: Value) {
            self.key = key
            self.value = value
        }
    }

    private let capacity: Int
    private var map: [Key: Node] = [:]
    private var head: Node? // most recently used
    private var tail: Node? // least recently used

    init(capacity: Int) {
        self.capacity = max(1, capacity)
        self.map.reserveCapacity(capacity)
    }

    func contains(_ key: Key) -> Bool {
        map[key] != nil
    }

    func get(_ key: Key) -> Value? {
        guard let node = map[key] else { return nil }
        moveToHead(node)
        return node.value
    }

    func set(_ key: Key, value: Value) {
        if let node = map[key] {
            node.value = value
            moveToHead(node)
            return
        }
        let node = Node(key: key, value: value)
        map[key] = node
        addToHead(node)
        if map.count > capacity, let lru = tail {
            removeNode(lru)
            map.removeValue(forKey: lru.key)
        }
    }

    func removeAll() {
        map.removeAll(keepingCapacity: true)
        head = nil
        tail = nil
    }

    private func addToHead(_ node: Node) {
        node.prev = nil
        node.next = head
        head?.prev = node
        head = node
        if tail == nil { tail = node }
    }

    private func removeNode(_ node: Node) {
        node.prev?.next = node.next
        node.next?.prev = node.prev
        if head === node { head = node.next }
        if tail === node { tail = node.prev }
        node.prev = nil
        node.next = nil
    }

    private func moveToHead(_ node: Node) {
        guard head !== node else { return }
        removeNode(node)
        addToHead(node)
    }
}

// MARK: - Unicode Scalar String Helpers
//
// Kotlin `String` operations (`length`, `startsWith`, `endsWith`, `contains`, `dropLast`, `substring`,
// indexing) operate on UTF-16 code units, which for ASCII + Devanagari (BMP) are 1:1 with Unicode scalars.
// Swift `String` operates on Extended Grapheme Clusters where e.g. `"की".hasSuffix("ी")` is `false`.
// These helpers preserve exact Kotlin scalar/UTF-16 semantics.

extension String {
    @inline(__always)
    var scalarCount: Int {
        unicodeScalars.count
    }

    @inline(__always)
    func scalarStarts(with prefix: String) -> Bool {
        let a = utf8
        let b = prefix.utf8
        guard a.count >= b.count else { return false }
        return a.prefix(b.count).elementsEqual(b)
    }

    @inline(__always)
    func scalarEnds(with suffix: String) -> Bool {
        let a = utf8
        let b = suffix.utf8
        guard a.count >= b.count else { return false }
        return a.suffix(b.count).elementsEqual(b)
    }

    @inline(__always)
    func scalarContains(_ needle: String) -> Bool {
        let b = Array(needle.utf8)
        if b.isEmpty { return true }
        let a = Array(utf8)
        if b.count > a.count { return false }
        let limit = a.count - b.count
        var i = 0
        while i <= limit {
            if a[i] == b[0] {
                var match = true
                var j = 1
                while j < b.count {
                    if a[i + j] != b[j] {
                        match = false
                        break
                    }
                    j += 1
                }
                if match { return true }
            }
            i += 1
        }
        return false
    }

    @inline(__always)
    func scalarContains(_ scalar: UnicodeScalar) -> Bool {
        unicodeScalars.contains(scalar)
    }

    @inline(__always)
    func dropLastScalars(_ k: Int) -> String {
        let view = unicodeScalars
        guard k > 0 else { return self }
        if k >= view.count { return "" }
        let end = view.index(view.endIndex, offsetBy: -k)
        return String(view[view.startIndex..<end])
    }

    @inline(__always)
    func dropFirstScalars(_ k: Int) -> String {
        let view = unicodeScalars
        guard k > 0 else { return self }
        if k >= view.count { return "" }
        let start = view.index(view.startIndex, offsetBy: k)
        return String(view[start..<view.endIndex])
    }

    @inline(__always)
    func scalarSubstring(from start: Int) -> String {
        dropFirstScalars(start)
    }

    @inline(__always)
    func scalarSubstring(_ start: Int, _ end: Int) -> String {
        let view = unicodeScalars
        let s = view.index(view.startIndex, offsetBy: start)
        let e = view.index(view.startIndex, offsetBy: end)
        return String(view[s..<e])
    }

    @inline(__always)
    func scalar(at index: Int) -> UnicodeScalar {
        let view = unicodeScalars
        return view[view.index(view.startIndex, offsetBy: index)]
    }

    @inline(__always)
    var firstScalar: UnicodeScalar? {
        unicodeScalars.first
    }

    @inline(__always)
    var lastScalar: UnicodeScalar? {
        unicodeScalars.last
    }

    @inline(__always)
    func scalarReplacing(_ target: String, with replacement: String) -> String {
        guard !target.isEmpty else { return self }
        let a = Array(utf8)
        let b = Array(target.utf8)
        if b.count > a.count { return self }
        let rep = Array(replacement.utf8)
        var out: [UInt8] = []
        out.reserveCapacity(a.count)
        var i = 0
        let limit = a.count - b.count
        var changed = false
        while i <= limit {
            if a[i] == b[0] {
                var match = true
                var j = 1
                while j < b.count {
                    if a[i + j] != b[j] {
                        match = false
                        break
                    }
                    j += 1
                }
                if match {
                    out.append(contentsOf: rep)
                    i += b.count
                    changed = true
                    continue
                }
            }
            out.append(a[i])
            i += 1
        }
        if !changed { return self }
        while i < a.count {
            out.append(a[i])
            i += 1
        }
        return String(decoding: out, as: UTF8.self)
    }

    /// Exact UTF-16/scalar code-unit comparison (matches Kotlin `String.compareTo`).
    @inline(__always)
    func utf16LessThan(_ other: String) -> Bool {
        var i1 = utf16.startIndex
        var i2 = other.utf16.startIndex
        let e1 = utf16.endIndex
        let e2 = other.utf16.endIndex
        while i1 < e1 && i2 < e2 {
            let c1 = utf16[i1]
            let c2 = other.utf16[i2]
            if c1 != c2 { return c1 < c2 }
            i1 = utf16.index(after: i1)
            i2 = other.utf16.index(after: i2)
        }
        return i1 == e1 && i2 < e2
    }
}
