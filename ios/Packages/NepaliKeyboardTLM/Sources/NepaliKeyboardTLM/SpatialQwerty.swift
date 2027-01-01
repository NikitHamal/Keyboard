import Foundation

/// 2D point for Swift spatial touch and glide typing APIs (`Sendable`, value-type).
public struct SpatialPoint: Equatable, Sendable {
    public let x: Double
    public let y: Double

    public init(x: Double, y: Double) {
        self.x = x
        self.y = y
    }
}

/// Zero-dependency 2D QWERTY spatial touch Gaussian correction and path-to-key-sequence
/// glide typing (swipe-to-type).
///
/// Mirrored 1:1 with `transliteration` (`spatial.rs` / `docs/tlm.js`) and Android `SpatialQwerty.kt`.
public enum SpatialQwerty {
    public static let gridWidth: Double = 10.0
    public static let gridHeight: Double = 3.0
    public static let glideResampleN: Int = 24
    /// Bounded default for iOS keyboard extension Jetsam safety (~1.5 MB).
    public static let glideMaxLexWords: Int = 8_000

    public static let defaultQwertyX: [Double] = [
        0.75, // a
        5.25, // b
        3.25, // c
        2.75, // d
        2.50, // e
        3.75, // f
        4.75, // g
        5.75, // h
        7.50, // i
        6.75, // j
        7.75, // k
        8.75, // l
        7.25, // m
        6.25, // n
        8.50, // o
        9.50, // p
        0.50, // q
        3.50, // r
        1.75, // s
        4.50, // t
        6.50, // u
        4.25, // v
        1.50, // w
        2.25, // x
        5.50, // y
        1.25, // z
    ]

    public static let defaultQwertyY: [Double] = [
        1.5, // a
        2.5, // b
        2.5, // c
        1.5, // d
        0.5, // e
        1.5, // f
        1.5, // g
        1.5, // h
        0.5, // i
        1.5, // j
        1.5, // k
        1.5, // l
        2.5, // m
        2.5, // n
        0.5, // o
        0.5, // p
        0.5, // q
        0.5, // r
        1.5, // s
        0.5, // t
        0.5, // u
        2.5, // v
        0.5, // w
        2.5, // x
        0.5, // y
        2.5, // z
    ]

    public struct KeyHit: Equatable, Sendable {
        public let ch: Character
        public let relLogProb: Double
        public let dist: Double

        public init(ch: Character, relLogProb: Double, dist: Double) {
            self.ch = ch
            self.relLogProb = relLogProb
            self.dist = dist
        }
    }

    public struct QwertyLayout: Sendable {
        public let width: Double
        public let height: Double
        private let keyX: [Double]
        private let keyY: [Double]
        private let hasKey: [Bool]

        public static let standard = QwertyLayout(
            width: gridWidth,
            height: gridHeight,
            keyX: defaultQwertyX,
            keyY: defaultQwertyY,
            hasKey: [Bool](repeating: true, count: 26)
        )

        public static func withDimensions(width: Double, height: Double) -> QwertyLayout {
            QwertyLayout(
                width: width > 0.0 ? width : gridWidth,
                height: height > 0.0 ? height : gridHeight,
                keyX: defaultQwertyX,
                keyY: defaultQwertyY,
                hasKey: [Bool](repeating: true, count: 26)
            )
        }

        public static func fromCustom(
            keysMap: [Character: SpatialPoint],
            width: Double = gridWidth,
            height: Double = gridHeight
        ) -> QwertyLayout {
            let w = width > 0.0 ? width : gridWidth
            let h = height > 0.0 ? height : gridHeight
            let sx = gridWidth / w
            let sy = gridHeight / h
            var kx = [Double](repeating: 0.0, count: 26)
            var ky = [Double](repeating: 0.0, count: 26)
            var has = [Bool](repeating: false, count: 26)
            for (ch, pt) in keysMap {
                guard let ascii = ch.lowercased().utf8.first,
                      ascii >= UInt8(ascii: "a") && ascii <= UInt8(ascii: "z") else {
                    continue
                }
                let idx = Int(ascii - UInt8(ascii: "a"))
                kx[idx] = pt.x * sx
                ky[idx] = pt.y * sy
                has[idx] = true
            }
            return QwertyLayout(width: w, height: h, keyX: kx, keyY: ky, hasKey: has)
        }

