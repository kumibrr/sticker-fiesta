import ActivityKit
import SwiftUI
import WidgetKit

@main
struct StickerFiestaImportWidget: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: ImportActivityAttributes.self) { context in
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 10) {
                    packIcon(context.attributes, state: context.state, size: 32)
                    Text(context.state.title)
                        .font(.headline)
                        .lineLimit(1)
                    Spacer(minLength: 4)
                    if !context.state.complete {
                        HStack(spacing: 3) {
                            Text("Tap to continue")
                            Image(systemName: "arrow.right")
                        }
                        .font(.caption.weight(.medium))
                        .foregroundStyle(.secondary)
                        .lineLimit(1)
                    }
                }

                ImportProgressView(
                    state: context.state,
                    sourceColor: providerBrandColor(context.attributes.sourceProvider),
                    targetColor: providerBrandColor(context.attributes.targetProvider),
                    opaqueTrack: true
                )
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding()
            .widgetURL(context.attributes.nextDestination ?? context.attributes.destination)
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.bottom) {
                    VStack(spacing: 10) {
                        HStack(alignment: .center, spacing: 12) {
                            packIcon(context.attributes, state: context.state, size: 38)
                            VStack(alignment: .leading, spacing: 6) {
                                ImportProgressBar(
                                    state: context.state,
                                    sourceColor: providerBrandColor(context.attributes.sourceProvider),
                                    targetColor: providerBrandColor(context.attributes.targetProvider)
                                )
                                HStack(alignment: .firstTextBaseline, spacing: 6) {
                                    Text(context.state.complete ? "Import complete!" : "\(context.state.importedParts) of \(context.state.totalParts) parts")
                                        .font(.subheadline.weight(.semibold))
                                        .foregroundStyle(context.state.complete ? providerBrandColor(context.attributes.targetProvider) : .primary)
                                        .monospacedDigit()
                                        .lineLimit(1)
                                        .contentTransition(.numericText())
                                        .animation(.easeInOut(duration: 0.25), value: context.state.importedParts)
                                    Spacer(minLength: 4)
                                    if !context.state.complete {
                                        HStack(spacing: 3) {
                                            Text("Tap to continue")
                                            Image(systemName: "arrow.right")
                                        }
                                        .font(.caption2.weight(.medium))
                                        .foregroundStyle(.secondary)
                                        .lineLimit(1)
                                        .minimumScaleFactor(0.8)
                                    }
                                }
                            }
                            .frame(maxWidth: .infinity)
                        }

                        HStack(spacing: 10) {
                        if let retryURL = context.attributes.retryDestination {
                            Link(destination: retryURL) {
                                Label("Retry", systemImage: "arrow.counterclockwise")
                                    .font(.subheadline.weight(.semibold))
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 8)
                                    .background(Color.white.opacity(0.16), in: Capsule())
                                    .foregroundStyle(.white)
                            }
                        }
                        if let appURL = context.attributes.destination {
                            Link(destination: appURL) {
                                Label("Open Sticker Fiesta", systemImage: "arrow.up.forward.app")
                                    .font(.subheadline.weight(.semibold))
                                    .lineLimit(1)
                                    .minimumScaleFactor(0.8)
                                    .frame(maxWidth: .infinity)
                                    .padding(.vertical, 8)
                                    .padding(.horizontal, 6)
                                    .background(Color.green, in: Capsule())
                                    .foregroundStyle(.white)
                            }
                        }
                    }
                    }
                    .padding(.horizontal, 4)
                }
            } compactLeading: {
                packIcon(context.attributes, state: context.state, size: 22)
            } compactTrailing: {
                CircularProgressArrow(
                    progress: context.state.progress,
                    complete: context.state.complete,
                    sourceColor: providerBrandColor(context.attributes.sourceProvider),
                    targetColor: providerBrandColor(context.attributes.targetProvider)
                )
                    .padding(.leading, 3)
                    .padding(.trailing, 1)
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(Text(context.state.stickerSummary))
            } minimal: {
                CircularProgressArrow(
                    progress: context.state.progress,
                    complete: context.state.complete,
                    sourceColor: providerBrandColor(context.attributes.sourceProvider),
                    targetColor: providerBrandColor(context.attributes.targetProvider)
                )
                    .accessibilityElement(children: .ignore)
                    .accessibilityLabel(Text(context.state.stickerSummary))
            }
            .keylineTint(.green)
            .widgetURL(context.attributes.nextDestination ?? context.attributes.destination)
        }
    }

    @ViewBuilder
    private func packIcon(_ attributes: ImportActivityAttributes, state: ImportActivityAttributes.ContentState, size: CGFloat) -> some View {
        if let data = attributes.iconData, let uiImage = UIImage(data: data) {
            Image(uiImage: uiImage)
                .resizable()
                .scaledToFit()
                .frame(width: size, height: size)
                .accessibilityHidden(true)
        } else {
            statusIcon(state)
                .foregroundStyle(.green)
                .frame(width: size, height: size)
        }
    }

    private func statusIcon(_ state: ImportActivityAttributes.ContentState) -> some View {
        Image(systemName: state.complete ? "checkmark" : "square.stack")
            .accessibilityHidden(true)
    }
}

private func providerBrandColor(_ provider: String) -> Color {
    switch provider.trimmingCharacters(in: .whitespacesAndNewlines).lowercased() {
    case "telegram":
        return Color(red: 0.165, green: 0.671, blue: 0.933) // #2AABEE
    case "whatsapp":
        return Color(red: 0.145, green: 0.827, blue: 0.400) // #25D366
    case "signal":
        return Color(red: 0.227, green: 0.463, blue: 0.941) // #3A76F0
    case "discord":
        return Color(red: 0.345, green: 0.396, blue: 0.949) // #5865F2
    case "messages", "apple messages", "imessage":
        return Color(red: 0.204, green: 0.780, blue: 0.349) // #34C759
    default:
        return Color(red: 0.486, green: 0.227, blue: 0.929) // Fiesta Purple
    }
}

