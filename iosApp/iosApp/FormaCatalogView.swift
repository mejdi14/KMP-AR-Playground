import SharedLogic
import SwiftUI

enum FormaStyle {
    static let paper = Color(red: 250/255, green: 247/255, blue: 239/255)
    static let ink = Color(red: 33/255, green: 31/255, blue: 26/255)
    static let red = Color(red: 230/255, green: 55/255, blue: 22/255)
    static let muted = Color(red: 100/255, green: 95/255, blue: 86/255)
    static let linen = Color(red: 234/255, green: 229/255, blue: 218/255)
}

enum FormaAssets {
    static func url(_ id: String, extension suffix: String) -> URL? {
        let name = "forma_\(id)"
        return Bundle.main.url(forResource: name, withExtension: suffix)
            ?? Bundle.main.url(forResource: name, withExtension: suffix, subdirectory: "FormaAssets")
    }

    static let photos: [String: UIImage] = {
        var images = [String: UIImage]()
        for product in FormaCatalog.shared.products {
            if let url = url(product.id, extension: "jpg") {
                images[product.id] = UIImage(contentsOfFile: url.path)
            }
        }
        return images
    }()
}

struct FormaWordmark: View {
    var body: some View {
        (Text("Forma") + Text(".").foregroundColor(FormaStyle.red))
            .font(.system(size: 44, weight: .bold)).tracking(-2.8)
            .accessibilityLabel("Forma")
    }
}

private struct ProductPhoto: View {
    let product: FormaProduct

    var body: some View {
        Rectangle().fill(FormaStyle.linen)
            .aspectRatio(1, contentMode: .fit)
            .overlay {
                if let image = FormaAssets.photos[product.id] {
                    Image(uiImage: image).resizable().scaledToFit()
                } else {
                    Image(systemName: "photo").foregroundStyle(FormaStyle.muted)
                }
            }
            .accessibilityHidden(true)
    }
}

struct FormaChooser: View {
    let nightSphere: () -> Void
    let catalog: () -> Void
    let camera: () -> Void

    @Environment(\.dynamicTypeSize) private var typeSize
    private let products = FormaCatalog.shared.products

    var body: some View {
        GeometryReader { proxy in
            let wide = proxy.size.width >= 630 && proxy.size.width > proxy.size.height
            let layout = wide ? AnyLayout(HStackLayout(spacing: 32)) : AnyLayout(VStackLayout(spacing: 24))
            ScrollView {
                layout {
                    VStack(spacing: 20) {
                        ViewThatFits(in: .horizontal) {
                            HStack {
                                FormaWordmark()
                                Spacer()
                                sphereLink.fixedSize()
                            }
                            VStack(alignment: .leading) {
                                FormaWordmark()
                                sphereLink
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                        }
                        HStack(spacing: 6) {
                            ForEach(products, id: \.id) { ProductPhoto(product: $0) }
                        }
                    }
                    .frame(maxWidth: 470)

                    VStack(alignment: .leading, spacing: 12) {
                        Text("Choose a role").font(.largeTitle.bold()).tracking(-1.3)
                            .accessibilityAddTraits(.isHeader)
                        Text("Show a product on one phone. Use the other phone’s camera to see it in 3D.")
                            .foregroundStyle(FormaStyle.muted)
                            .padding(.bottom, 8)
                        role("Open catalog", phone: "Phone 1", icon: "rectangle.grid.1x2", action: catalog)
                        role("Start AR camera", phone: "Phone 2", icon: "viewfinder.circle", dark: true, action: camera)
                    }
                    .frame(maxWidth: 470)
                }
                .padding(22)
                .frame(maxWidth: .infinity, minHeight: proxy.size.height)
            }
        }
        .buttonStyle(.plain)
        .foregroundStyle(FormaStyle.ink)
        .background(FormaStyle.paper.ignoresSafeArea())
        .preferredColorScheme(.light)
    }

    private var sphereLink: some View {
        Button(action: nightSphere) {
            Label("Night Sphere", systemImage: "moon.stars.fill")
                .font(.subheadline.weight(.semibold))
                .padding(.horizontal, 12).frame(minHeight: 44)
                .background(FormaStyle.linen, in: Capsule())
        }
    }

    private func role(_ title: String, phone: String, icon: String, dark: Bool = false,
                      action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack(spacing: 14) {
                if !typeSize.isAccessibilitySize {
                    Image(systemName: icon).font(.title2).frame(width: 26)
                }
                VStack(alignment: .leading, spacing: 2) {
                    Text(phone).font(.subheadline).opacity(0.8)
                    Text(title).font(.title3.weight(.semibold))
                }
                Spacer(minLength: 0)
                Image(systemName: "chevron.right").font(.subheadline.bold())
            }
            .multilineTextAlignment(.leading)
            .padding(16)
            .foregroundStyle(dark ? FormaStyle.paper : FormaStyle.ink)
            .background(dark ? FormaStyle.ink : FormaStyle.linen, in: RoundedRectangle(cornerRadius: 16))
        }
        .accessibilityLabel("\(phone), \(title)")
    }
}