        public func toGridX(_ x: Double, normalized: Bool) -> Double {
            normalized ? x * SpatialQwerty.gridWidth : x * (SpatialQwerty.gridWidth / width)
        }

        public func toGridY(_ y: Double, normalized: Bool) -> Double {
            normalized ? y * SpatialQwerty.gridHeight : y * (SpatialQwerty.gridHeight / height)
        }

        public func keyCenterGrid(_ ch: Character) -> SpatialPoint? {
            guard let ascii = ch.lowercased().utf8.first,
                  ascii >= UInt8(ascii: "a") && ascii <= UInt8(ascii: "z") else {
                return nil
            }
            let idx = Int(ascii - UInt8(ascii: "a"))
            guard hasKey[idx] else { return nil }
            return SpatialPoint(x: keyX[idx], y: keyY[idx])
        }

        public func keyCenter(_ ch: Character, normalized: Bool = false) -> SpatialPoint? {
            guard let pt = keyCenterGrid(ch) else { return nil }
            if normalized {
                return SpatialPoint(x: pt.x / SpatialQwerty.gridWidth, y: pt.y / SpatialQwerty.gridHeight)
            }
            return SpatialPoint(
                x: pt.x * (width / SpatialQwerty.gridWidth),
                y: pt.y * (height / SpatialQwerty.gridHeight)
            )
        }

        public func nearestKeys(
            x: Double,
            y: Double,
            normalized: Bool = false,
            sigmaX: Double = 0.55,
            sigmaY: Double = 0.65,
            maxKeys: Int = 3,
            maxDist: Double = 1.65
        ) -> [KeyHit] {
            let gx = toGridX(x, normalized: normalized)
            let gy = toGridY(y, normalized: normalized)
            let sx = sigmaX > 1e-6 ? sigmaX : 0.55
            let sy = sigmaY > 1e-6 ? sigmaY : 0.65
            let invSx2 = 1.0 / (sx * sx)
            let invSy2 = 1.0 / (sy * sy)

            var scored: [(d2: Double, dist: Double, idx: Int)] = []
            scored.reserveCapacity(26)
            for i in 0..<26 {
                guard hasKey[i] else { continue }
                let dx = gx - keyX[i]
                let dy = gy - keyY[i]
                let dist = hypot(dx, dy)
                let d2 = dx * dx * invSx2 + dy * dy * invSy2
                scored.append((d2, dist, i))
            }
            guard !scored.isEmpty else { return [] }
            scored.sort { a, b in
                if a.d2 != b.d2 { return a.d2 < b.d2 }
                if a.dist != b.dist { return a.dist < b.dist }
                return a.idx < b.idx
            }
            let bestD2 = scored[0].d2
            let limit = max(1, maxKeys)
            var out: [KeyHit] = []
            out.reserveCapacity(limit)
            for (rank, r) in scored.enumerated() {
                if rank > 0 && r.dist > maxDist { continue }
                let relLp = -0.5 * (r.d2 - bestD2)
                let ch = Character(UnicodeScalar(UInt8(ascii: "a") + UInt8(r.idx)))
                out.append(KeyHit(ch: ch, relLogProb: relLp, dist: r.dist))
                if out.count >= limit { break }
            }
            return out
        }

        public func nearestString(
            _ taps: [SpatialPoint],
            normalized: Bool = false,
            sigmaX: Double = 0.55,
            sigmaY: Double = 0.65
        ) -> (String, Double) {
            var s = ""
            s.reserveCapacity(taps.count)
            var maxD = 0.0
            for pt in taps {
                if let first = nearestKeys(x: pt.x, y: pt.y, normalized: normalized, sigmaX: sigmaX, sigmaY: sigmaY, maxKeys: 1, maxDist: 1.65).first {
                    s.append(first.ch)
                    if first.dist > maxD { maxD = first.dist }
                }
            }
            return (s, maxD)
        }

