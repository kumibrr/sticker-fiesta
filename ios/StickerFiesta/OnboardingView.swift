import SwiftUI
import StickerFiestaCore

struct OnboardingView: View {
    @ObservedObject var model: LibraryModel
    @Environment(\.openURL) private var openURL
    @State private var starting = false

    var body: some View {
        ZStack {
            LinearGradient(
                colors: [
                    Color(red: 0.996, green: 0.980, blue: 0.941),
                    Color(red: 0.976, green: 0.945, blue: 0.878),
                ],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
            .ignoresSafeArea()

            VStack(spacing: 28) {
                Spacer()

                VStack(spacing: 14) {
                    ZStack {
                        RoundedRectangle(cornerRadius: 28, style: .continuous)
                            .fill(
                                LinearGradient(
                                    colors: [
                                        Color(red: 1.0, green: 0.85, blue: 0.30),
                                        Color(red: 0.96, green: 0.72, blue: 0.16),
                                    ],
                                    startPoint: .topLeading,
                                    endPoint: .bottomTrailing
                                )
                            )
                            .frame(width: 96, height: 96)
                            .shadow(color: Color.black.opacity(0.12), radius: 14, y: 6)

                        Image(systemName: "party.popper.fill")
                            .font(.system(size: 42, weight: .bold))
                            .foregroundStyle(Color(red: 0.486, green: 0.227, blue: 0.929))
                    }

                    Text("Sticker Fiesta")
                        .font(.system(size: 32, weight: .bold, design: .rounded))
                        .foregroundStyle(Color(red: 0.18, green: 0.11, blue: 0.08))

                    Text("Sign in with a bot to sync stickers automatically.\nSend any sticker to the bot or paste a pack link — then export to WhatsApp or iMessage.")
                        .font(.subheadline)
                        .foregroundStyle(Color(red: 0.38, green: 0.30, blue: 0.25))
                        .multilineTextAlignment(.center)
                        .padding(.horizontal, 12)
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
                            .tint(Color(red: 0.486, green: 0.227, blue: 0.929))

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
                        .tint(Color(red: 0.486, green: 0.227, blue: 0.929))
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
                        .foregroundStyle(Color(red: 0.486, green: 0.227, blue: 0.929))
                }
                .padding(.bottom, 24)
            }
        }
    }

    private func upcomingBotBadge(title: String, icon: String) -> some View {
        HStack(spacing: 6) {
            Image(systemName: icon)
                .font(.caption)
            Text("\(title) · Soon")
                .font(.caption.weight(.medium))
        }
        .foregroundStyle(Color(red: 0.42, green: 0.34, blue: 0.29))
        .frame(maxWidth: .infinity)
        .padding(.vertical, 10)
        .background(Color.black.opacity(0.05), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }
}
