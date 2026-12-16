#if WISPR_TALK && canImport(LiveKit)
import SwiftUI

extension Color {
    init(wispr rgb: Int) {
        self.init(.sRGB, red: Double(rgb >> 16 & 255) / 255, green: Double(rgb >> 8 & 255) / 255,
                  blue: Double(rgb & 255) / 255, opacity: 1)
    }
}

private struct Look {
    let colors: [Int]
    let radius, speed, veil: Double

    static func forPhase(_ phase: TalkSession.Phase) -> Look {
        switch phase {
        case .idle:
            return Look(colors: [0x67FFE2, 0x37DED9, 0x299BFF, 0x886AFF], radius: 0.96, speed: 0, veil: 0.82)
        case .joining, .waiting:
            return Look(colors: [0x8EEAE4, 0x83CFFF, 0x687DF5, 0x6874CB], radius: 0.76, speed: 1.05, veil: 0.30)
        case .listening:
            return Look(colors: [0x62FFD5, 0x15F4DE, 0x109FFF, 0x766BFF], radius: 0.96, speed: 0.53, veil: 1)
        case .thinking:
            return Look(colors: [0xFFAADC, 0xCA8AFF, 0x715DFF, 0x448DFF], radius: 0.86, speed: 1.45, veil: 0.12)
        case .speaking:
            return Look(colors: [0xFFE7AA, 0xFF9952, 0xFF607D, 0xB34CFF], radius: 0.94, speed: 0.86, veil: 0.68)
        case .muted, .ending:
            return Look(colors: [0x97AEC7, 0x6893AA, 0x495C75, 0x677090], radius: 0.75, speed: 0, veil: 0.18)
        }
    }

    func blend(to target: Look, fraction: Double) -> Look {
        if fraction >= 1 { return target }
        let t = fraction * fraction * (3 - 2 * fraction)
        func mix(_ a: Double, _ b: Double) -> Double { a + (b - a) * t }
        let palette = zip(colors, target.colors).map { a, b -> Int in
            var rgb = 0
            for shift in [0, 8, 16] {
                rgb |= Int(mix(Double(a >> shift & 255), Double(b >> shift & 255))) << shift
            }
            return rgb
        }
        return Look(colors: palette, radius: mix(radius, target.radius),
                    speed: mix(speed, target.speed), veil: mix(veil, target.veil))
    }
}

@MainActor
struct VoiceOrb: View {
    let phase: TalkSession.Phase
    let level: () -> Double
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var image = OrbFrame()

    var body: some View {
        let snapshot = image
        Canvas(rendersAsynchronously: true) { context, size in
            snapshot.draw(&context, size: size)
        }
        .task(id: (reduceMotion ? "static" : "moving") + phase.rawValue) {
            let start = image.look
            let target = Look.forPhase(phase)
            var frame = image
            var previous = ProcessInfo.processInfo.systemUptime
            var elapsed = 0.0
            while !Task.isCancelled {
                let now = ProcessInfo.processInfo.systemUptime
                let dt = reduceMotion ? 0 : min(0.08, now - previous)
                previous = now
                elapsed += dt
                let fraction = reduceMotion || (start.speed == 0 && target.speed == 0) ? 1 : elapsed / 0.34
                frame.look = start.blend(to: target, fraction: fraction)
                let settled = reduceMotion || (target.speed == 0 && fraction >= 1)
                let input = reduceMotion || target.speed == 0 ? 0 : level()
                let tau = input > frame.energy ? 0.045 : 0.19
                frame.energy += (input - frame.energy) * (1 - exp(-dt / tau))
                if settled { frame.energy = 0 }
                frame.time += dt * (frame.look.speed + 0.93 * frame.energy)
                image = frame
                if settled { return }
                try? await Task.sleep(nanoseconds: 33_333_333)
            }
        }
    }
}

// Canvas renders a single immutable snapshot. The room stays on the main actor.
private struct OrbFrame {
    var look = Look.forPhase(.idle)
    var time = 0.0
    var energy = 0.0
    static let circle: [(Double, Double)] = (0..<120).map {
        let angle = Double($0) * Double.pi / 60
        return (sin(angle), cos(angle))
    }