        public func isCleanTapSequence(
            _ taps: [SpatialPoint],
            normalized: Bool = false,
            eps: Double = 1e-4
        ) -> (Bool, String) {
            let (s, maxD) = nearestString(taps, normalized: normalized, sigmaX: 0.55, sigmaY: 0.65)
            return (maxD <= eps, s)
        }
    }

    public static func spatialKeyHypotheses(
        taps: [SpatialPoint],
        layout: QwertyLayout = .standard,
        normalized: Bool = false,
        sigmaX: Double = 0.55,
        sigmaY: Double = 0.65,
        maxKeysPerTap: Int = 3,
        maxDist: Double = 1.65,
        beamWidth: Int = 32,
        maxHypotheses: Int = 28,
        minRelLp: Double = -6.5
    ) -> [(String, Double)] {
        guard !taps.isEmpty else { return [] }
        var perTap: [[(Character, Double)]] = []
        perTap.reserveCapacity(taps.count)
        var s0 = ""
        s0.reserveCapacity(taps.count)
        for pt in taps {
            let nk = layout.nearestKeys(x: pt.x, y: pt.y, normalized: normalized, sigmaX: sigmaX, sigmaY: sigmaY, maxKeys: maxKeysPerTap, maxDist: maxDist)
            guard !nk.isEmpty else { continue }
            s0.append(nk[0].ch)
            let choices = nk.compactMap { $0.relLogProb >= minRelLp ? ($0.ch, $0.relLogProb) : nil }
            perTap.append(choices)
        }
        guard !perTap.isEmpty else { return [] }

        let bw = max(1, beamWidth)
        var beam: [(Double, String)] = [(0.0, "")]
        for choices in perTap {
            var nxt: [String: Double] = [:]
            nxt.reserveCapacity(beam.count * choices.count)
            for (prevLp, prevS) in beam {
                for (ch, relLp) in choices {
                    let newLp = prevLp + relLp
                    var cand = prevS
                    cand.append(ch)
                    if newLp < minRelLp && !s0.hasPrefix(cand) { continue }
                    if let old = nxt[cand] {
                        if newLp > old { nxt[cand] = newLp }
                    } else {
                        nxt[cand] = newLp
                    }
                }
            }
            let items = nxt.map { ($0.value, $0.key) }.sorted { a, b in
                a.0 != b.0 ? a.0 > b.0 : a.1 < b.1
            }
            beam = Array(items.prefix(bw))
        }

        var byStr: [String: Double] = [:]
        for (lp, s) in beam { byStr[s] = lp }
        byStr[s0] = 0.0
        let ordered = byStr.map { ($0.key, $0.value) }.sorted { a, b in
            if a.1 != b.1 { return a.1 > b.1 }
            let aNot = a.0 != s0 ? 1 : 0
            let bNot = b.0 != s0 ? 1 : 0
            if aNot != bNot { return aNot < bNot }
            return a.0 < b.0
        }
        return Array(ordered.prefix(max(1, maxHypotheses)))
    }

    // MARK: - Glide Typing

    private static func devaCons(_ c: Unicode.Scalar) -> String? {
        switch c {
        case "क": return "k"; case "ख": return "kh"; case "ग": return "g"; case "घ": return "gh"; case "ङ": return "ng"
        case "च": return "ch"; case "छ": return "chh"; case "ज": return "j"; case "झ": return "jh"; case "ञ": return "n"
        case "ट": return "t"; case "ठ": return "th"; case "ड": return "d"; case "ढ": return "dh"; case "ण": return "n"
        case "त": return "t"; case "थ": return "th"; case "द": return "d"; case "ध": return "dh"; case "न": return "n"
        case "प": return "p"; case "फ": return "ph"; case "ब": return "b"; case "भ": return "bh"; case "म": return "m"
        case "य": return "y"; case "र": return "r"; case "ल": return "l"; case "व": return "b"
        case "श", "ष": return "sh"; case "स": return "s"; case "ह": return "h"; case "ळ": return "l"
        default: return nil
        }
    }