struct FormaCatalogView: View {
    let close: () -> Void
    @State private var selected: FormaProduct?
    @Environment(\.dynamicTypeSize) private var typeSize
    @ScaledMetric(relativeTo: .subheadline) private var cardWidth: CGFloat = 142
    @ScaledMetric(relativeTo: .body) private var choiceWidth: CGFloat = 86
    private let products = FormaCatalog.shared.products

    var body: some View {
        GeometryReader { proxy in
            let wide = proxy.size.width >= 540 && proxy.size.width > proxy.size.height
            if let product = selected {
                board(product, in: proxy.size, wide: wide)
                    .modifier(KeepBoardAwake())
            } else {
                collection(in: proxy.size, wide: wide)
            }
        }
        .buttonStyle(.plain)
        .foregroundStyle(FormaStyle.ink)
        .background(FormaStyle.paper.ignoresSafeArea())
        .preferredColorScheme(.light)
    }

    private var header: some View {
        HStack {
            if !typeSize.isAccessibilitySize { FormaWordmark().minimumScaleFactor(0.65).lineLimit(1) }
            Spacer(minLength: 8)
            Button {
                if selected != nil { selected = nil } else { close() }
            } label: {
                HStack(spacing: 6) {
                    Image(systemName: "chevron.left").foregroundStyle(FormaStyle.red)
                    Text(selected == nil ? "Back" : "Collection")
                }
                .font(.body.weight(.medium)).frame(minWidth: 44, minHeight: 44)
                .contentShape(Rectangle())
            }
            .layoutPriority(1)
        }
    }

    private func collection(in size: CGSize, wide: Bool) -> some View {
        let gap: CGFloat = 18
        let count = CGFloat(products.count)
        let available = size.width - 40
        let columnWidth = (min(available, 1040) - gap * (count - 1)) / count
        let columns = wide && !typeSize.isAccessibilitySize && columnWidth >= cardWidth
        let layout = columns ? AnyLayout(HStackLayout(alignment: .top, spacing: gap))
                             : AnyLayout(VStackLayout(spacing: 0))
        let rowWidth = min(available, 580)
        let stacked = columns || typeSize.isAccessibilitySize || rowWidth * 0.57 - 16 < cardWidth
        let rowLayout = stacked ? AnyLayout(VStackLayout(alignment: .leading, spacing: 10))
                                : AnyLayout(HStackLayout(spacing: 16))
        let side = columns ? min(columnWidth, size.height * 0.44)
                           : min(rowWidth * (stacked ? 0.9 : 0.43), 250)
        return ScrollView {
            VStack(alignment: .leading, spacing: 12) {
                header
                layout {
                    ForEach(products, id: \.id) { product in
                        VStack(spacing: 0) {
                            Divider()
                            rowLayout {
                                ProductPhoto(product: product).frame(width: side, height: side)
                                VStack(alignment: .leading, spacing: 4) {
                                    Text(product.name).font(.largeTitle.bold()).tracking(-1.2)
                                        .accessibilityAddTraits(.isHeader)
                                    Text(product.type).foregroundStyle(FormaStyle.muted)
                                    Button {
                                        selected = product
                                    } label: {
                                        HStack(spacing: 8) {
                                            Text("View in 3D")
                                            Image(systemName: "arrow.up.right").font(.caption.bold())
                                        }
                                        .font(.subheadline.bold())
                                        .padding(.horizontal, 14).padding(.vertical, 8)
                                        .frame(minHeight: 44)
                                        .foregroundStyle(FormaStyle.paper)
                                        .background(FormaStyle.ink, in: Capsule())
                                    }
                                    .padding(.top, 6)
                                    .accessibilityLabel("View in 3D, \(product.name)")
                                    .accessibilityIdentifier("forma.view.\(product.id)")
                                }
                            }
                            .frame(maxWidth: .infinity, alignment: .leading)
                            .padding(.vertical, 14)
                        }
                    }
                }
                Text("Choose a piece, then frame both black squares with Phone 2.")
                    .font(.subheadline).foregroundStyle(FormaStyle.muted)
            }
            .frame(maxWidth: columns ? 1040 : 580)
            .padding(.horizontal, 20).padding(.vertical, 10)
            .frame(maxWidth: .infinity)
        }
    }