    func draw(_ ctx: inout GraphicsContext, size: CGSize) {
        let unit = min(size.width, size.height) * 0.39 * (look.radius + 0.115 * energy)
        ctx.translateBy(x: size.width / 2, y: size.height / 2)
        ctx.scaleBy(x: unit, y: unit)
        ctx.blendMode = .plusLighter
        let colors = look.colors.map { Color(wispr: $0) }
        func glow(_ x: Double, _ y: Double, _ r: Double, _ color: Color) {
            let disk = CGRect(x: x-r, y: y-r, width: 2*r, height: 2*r)
            let fade = Gradient(colors: [color, color.opacity(0)])
            ctx.fill(Path(ellipseIn: disk), with: .radialGradient(fade, center: CGPoint(x: x, y: y),
                                                                 startRadius: 0, endRadius: r))
        }
        glow(-0.26, -0.33, 1.06, colors[0].opacity(0.235))
        glow(0.10, 0.30, 0.97, colors[2].opacity(0.314))
        let gradient = Gradient(stops: [
            .init(color: colors[0], location: 0), .init(color: colors[1], location: 0.27),
            .init(color: colors[2], location: 0.68), .init(color: colors[3], location: 1)
        ])
        let light = GraphicsContext.Shading.linearGradient(gradient, startPoint: CGPoint(x: -0.62, y: -0.69),
                                                           endPoint: CGPoint(x: 0.62, y: 0.69))
        ctx.rotate(by: .radians(0.45 + time * 0.19))
        mesh(&ctx, light: light, sphere: true, rows: 84)
        mesh(&ctx, light: light, sphere: false, rows: 56)
    }

    // Rippling lines of latitude and a ribbon folding around the same axis.
    private func mesh(_ ctx: inout GraphicsContext, light: GraphicsContext.Shading, sphere: Bool, rows: Int) {
        let tilt = 0.76 + 0.25 * sin(time * 0.71)
        let ct = cos(tilt), st = sin(tilt)
        let gain = sphere ? look.veil : 0.88
        let circle = Self.circle
        for row in 0...rows {
            let q = 2 * Double(row) / Double(rows) - 1
            let h = 1 - q * q
            let phase = q * 2.7 + time
            let a = phase + (sphere ? 0 : 0.7)
            let b = q * -1.35 - time * 0.66
            let c1 = cos(phase), s1 = sin(phase)
            let c2 = cos(a), s2 = sin(a)
            let c3 = cos(b), s3 = sin(b)
            var path = Path()
            for j in circle.indices {
                let (x, y) = circle[j]
                let (x2, y2) = circle[(2 * j) % circle.count]
                let (x3, y3) = circle[(3 * j) % circle.count]
                let wave = x2 * c2 + y2 * s2
                let fold = y3 * c3 - x3 * s3
                let point: CGPoint
                if sphere {
                    let latitude = q * 1.49 + h * ((0.62 + 0.20 * energy) * wave + 0.1 * fold)
                    let r = 0.945 + (0.024 + 0.062 * energy) * (x3 * c1 + y3 * s1) * h
                    let ring = cos(latitude) * r
                    point = CGPoint(x: x * ring, y: y * ring * st + sin(latitude) * r * ct)
                } else {
                    let r = 0.69 + (0.14 + 0.083 * energy) * wave + 0.112 * fold + 0.066 * q
                    point = CGPoint(x: x * r + 0.104 * (y * c1 - x * s1),
                                    y: y * r + 0.1 * (x2 * c3 + y2 * s3))
                }
                if j == 0 { path.move(to: point) } else { path.addLine(to: point) }
            }
            path.closeSubpath()
            if row % 3 == 0 {
                ctx.opacity = 0.057 * gain
                ctx.stroke(path, with: light, lineWidth: 0.024)
            }
            ctx.opacity = (row % 11 == 0 ? 0.73 : 0.32) * (0.35 + 0.65 * h) * gain
            ctx.stroke(path, with: light, lineWidth: 0.0035)
        }
    }
}
#endif
