import Foundation

public enum SharedPackLink {
    // Match at a text delimiter so query values in unrelated links stay inside the original URL.
    private static let candidate = try! NSRegularExpression(
        pattern: #"(?:^|[\s<\[({"'“‘])((?:https?://|tg://|matrix:!|[a-z0-9-]+(?:\.[a-z0-9-]+)+/)[^\s<>\[\]{}()"'“”‘’,…]+)"#,
        options: .caseInsensitive
    )
    private static let discord = try! NSRegularExpression(
        pattern: #"^(?:https://)?(?:(?:ptb|canary)\.)?discord\.com/channels/[1-9][0-9]{0,19}(?:/[1-9][0-9]{0,19}){0,2}/?$"#,
        options: .caseInsensitive
    )
    private static let signal = try! NSRegularExpression(
        pattern: #"^https://signal\.art/addstickers/?(?:#\S*)?$"#,
        options: .caseInsensitive
    )
    private static let punctuation = CharacterSet(charactersIn: ".!;:")

    public static func reference(from text: String, for source: String) throws -> String {
        let value = text.trimmingCharacters(in: .whitespacesAndNewlines)
        if value.rangeOfCharacter(from: .whitespacesAndNewlines) == nil,
           let provider = provider(for: value) {
            try requireSource(source, for: provider)
            return value
        }

        var selected: (link: String, provider: Provider)?
        for match in candidate.matches(in: value, range: NSRange(value.startIndex..<value.endIndex, in: value)) {
            guard let span = Range(match.range(at: 1), in: value) else { continue }
            let link = value[span].trimmingCharacters(in: punctuation)
            guard let provider = provider(for: link) else { continue }
            guard selected == nil else {
                throw StickerFiestaError.failure("Enter one sticker pack link at a time.")
            }
            selected = (link, provider)
        }
        guard let selected else { return value }
        try requireSource(source, for: selected.provider)
        // A direct Matrix reference can contain an unescaped space in its pack key.
        if source == "matrix" && value.hasPrefix("matrix:!") { return value }
        return selected.link
    }

    private typealias Provider = (id: String, name: String)

    private static func requireSource(_ source: String, for provider: Provider) throws {
        guard source == provider.id else {
            throw StickerFiestaError.failure("Choose \(provider.name) as the source for this pack link.")
        }
    }

    private static func provider(for link: String) -> Provider? {
        if WhatsAppPackClient.isWhatsAppLink(link) { return ("whatsapp", "WhatsApp") }
        if SetLink.name(fromLink: link) != nil { return ("telegram", "Telegram") }
        if link.hasPrefix("matrix:!") && link.count > "matrix:!".count { return ("matrix", "Matrix") }
        let range = NSRange(link.startIndex..<link.endIndex, in: link)
        if discord.firstMatch(in: link, range: range) != nil { return ("discord", "Discord") }
        if signal.firstMatch(in: link, range: range) != nil { return ("signal", "Signal") }
        return nil
    }
}