private struct CircularProgressArrow: View {
    let progress: CGFloat
    let complete: Bool
    let sourceColor: Color
    let targetColor: Color

    var body: some View {
        let clamped = min(max(progress, 0.04), 1)
        let capBuffer = 10.0 / 360.0
        let endLocation = min(1.0, capBuffer + Double(clamped))
        let stops: [Gradient.Stop] = [
            .init(color: sourceColor, location: 0.0),
            .init(color: sourceColor, location: capBuffer),
            .init(color: targetColor, location: endLocation),
            .init(color: targetColor, location: 1.0),
        ]

        ZStack {
            Circle()
                .stroke(targetColor.opacity(0.26), lineWidth: 2.2)
            Circle()
                .trim(from: 0, to: clamped)
                .stroke(
                    AngularGradient(
                        gradient: Gradient(stops: stops),
                        center: .center,
                        startAngle: .degrees(-10),
                        endAngle: .degrees(350)
                    ),
                    style: StrokeStyle(lineWidth: 2.2, lineCap: .round)
                )
                .rotationEffect(.degrees(-90))
            Image(systemName: complete ? "checkmark" : "arrow.right")
                .font(.system(size: 9, weight: .bold))
                .foregroundStyle(targetColor)
        }
        .padding(1.5)
        .frame(width: 24, height: 24)
    }
}

private struct ImportProgressBar: View {
    let state: ImportActivityAttributes.ContentState
    let sourceColor: Color
    let targetColor: Color
    var opaqueTrack: Bool = false

    var body: some View {
        ZStack(alignment: .trailing) {
            GeometryReader { geo in
                let clamped = min(max(Double(state.progress), 0), 1)
                ZStack(alignment: .leading) {
                    Capsule()
                        .fill(opaqueTrack ? Color(white: 0.22) : targetColor.opacity(0.2))
                        .frame(height: 8)
                    Capsule()
                        .fill(
                            LinearGradient(
                                colors: [sourceColor, targetColor],
                                startPoint: .leading,
                                endPoint: .trailing
                            )
                        )
                        .frame(width: max(8, geo.size.width * clamped), height: 8)
                        .animation(.easeInOut(duration: 0.35), value: clamped)
                }
            }
            .frame(height: 8)

            if state.complete {
                ConfettiBurst()
                    .offset(x: 4)
                    .transition(.scale.combined(with: .opacity))
            }
        }
        .animation(.spring(response: 0.45, dampingFraction: 0.65), value: state.complete)
        .accessibilityHidden(true)
    }
}

private struct ImportProgressView: View {
    let state: ImportActivityAttributes.ContentState
    let sourceColor: Color
    let targetColor: Color
    var opaqueTrack: Bool = false

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ImportProgressBar(state: state, sourceColor: sourceColor, targetColor: targetColor, opaqueTrack: opaqueTrack)

            ViewThatFits(in: .horizontal) {
                HStack(alignment: .firstTextBaseline) {
                    stickerSummary
                    Spacer(minLength: 8)
                    partSummary
                }
                VStack(alignment: .leading, spacing: 2) {
                    stickerSummary
                    partSummary
                }
            }
            .accessibilityElement(children: .combine)
        }
    }

    private var stickerSummary: some View {
        Text(state.stickerSummary)
            .font(.subheadline.weight(.semibold))
            .monospacedDigit()
            .contentTransition(.numericText())
            .animation(.easeInOut(duration: 0.25), value: state.importedStickers)
    }

    private var partSummary: some View {
        Text(state.complete ? "Import complete!" : "\(state.importedParts) of \(state.totalParts) parts")
            .font(.caption)
            .foregroundStyle(state.complete ? .green : .secondary)
            .monospacedDigit()
            .contentTransition(.numericText())
            .animation(.easeInOut(duration: 0.25), value: state.importedParts)
    }
}

private struct ConfettiBurst: View {
    private let particles: [(dx: CGFloat, dy: CGFloat, color: Color, size: CGFloat)] = [
        (-10, -14, Color(red: 0.486, green: 0.227, blue: 0.929), 5),
        (-2, -18, Color(red: 1.0, green: 0.78, blue: 0.16), 6),
        (8, -13, Color(red: 0.96, green: 0.38, blue: 0.58), 5),
        (-12, 12, Color(red: 0.16, green: 0.78, blue: 0.48), 5),
        (2, 15, Color(red: 0.20, green: 0.68, blue: 0.98), 6),
        (10, 9, Color(red: 1.0, green: 0.55, blue: 0.20), 4),
    ]

    var body: some View {
        ZStack {
            ForEach(particles.indices, id: \.self) { index in
                let p = particles[index]
                Circle()
                    .fill(p.color)
                    .frame(width: p.size, height: p.size)
                    .offset(x: p.dx, y: p.dy)
            }
        }
        .frame(width: 1, height: 1)
        .allowsHitTesting(false)
    }
}

private extension ImportActivityAttributes.ContentState {
    var complete: Bool {
        totalStickers > 0 && importedStickers == totalStickers
    }

    var progress: CGFloat {
        guard totalStickers > 0 else { return 0 }
        return min(1, max(0, CGFloat(importedStickers) / CGFloat(totalStickers)))
    }

    var stickerSummary: LocalizedStringKey {
        "\(importedStickers) of \(totalStickers) stickers added"
    }
}