    private static func devaIndepVowel(_ c: Unicode.Scalar) -> String? {
        switch c {
        case "अ", "आ": return "a"; case "इ", "ई": return "i"; case "उ", "ऊ": return "u"
        case "ऋ": return "ri"; case "ए": return "e"; case "ऐ": return "ai"; case "ओ": return "o"; case "औ": return "au"
        default: return nil
        }
    }

    private static func devaMatra(_ c: Unicode.Scalar) -> String? {
        switch c {
        case "ा": return "a"; case "ि", "ी": return "i"; case "ु", "ू": return "u"
        case "ृ": return "ri"; case "े": return "e"; case "ै": return "ai"; case "ो", "ॉ": return "o"; case "ौ": return "au"
        default: return nil
        }
    }

    private static func isLabial(_ c: Unicode.Scalar) -> Bool {
        c == "प" || c == "फ" || c == "ब" || c == "भ" || c == "म"
    }

    public static func devaToRoman(_ word: String) -> String {
        var chars: [Unicode.Scalar] = []
        chars.reserveCapacity(word.unicodeScalars.count)
        for c in word.unicodeScalars {
            if c.value == 0x093C { continue }
            switch c.value {
            case 0x0958: chars.append("क")
            case 0x0959: chars.append("ख")
            case 0x095A: chars.append("ग")
            case 0x095B: chars.append("ज")
            case 0x095C: chars.append("ड")
            case 0x095D: chars.append("ढ")
            case 0x095E: chars.append("फ")
            default: chars.append(c)
            }
        }
        let n = chars.count
        var out = ""
        out.reserveCapacity(n * 2)
        var i = 0
        while i < n {
            let ch = chars[i]
            if i + 2 < n && ch == "क" && chars[i + 1] == "्" && chars[i + 2] == "ष" {
                out.append("ksh")
                i += 3
                if i < n {
                    if let m = devaMatra(chars[i]) { out.append(m); i += 1 }
                    else if chars[i] == "्" { i += 1 }
                    else { out.append("a") }
                }
                continue
            }
            if i + 2 < n && ch == "ज" && chars[i + 1] == "्" && chars[i + 2] == "ञ" {
                out.append("gy")
                i += 3
                if i < n {
                    if let m = devaMatra(chars[i]) { out.append(m); i += 1 }
                    else if chars[i] == "्" { i += 1 }
                    else { out.append("a") }
                }
                continue
            }
            if let cs = devaCons(ch) {
                out.append(cs)
                let nxt: Unicode.Scalar? = (i + 1 < n) ? chars[i + 1] : nil
                if nxt == "्" {
                    i += 2
                } else if let nCh = nxt, let m = devaMatra(nCh) {
                    out.append(m)
                    i += 2
                } else {
                    let isLast = (i + 1 == n) || (i + 2 == n && (chars[i + 1] == "ं" || chars[i + 1] == "ँ" || chars[i + 1] == "ः"))
                    let prevWasHalant = i >= 1 && chars[i - 1] == "्"
                    if !isLast || prevWasHalant || ch == "य" {
                        out.append("a")
                    }
                    i += 1
                }
            } else if let v = devaIndepVowel(ch) {
                out.append(v)
                i += 1
            } else if ch == "ं" || ch == "ँ" {
                let nxt: Unicode.Scalar? = (i + 1 < n) ? chars[i + 1] : nil
                if ch == "ं" {
                    out.append((nxt.map(isLabial) ?? false) ? "m" : "n")
                } else if nxt.map(isLabial) ?? false {
                    out.append("m")
                } else if i + 1 < n {
                    out.append("n")
                }
                i += 1
            } else if ch == "ः" {
                out.append("h")
                i += 1
            } else {
                i += 1
            }
        }
        return String(out.unicodeScalars.filter { $0.value >= 0x61 && $0.value <= 0x7A })
    }

    private static func dedupConsecutive(_ s: String) -> String {
        var out = ""
        out.reserveCapacity(s.count)
        var prev: Character? = nil
        for ch in s {
            if prev != ch {
                out.append(ch)
                prev = ch
            }
        }
        return out
    }

    public struct ResampledPath: Sendable {
        public let xs: [Double]
        public let ys: [Double]
        public let totalLen: Double
    }

