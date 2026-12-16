import AppKit

// Generate a native macOS icon set for the dual-mode build from the five wispr bars.
let directory = URL(fileURLWithPath: CommandLine.arguments[1], isDirectory: true)
try FileManager.default.createDirectory(at: directory, withIntermediateDirectories: true)
for points in [16, 32, 128, 256, 512] {
    for scale in [1, 2] {
        let pixels = points * scale
        let image = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: pixels, pixelsHigh: pixels,
                                     bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false,
                                     colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0)!
        NSGraphicsContext.saveGraphicsState()
        let context = NSGraphicsContext(bitmapImageRep: image)!
        NSGraphicsContext.current = context
        let unit = CGFloat(pixels) / 108
        context.cgContext.scaleBy(x: unit, y: unit)
        context.cgContext.clear(CGRect(x: 0, y: 0, width: 108, height: 108))
        NSColor(srgbRed: 9/255, green: 13/255, blue: 28/255, alpha: 1).setFill()
        NSBezierPath(roundedRect: NSRect(x: 9, y: 9, width: 90, height: 90), xRadius: 21, yRadius: 21).fill()
        let mint = NSColor(srgbRed: 141/255, green: 1, blue: 226/255, alpha: 1)
        let sky = NSColor(srgbRed: 90/255, green: 228/255, blue: 1, alpha: 1)
        let lilac = NSColor(srgbRed: 152/255, green: 175/255, blue: 1, alpha: 1)
        let heights: [CGFloat] = [18.5, 34.5, 52.5, 32.5, 18.5]
        for (index, color) in [mint, mint, sky, lilac, lilac].enumerated() {
            color.setFill()
            let height = heights[index]
            let bar = NSRect(x: 27.75 + CGFloat(index) * 11.5, y: 54 - height / 2, width: 6.5, height: height)
            NSBezierPath(roundedRect: bar, xRadius: 3.25, yRadius: 3.25).fill()
        }
        NSGraphicsContext.restoreGraphicsState()
        let suffix = scale == 2 ? "@2x" : ""
        let file = directory.appendingPathComponent("icon_\(points)x\(points)\(suffix).png")
        try image.representation(using: .png, properties: [:])!.write(to: file)
    }
}
