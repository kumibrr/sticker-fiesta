import SwiftUI
import StickerFiestaCore

struct OnboardingView: View {
    @ObservedObject var model: LibraryModel
    @Environment(\.openURL) private var openURL
    @State private var starting = false

    var body: some View {
        GeometryReader { geometry in
            ScrollView {
                VStack(spacing: 28) {
                    Spacer(minLength: 0)

                    VStack(spacing: 14) {
                        FiestaMascot()
                        Text("Sticker Fiesta")
                            .font(.largeTitle.bold())
                            .foregroundStyle(accentInk)
                        Text("Send stickers to the Telegram bot to sync them automatically, then share your packs in WhatsApp or iMessage.")
                            .font(.body)
                            .foregroundStyle(.secondary)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 32)
                    }

                    VStack(spacing: 12) {
                        if let pending = model.pendingLogin {
                            VStack(spacing: 10) {
                                ProgressView()
                                Text("Waiting for Telegram confirmation…")
                                    .font(.subheadline.weight(.semibold))
                                Button {
                                    openURL(pending.botURL)
                                } label: {
                                    Label("Open @\(pending.botUsername) in Telegram", systemImage: "paperplane.fill")
                                        .font(.headline)
                                        .frame(maxWidth: .infinity)
                                        .padding(.vertical, 14)
                                }
                                .buttonStyle(.borderedProminent)
                                .tint(fiestaPurple)

                                Button("Cancel", role: .cancel) {
                                    model.cancelTelegramSignIn()
                                }
                                .font(.subheadline)
                            }
                            .padding(16)
                            .background(.ultraThinMaterial, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                        } else {
                            Button {
                                starting = true
                                Task {
                                    let botURL = await model.startTelegramSignIn(serverInput: model.serverAddress) {
                                        model.dismissOnboarding()
                                        Task { await model.syncBotPacks() }
                                    }
                                    starting = false
                                    if let url = botURL {
                                        openURL(url)
                                    }
                                }
                            } label: {
                                HStack(spacing: 10) {
                                    if starting {
                                        ProgressView().tint(.white)
                                    } else {
                                        Image(systemName: "paperplane.fill")
                                    }
                                    Text("Continue with Telegram")
                                        .font(.headline)
                                }
                                .frame(maxWidth: .infinity)
                                .padding(.vertical, 15)
                            }
                            .buttonStyle(.borderedProminent)
                            .tint(fiestaPurple)
                            .clipShape(RoundedRectangle(cornerRadius: 16, style: .continuous))
                            .disabled(starting)

                            HStack(spacing: 10) {
                                upcomingBotBadge(title: "WhatsApp Bot", icon: "message.fill")
                                upcomingBotBadge(title: "Signal Bot", icon: "bubble.left.and.bubble.right.fill")
                            }
                        }

                        if let error = model.errorMessage, !error.isEmpty {
                            Text(error)
                                .font(.footnote)
                                .foregroundStyle(.red)
                                .multilineTextAlignment(.center)
                        }
                    }
                    .padding(.horizontal, 24)

                    Spacer()

                    Button {
                        model.dismissOnboarding()
                    } label: {
                        Text("Skip for now — paste a link instead")
                            .font(.subheadline.weight(.medium))
                            .foregroundStyle(accentInk)
                    }
                    .padding(.bottom, 24)
                }
                .frame(maxWidth: 480, minHeight: geometry.size.height)
                .frame(maxWidth: .infinity)
            }
            .scrollBounceBehavior(.basedOnSize)
        }
        .background(fiestaCanvas.ignoresSafeArea())
        .fontDesign(.rounded)
    }

    private func upcomingBotBadge(title: String, icon: String) -> some View {
        HStack(spacing: 6) {
            Image(systemName: icon)
                .font(.caption)
            Text("\(title) · Soon")
                .font(.caption.weight(.medium))
        }
        .foregroundStyle(.secondary)
        .frame(maxWidth: .infinity)
        .padding(.vertical, 10)
        .background(fiestaTile, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }
}