    public static func resamplePolyline(xs: [Double], ys: [Double]) -> ResampledPath {
        var outX = [Double](repeating: 0.0, count: glideResampleN)
        var outY = [Double](repeating: 0.0, count: glideResampleN)
        let n = min(xs.count, ys.count)
        guard n > 0 else { return ResampledPath(xs: outX, ys: outY, totalLen: 0.0) }

        var cleanX = [xs[0]]
        var cleanY = [ys[0]]
        cleanX.reserveCapacity(n)
        cleanY.reserveCapacity(n)
        for i in 1..<n {
            if hypot(xs[i] - cleanX[cleanX.count - 1], ys[i] - cleanY[cleanY.count - 1]) > 1e-6 {
                cleanX.append(xs[i])
                cleanY.append(ys[i])
            }
        }
        if cleanX.count == 1 {
            for k in 0..<glideResampleN {
                outX[k] = cleanX[0]
                outY[k] = cleanY[0]
            }
            return ResampledPath(xs: outX, ys: outY, totalLen: 0.0)
        }

        var cum = [Double](repeating: 0.0, count: cleanX.count)
        for i in 1..<cleanX.count {
            cum[i] = cum[i - 1] + hypot(cleanX[i] - cleanX[i - 1], cleanY[i] - cleanY[i - 1])
        }
        let total = cum[cleanX.count - 1]
        if total <= 1e-6 {
            for k in 0..<glideResampleN {
                outX[k] = cleanX[0]
                outY[k] = cleanY[0]
            }
            return ResampledPath(xs: outX, ys: outY, totalLen: 0.0)
        }

        let step = total / Double(glideResampleN - 1)
        var segIdx = 0
        for k in 0..<glideResampleN {
            let target = min(Double(k) * step, total)
            while segIdx + 1 < cleanX.count - 1 && cum[segIdx + 1] < target {
                segIdx += 1
            }
            let d0 = cum[segIdx]
            let d1 = cum[segIdx + 1]
            let denom = d1 - d0
            let t = denom > 1e-9 ? (target - d0) / denom : 0.0
            outX[k] = cleanX[segIdx] + t * (cleanX[segIdx + 1] - cleanX[segIdx])
            outY[k] = cleanY[segIdx] + t * (cleanY[segIdx + 1] - cleanY[segIdx])
        }
        return ResampledPath(xs: outX, ys: outY, totalLen: total)
    }

    public static func normalizeShape(xs: [Double], ys: [Double]) -> ([Double], [Double]) {
        var cx = 0.0
        var cy = 0.0
        var minX = Double.infinity
        var maxX = -Double.infinity
        var minY = Double.infinity
        var maxY = -Double.infinity
        for i in 0..<glideResampleN {
            let x = xs[i]
            let y = ys[i]
            cx += x
            cy += y
            if x < minX { minX = x }
            if x > maxX { maxX = x }
            if y < minY { minY = y }
            if y > maxY { maxY = y }
        }
        let invN = 1.0 / Double(glideResampleN)
        cx *= invN
        cy *= invN
        let scale = max(max(maxX - minX, maxY - minY), 1.0)
        let invS = 1.0 / scale
        var outX = [Double](repeating: 0.0, count: glideResampleN)
        var outY = [Double](repeating: 0.0, count: glideResampleN)
        for i in 0..<glideResampleN {
            outX[i] = (xs[i] - cx) * invS
            outY[i] = (ys[i] - cy) * invS
        }
        return (outX, outY)
    }

    public static func detectCorners(xs: [Double], ys: [Double], cosThresh: Double = 0.72) -> ([Double], [Double]) {
        var cX = [xs[0]]
        var cY = [ys[0]]
        cX.reserveCapacity(12)
        cY.reserveCapacity(12)
        for i in 2..<(glideResampleN - 2) {
            let vx1 = xs[i] - xs[i - 2]
            let vy1 = ys[i] - ys[i - 2]
            let vx2 = xs[i + 2] - xs[i]
            let vy2 = ys[i + 2] - ys[i]
            let l1 = hypot(vx1, vy1)
            let l2 = hypot(vx2, vy2)
            if l1 > 1e-4 && l2 > 1e-4 {
                let cosA = (vx1 * vx2 + vy1 * vy2) / (l1 * l2)
                if cosA < cosThresh {
                    if hypot(xs[i] - cX[cX.count - 1], ys[i] - cY[cY.count - 1]) >= 0.45 {
                        cX.append(xs[i])
                        cY.append(ys[i])
                    }
                }
            }
        }
        let endX = xs[glideResampleN - 1]
        let endY = ys[glideResampleN - 1]
        if hypot(endX - cX[cX.count - 1], endY - cY[cY.count - 1]) > 1e-4 {
            cX.append(endX)
            cY.append(endY)
        }
        return (cX, cY)
    }

