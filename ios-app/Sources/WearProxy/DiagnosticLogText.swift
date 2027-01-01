import Foundation

/// Complete retained app-log snapshot, independent of the capped UI list.
/// Keep diagnostic context, but scrub credential fields before any export.
public enum DiagnosticLogText {
    private static let rules: [(NSRegularExpression, String)] = [
        (#"(?i)\b(?:proxy-)?authorization["']?\s*[:=]\s*["']?\s*(?:Bearer|Basic|Digest)\s+[^\r\n"']+"#, "Authorization: [redacted]"),
        (#"(?i)\b(?:set-)?cookie["']?\s*[:=][^\r\n]+"#, "Cookie: [redacted]"),
        (#"(?i)(\b(?:(?:(?:access|refresh|id|pairing)[_-]?)?token|api[_-]?key|password|passwd|(?:client[_-]?)?secret|pin)["']?\s*[:=]\s*)(?:"[^"\r\n]*"|'[^'\r\n]*'|[^\s&,;]+)"#, "$1[redacted]"),
        (#"(?i)(https?://)[^/\s:@]+:[^/\s@]+@"#, "$1[redacted]@")
    ].compactMap { pattern, replacement in
        guard let expression = try? NSRegularExpression(pattern: pattern) else { return nil }
        return (expression, replacement)
    }

    public static func render(_ lines: [String], secrets: [String] = []) -> String {
        guard !lines.isEmpty else { return "" }
        let knownSecrets = secrets.filter { !$0.isEmpty }
        return lines.map { line in
            let scrubbed = rules.reduce(line) { text, rule in
                rule.0.stringByReplacingMatches(
                    in: text, range: NSRange(text.startIndex..<text.endIndex, in: text), withTemplate: rule.1
                )
            }
            return knownSecrets.reduce(scrubbed) { text, secret in
                text.replacingOccurrences(of: secret, with: "[redacted]")
            }
        }.joined(separator: "\n") + "\n"
    }
}
