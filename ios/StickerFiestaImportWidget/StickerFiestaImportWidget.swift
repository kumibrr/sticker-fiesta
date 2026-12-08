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
            ProgressView(value: Double(state.progress))
                .tint(.green)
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
    }

    private var partSummary: some View {
        Text(state.complete ? "Import complete" : "\(state.importedParts) of \(state.totalParts) parts")
            .font(.caption)
            .foregroundStyle(.secondary)
            .monospacedDigit()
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