    public static func elasticKeyAlign(keyX: [Double], keyY: [Double], pathX: [Double], pathY: [Double]) -> Double {
        let kLen = keyX.count
        if kLen == 0 { return 10.0 }
        if kLen == 1 {
            var best = Double.infinity
            for j in 0..<glideResampleN {
                let d = hypot(keyX[0] - pathX[j], keyY[0] - pathY[j])
                if d < best { best = d }
            }
            return best
        }
        var prev = [Double](repeating: 0.0, count: glideResampleN)
        var cur = [Double](repeating: 0.0, count: glideResampleN)
        for j in 0..<glideResampleN {
            prev[j] = hypot(keyX[0] - pathX[j], keyY[0] - pathY[j]) + 0.35 * Double(j)
        }
        for k in 1..<kLen {
            let kx = keyX[k]
            let ky = keyY[k]
            var runningMin = prev[0]
            for j in 0..<glideResampleN {
                if prev[j] < runningMin { runningMin = prev[j] }
                cur[j] = runningMin + hypot(kx - pathX[j], ky - pathY[j])
            }
            swap(&prev, &cur)
        }
        let best = min(prev[glideResampleN - 1], prev[glideResampleN - 2] + 0.35)
        return best / Double(kLen)
    }

    public struct GlideTemplate: Sendable {
        public let roman: String
        public let word: String
        public let freq: Int
        public let isDirect: Bool
        public let startKey: Int
        public let endKey: Int
        public let keyX: [Double]
        public let keyY: [Double]
        public let ptsX: [Double]
        public let ptsY: [Double]
        public let normX: [Double]
        public let normY: [Double]
        public let pathLen: Double
    }

    public struct GlideHit: Equatable, Sendable {
        public let word: String
        public let score: Double
        public let roman: String
    }

    public final class GlideIndex: Sendable {
        private let layout: QwertyLayout
        private let buckets: [[GlideTemplate]]
        private let singleKey: [GlideTemplate]

        private init(layout: QwertyLayout, buckets: [[GlideTemplate]], singleKey: [GlideTemplate]) {
            self.layout = layout
            self.buckets = buckets
            self.singleKey = singleKey
        }

