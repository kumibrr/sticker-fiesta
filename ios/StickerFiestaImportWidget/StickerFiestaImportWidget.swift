import ActivityKit
import SwiftUI
import WidgetKit

@main
struct StickerFiestaImportWidget: Widget {
    var body: some WidgetConfiguration {
        ActivityConfiguration(for: ImportActivityAttributes.self) { context in
            VStack(alignment: .leading, spacing: 10) {
                HStack(spacing: 8) {
                    statusIcon(context.state)
                        .foregroundStyle(.green)
                    Text(context.state.title)
                        .font(.headline)
                        .lineLimit(2)
                }

                ImportProgressView(state: context.state)
            }
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding()
            .widgetURL(context.attributes.destination)
        } dynamicIsland: { context in
            DynamicIsland {
                DynamicIslandExpandedRegion(.leading) {
                    statusIcon(context.state)
                        .foregroundStyle(.green)
                }
                DynamicIslandExpandedRegion(.center) {
                    Text(context.state.title)
                        .font(.headline)
                        .lineLimit(1)
                }
                DynamicIslandExpandedRegion(.bottom) {
                    ImportProgressView(state: context.state)
                }
            } compactLeading: {
                statusIcon(context.state)
                    .foregroundStyle(.green)
            } compactTrailing: {
                Text("\(context.state.importedStickers)/\(context.state.totalStickers)")
                    .font(.caption.weight(.semibold))
                    .monospacedDigit()
                    .lineLimit(1)
                    .minimumScaleFactor(0.65)
                    .accessibilityLabel(Text(context.state.stickerSummary))
            } minimal: {
                ZStack {
                    Circle()
                        .strokeBorder(Color.green.opacity(0.3), lineWidth: 2)
                    Circle()
                        .trim(from: 0, to: context.state.progress)
                        .stroke(.green, style: StrokeStyle(lineWidth: 2, lineCap: .round))
                        .rotationEffect(.degrees(-90))
                        .padding(1)
                    statusIcon(context.state)
                        .font(.system(size: 9, weight: .semibold))
                        .foregroundStyle(.green)
                }
                .frame(width: 22, height: 22)
                .accessibilityElement(children: .ignore)
                .accessibilityLabel(Text(context.state.stickerSummary))
            }
            .keylineTint(.green)
            .widgetURL(context.attributes.destination)
        }
    }

    private func statusIcon(_ state: ImportActivityAttributes.ContentState) -> some View {
        Image(systemName: state.complete ? "checkmark" : "square.stack")
            .accessibilityHidden(true)
    }
}

private struct ImportProgressView: View {
    let state: ImportActivityAttributes.ContentState

    var body: some View {
        VStack(alignment: .leading, spacing: 6) {
            ZStack(alignment: .trailing) {
                GeometryReader { geo in
                    let clamped = min(max(Double(state.progress), 0), 1)
                    ZStack(alignment: .leading) {
                        Capsule()
                            .fill(Color.green.opacity(0.2))
                            .frame(height: 8)
                        Capsule()
                            .fill(
                                LinearGradient(
                                    colors: [Color(red: 0.486, green: 0.227, blue: 0.929), .green],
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