    private func board(_ product: FormaProduct, in size: CGSize, wide: Bool) -> some View {
        // Keep all four corners visible even while the user scrolls enlarged controls.
        let side = max(0, wide ? min(size.height - 16, size.width * 0.51)
                               : min(size.width - 24, size.height * 0.54, 620))
        let maxWidth: CGFloat = wide ? 1120 : 620
        let gap: CGFloat = 22
        let controlWidth = min(size.width - 24, maxWidth) - (wide ? side + gap : 0)
        let layout = wide ? AnyLayout(HStackLayout(spacing: gap)) : AnyLayout(VStackLayout(spacing: 12))
        return layout {
            if !wide { header }
            ProductPhoto(product: product)
                .frame(width: side, height: side)
                .overlay { Markers(product: product) }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("\(product.name) photo with two tracking markers")
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    if wide { header }
                    VStack(alignment: .leading, spacing: 4) {
                        Text(product.name).font(.largeTitle.bold()).tracking(-1.3)
                            .accessibilityAddTraits(.isHeader)
                        Text(product.type)
                        HStack(spacing: 7) {
                            Circle().fill(swatch(product)).frame(width: 13, height: 13)
                            Text(product.finish).font(.subheadline)
                        }
                    }
                    choices(width: controlWidth)
                    Text("Lay this phone flat. Turn up the brightness and avoid glare. Frame both squares on Phone 2.")
                        .font(.subheadline).foregroundStyle(FormaStyle.muted)
                }
                .padding(.bottom, 8)
            }
        }
        .frame(maxWidth: maxWidth)
        .padding(.horizontal, 12).padding(.vertical, 8)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
    }

    private func choices(width: CGFloat) -> some View {
        let gap: CGFloat = 10
        let count: Int
        if typeSize.isAccessibilitySize || width < 2 * choiceWidth + gap {
            count = 1
        } else if width < CGFloat(products.count) * (choiceWidth + gap) - gap {
            count = 2
        } else {
            count = products.count
        }
        let columns = Array(repeating: GridItem(.flexible(), spacing: gap), count: count)
        return LazyVGrid(columns: columns, spacing: 6) {
            ForEach(products, id: \.id) { product in
                let current = product.id == selected?.id
                Button {
                    selected = product
                } label: {
                    VStack(spacing: 8) {
                        Rectangle().fill(current ? FormaStyle.red : FormaStyle.linen).frame(height: 3)
                        HStack(spacing: 6) {
                            if current { Image(systemName: "checkmark").font(.caption.bold()) }
                            Text(product.name).font(.body.weight(.semibold))
                        }
                    }
                    .frame(maxWidth: .infinity, minHeight: 48)
                    .contentShape(Rectangle())
                }
                .accessibilityLabel("Show \(product.name)")
                .accessibilityAddTraits(current ? .isSelected : [])
            }
        }
    }

    private func swatch(_ product: FormaProduct) -> Color {
        let rgb = UInt32(product.colorHex.dropFirst(), radix: 16) ?? 0
        return Color(red: Double(rgb >> 16) / 255, green: Double((rgb >> 8) & 255) / 255,
                     blue: Double(rgb & 255) / 255)
    }
}

private struct Markers: View {
    let product: FormaProduct
    @Environment(\.displayScale) private var scale

    var body: some View {
        Canvas { context, size in
            for marker in [product.topLeft, product.bottomRight] {
                // Round shared edges, never individual widths, so adjacent cells meet.
                func edge(_ index: Int32) -> CGFloat {
                    let fraction = marker.origin + Double(index) * marker.cellSize
                    return (fraction * size.width * scale).rounded() / scale
                }
                let n = marker.gridSize
                let side = edge(n) - edge(0)
                let white = CGRect(x: edge(0), y: edge(0), width: side, height: side)
                context.fill(Path(white), with: .color(.white), style: FillStyle(antialiased: false))
                var cells = Path()
                for row in 0..<n {
                    for col in 0..<n where marker.isBlack(column: col, row: row) {
                        cells.addRect(CGRect(x: edge(col), y: edge(row),
                                             width: edge(col + 1) - edge(col), height: edge(row + 1) - edge(row)))
                    }
                }
                context.fill(cells, with: .color(.black), style: FillStyle(antialiased: false))
            }
        }
        .allowsHitTesting(false)
    }
}

private struct KeepBoardAwake: ViewModifier {
    @Environment(\.scenePhase) private var phase
    @State private var previous: Bool?

    func body(content: Content) -> some View {
        content
            .onChange(of: phase, initial: true) { _, phase in
                if phase == .active {
                    if previous == nil { previous = UIApplication.shared.isIdleTimerDisabled }
                    UIApplication.shared.isIdleTimerDisabled = true
                } else {
                    restore()
                }
            }
            .onDisappear { restore() }
    }

    private func restore() {
        if let previous {
            UIApplication.shared.isIdleTimerDisabled = previous
            self.previous = nil
        }
    }
}