        public static func build(
            lex: TlmLexiconProtocol,
            direct: [String: [String]],
            layout: QwertyLayout = .standard,
            maxLexWords: Int = SpatialQwerty.glideMaxLexWords
        ) -> GlideIndex {
            var buckets = [[GlideTemplate]](repeating: [], count: 26 * 26)
            var singleKey: [GlideTemplate] = []
            var seen = Set<String>()
            seen.reserveCapacity(maxLexWords)

            func add(_ roman: String, _ word: String, _ freq: Int, _ isDirect: Bool) {
                let rl = String(roman.lowercased().unicodeScalars.filter { $0.value >= 0x61 && $0.value <= 0x7A })
                guard !rl.isEmpty else { return }
                let geom = dedupConsecutive(rl)
                guard !geom.isEmpty else { return }
                var kx: [Double] = []
                var ky: [Double] = []
                kx.reserveCapacity(geom.count)
                ky.reserveCapacity(geom.count)
                for ch in geom {
                    guard let pt = layout.keyCenterGrid(ch) else { return }
                    kx.append(pt.x)
                    ky.append(pt.y)
                }
                guard seen.insert("\(geom)\u{0}\(word)").inserted else { return }
                let utf8 = Array(geom.utf8)
                let startKey = Int(utf8[0] - UInt8(ascii: "a"))
                let endKey = Int(utf8[utf8.count - 1] - UInt8(ascii: "a"))
                let res = resamplePolyline(xs: kx, ys: ky)
                let (normX, normY) = normalizeShape(xs: res.xs, ys: res.ys)
                let tpl = GlideTemplate(
                    roman: rl,
                    word: word,
                    freq: freq,
                    isDirect: isDirect,
                    startKey: startKey,
                    endKey: endKey,
                    keyX: kx,
                    keyY: ky,
                    ptsX: res.xs,
                    ptsY: res.ys,
                    normX: normX,
                    normY: normY,
                    pathLen: res.totalLen
                )
                if utf8.count == 1 {
                    singleKey.append(tpl)
                } else {
                    buckets[startKey * 26 + endKey].append(tpl)
                }
            }

            // 1. Direct dictionary entries in deterministic sorted order.
            for rom in direct.keys.sorted() {
                guard !rom.isEmpty,
                      rom.unicodeScalars.allSatisfy({ ($0.value >= 0x41 && $0.value <= 0x5A) || ($0.value >= 0x61 && $0.value <= 0x7A) }),
                      let w0 = direct[rom]?.first,
                      !w0.contains(" ") else {
                    continue
                }
                let f0 = max(lex.frequency(of: w0) ?? 500, 500)
                add(rom, w0, f0, true)
            }

            // 2. Top-N lexicon words converted via deterministic devaToRoman.
            lex.forEachTopWords(limit: maxLexWords) { w, f in
                guard w.unicodeScalars.count >= 2 else { return }
                let rom = devaToRoman(w)
                if rom.count >= 2 {
                    add(rom, w, f, false)
                    if w.contains("व") && rom.contains("b") {
                        add(rom.replacingOccurrences(of: "b", with: "w"), w, f, false)
                    }
                    if w.contains("फ") && rom.contains("ph") {
                        add(rom.replacingOccurrences(of: "ph", with: "f"), w, f, false)
                    }
                }
            }

            return GlideIndex(layout: layout, buckets: buckets, singleKey: singleKey)
        }

