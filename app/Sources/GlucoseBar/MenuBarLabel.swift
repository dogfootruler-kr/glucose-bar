import SwiftUI

/// Menu bar labels are drawn as templates (monochrome), so render a non-template image to keep the color.
@MainActor
enum MenuBarLabel {
    /// Everything the label shows, so it's only drawn again when one of these changes.
    struct Content: Equatable {
        var dot: Bool
        var grey: Bool
        var tint: Color
        var title: String
        var points: [Point]
        var scale: CGFloat
    }

    static func content(for store: GlucoseStore) -> Content {
        let d = UserDefaults.standard
        let grey = store.color == .secondary
        let dot = d.bool(forKey: "dotWhenInRange") && store.isInRange && !store.isStale
        return Content(
            dot: dot,
            grey: grey,
            tint: grey ? Color.black : store.color,
            title: dot ? "" : store.title,
            points: !dot && d.bool(forKey: "showSparkline") ? store.history(lastHours: Double(d.integer(forKey: "sparklineHours"))) : [],
            scale: NSScreen.main?.backingScaleFactor ?? 2)
    }

    static func image(for c: Content) -> NSImage {
        let tint = c.tint
        let content: AnyView
        if c.dot {
            content = AnyView(Circle().fill(tint).frame(width: 9, height: 9).padding(.horizontal, 2))
        } else {
            let points = c.points
            content = AnyView(HStack(spacing: 4) {
                if points.count > 1 {
                    Sparkline(points: points).stroke(tint.opacity(0.85), style: StrokeStyle(lineWidth: 1.4, lineCap: .round, lineJoin: .round))
                        .frame(width: 30, height: 13)
                }
                Text(c.title).font(.system(size: 13, weight: .medium)).monospacedDigit().foregroundStyle(tint)
            })
        }
        let renderer = ImageRenderer(content: content.frame(height: 18))
        renderer.scale = c.scale
        let image = renderer.nsImage ?? NSImage()
        image.isTemplate = c.grey
        return image
    }
}

struct Sparkline: Shape {
    let points: [Point]

    func path(in rect: CGRect) -> Path {
        guard let first = points.first, let last = points.last, last.timestamp > first.timestamp else { return Path() }
        let lo = Double(min(points.map(\.mgdl).min()!, 70)), hi = Double(max(points.map(\.mgdl).max()!, 180))
        let span = last.timestamp.timeIntervalSince(first.timestamp)
        var path = Path()
        for (i, p) in points.enumerated() {
            let pt = CGPoint(x: rect.minX + rect.width * p.timestamp.timeIntervalSince(first.timestamp) / span,
                             y: rect.maxY - rect.height * (Double(p.mgdl) - lo) / (hi - lo))
            i == 0 ? path.move(to: pt) : path.addLine(to: pt)
        }
        return path
    }
}