        public func decodePath(
            _ path: [SpatialPoint],
            normalized: Bool = false,
            limit: Int = 6
        ) -> [GlideHit] {
            guard !path.isEmpty else { return [] }
            var gx: [Double] = []
            var gy: [Double] = []
            gx.reserveCapacity(path.count)
            gy.reserveCapacity(path.count)
            for pt in path {
                gx.append(layout.toGridX(pt.x, normalized: normalized))
                gy.append(layout.toGridY(pt.y, normalized: normalized))
            }
            let res = SpatialQwerty.resamplePolyline(xs: gx, ys: gy)
            let sx0 = res.xs[0]
            let sy0 = res.ys[0]
            let ex0 = res.xs[SpatialQwerty.glideResampleN - 1]
            let ey0 = res.ys[SpatialQwerty.glideResampleN - 1]

            let startKeys = layout.nearestKeys(x: sx0, y: sy0, normalized: false, sigmaX: 0.55, sigmaY: 0.65, maxKeys: 4, maxDist: 1.85)
            let endKeys = layout.nearestKeys(x: ex0, y: ey0, normalized: false, sigmaX: 0.55, sigmaY: 0.65, maxKeys: 4, maxDist: 1.85)
            guard !startKeys.isEmpty && !endKeys.isEmpty else { return [] }

            var cands: [GlideTemplate] = []
            cands.reserveCapacity(256)
            if res.totalLen < 0.75 {
                let top2 = startKeys.prefix(2).compactMap { $0.ch.asciiValue.map { Int($0 - UInt8(ascii: "a")) } }
                for tpl in singleKey where top2.contains(tpl.startKey) {
                    cands.append(tpl)
                }
            }
            for sk in startKeys {
                guard let sa = sk.ch.asciiValue else { continue }
                let si = Int(sa - UInt8(ascii: "a")) * 26
                for ek in endKeys {
                    guard let ea = ek.ch.asciiValue else { continue }
                    let ei = Int(ea - UInt8(ascii: "a"))
                    cands.append(contentsOf: buckets[si + ei])
                }
            }
            guard !cands.isEmpty else { return [] }

            let invN = 1.0 / Double(SpatialQwerty.glideResampleN)
            var stage1: [(s1: Double, tpl: GlideTemplate, dAnchor2: Double, locDist: Double, lenRatio: Double)] = []
            stage1.reserveCapacity(cands.count)
            for tpl in cands {
                let t0x = tpl.keyX[0]
                let t0y = tpl.keyY[0]
                let lastK = tpl.keyX.count - 1
                let t1x = tpl.keyX[lastK]
                let t1y = tpl.keyY[lastK]
                let dx0 = sx0 - t0x
                let dy0 = sy0 - t0y
                let dx1 = ex0 - t1x
                let dy1 = ey0 - t1y
                let dAnchor2 = dx0 * dx0 + dy0 * dy0 + dx1 * dx1 + dy1 * dy1
                var locSum = 0.0
                for i in 0..<SpatialQwerty.glideResampleN {
                    locSum += hypot(res.xs[i] - tpl.ptsX[i], res.ys[i] - tpl.ptsY[i])
                }
                let locDist = locSum * invN
                let denom = max(max(res.totalLen, tpl.pathLen), 1.0)
                let lenRatio = abs(res.totalLen - tpl.pathLen) / denom
                let s1 = -1.6 * dAnchor2
                    - 2.2 * locDist
                    - 3.5 * lenRatio
                    + 0.22 * log1p(Double(tpl.freq))
                    + (tpl.isDirect ? 0.6 : 0.0)
                stage1.append((s1, tpl, dAnchor2, locDist, lenRatio))
            }
            stage1.sort { a, b in
                a.s1 != b.s1 ? a.s1 > b.s1 : a.tpl.word < b.tpl.word
            }
            let topS1 = stage1.prefix(36)

            let (qNormX, qNormY) = SpatialQwerty.normalizeShape(xs: res.xs, ys: res.ys)
            let (cornX, cornY) = SpatialQwerty.detectCorners(xs: res.xs, ys: res.ys, cosThresh: 0.72)
            var bestByWord: [String: (Double, String)] = [:]
            bestByWord.reserveCapacity(topS1.count)

            for item in topS1 {
                let tpl = item.tpl
                let elDist = SpatialQwerty.elasticKeyAlign(keyX: tpl.keyX, keyY: tpl.keyY, pathX: res.xs, pathY: res.ys)
                let cornerDist: Double
                if cornX.isEmpty {
                    cornerDist = 0.0
                } else {
                    var cSum = 0.0
                    for ci in 0..<cornX.count {
                        let cx = cornX[ci]
                        let cy = cornY[ci]
                        var minD = Double.infinity
                        for ki in 0..<tpl.keyX.count {
                            let d = hypot(cx - tpl.keyX[ki], cy - tpl.keyY[ki])
                            if d < minD { minD = d }
                        }
                        cSum += minD
                    }
                    cornerDist = cSum / Double(cornX.count)
                }
                var shSum = 0.0
                for i in 0..<SpatialQwerty.glideResampleN {
                    shSum += hypot(qNormX[i] - tpl.normX[i], qNormY[i] - tpl.normY[i])
                }
                let shapeDist = shSum * invN

                let score = -1.8 * item.dAnchor2
                    - 1.9 * item.locDist
                    - 2.8 * elDist
                    - 2.0 * cornerDist
                    - 1.5 * shapeDist
                    - 3.4 * item.lenRatio
                    + 0.22 * log1p(Double(tpl.freq))
                    + (tpl.isDirect ? 0.75 : 0.0)

                if let prev = bestByWord[tpl.word] {
                    if score > prev.0 { bestByWord[tpl.word] = (score, tpl.roman) }
                } else {
                    bestByWord[tpl.word] = (score, tpl.roman)
                }
            }

            let ranked = bestByWord.map { GlideHit(word: $0.key, score: $0.value.0, roman: $0.value.1) }
                .sorted { a, b in
                    a.score != b.score ? a.score > b.score : a.word < b.word
                }
            return Array(ranked.prefix(max(1, limit)))
        }
    }
}
