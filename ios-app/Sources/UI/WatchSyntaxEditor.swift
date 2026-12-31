import SwiftUI
import UIKit

/// Apply colors to the text storage without replacing the edited string,
/// moving the selection, or interrupting marked text from the keyboard.
@MainActor
struct WatchSyntaxEditor: UIViewRepresentable {
    @Binding var text: String
    let name: String
    @Environment(\.isEnabled) private var enabled

    func makeCoordinator() -> Coordinator { Coordinator(text: $text, name: name) }

    func makeUIView(context: Context) -> UITextView {
        let view = UITextView()
        view.delegate = context.coordinator
        view.font = UIFont.monospacedSystemFont(ofSize: UIFont.preferredFont(forTextStyle: .body).pointSize,
                                                weight: .regular)
        view.adjustsFontForContentSizeCategory = true
        view.autocorrectionType = .no
        view.autocapitalizationType = .none
        view.smartDashesType = .no
        view.smartQuotesType = .no
        view.smartInsertDeleteType = .no
        view.spellCheckingType = .no
        view.backgroundColor = .secondarySystemGroupedBackground
        view.textContainer.lineFragmentPadding = 0
        view.textContainerInset = UIEdgeInsets(top: 16, left: 16, bottom: 16, right: 16)
        view.text = text
        context.coordinator.highlight(view)
        return view
    }

    func updateUIView(_ view: UITextView, context: Context) {
        view.isEditable = enabled
        if view.markedTextRange == nil, view.text != text {
            view.text = text
            context.coordinator.highlight(view)
        }
    }

    @MainActor
    final class Coordinator: NSObject, UITextViewDelegate {
        private let text: Binding<String>
        private let pattern: NSRegularExpression?
        private var pending: Task<Void, Never>?

        init(text: Binding<String>, name: String) {
            self.text = text
            let ext = (name as NSString).pathExtension.lowercased()
            let expressions: [String]
            switch ext {
            case "txt", "rtf", "log", "csv", "tsv", "srt", "vtt":
                expressions = []
            case "md":
                expressions = [#"^#{1,6}\s+.*"#, #"\*\*[^*\n]+\*\*"#, #"\[[^\]\n]+\]\([^\)\n]+\)"#]
            default:
                let comment = ["yaml", "yml", "py", "sh", "toml", "ini", "cfg", "conf"].contains(ext)
                    ? #"#.*$"# : #"//.*$|/\*[\s\S]*?\*/|<!--[\s\S]*?-->"#
                expressions = [
                    comment,
                    #""(?:\\.|[^"\\\n])*"|'(?:\\.|[^'\\\n])*'"#,
                    #"\b(?:true|false|null|nil|class|struct|enum|interface|return|if|else|for|in|while|case|switch|const|let|var|val|fun|func|function|import|def|async|await|public|private|static|SELECT|FROM|WHERE)\b"#,
                    #"\b\d+(?:\.\d+)?\b"#,
                    #"</?[\w:-]+|^[\t ]*[\w.-]+(?=[\t ]*[:=])"#
                ]
            }
            if expressions.isEmpty {
                pattern = nil
            } else {
                pattern = try? NSRegularExpression(
                    pattern: expressions.map { "(" + $0 + ")" }.joined(separator: "|"),
                    options: [.anchorsMatchLines]
                )
            }
        }

        func textViewDidChange(_ view: UITextView) {
            text.wrappedValue = view.text
            pending?.cancel()
            guard view.markedTextRange == nil, pattern != nil else { return }
            pending = Task { [weak self, weak view] in
                do { try await Task.sleep(nanoseconds: 150_000_000) } catch { return }
                if let view { self?.highlight(view) }
            }
        }

        func highlight(_ view: UITextView) {
            guard let pattern, view.markedTextRange == nil,
                  view.textStorage.length <= WatchTextEditorTarget.maximumBytes else { return }
            let storage = view.textStorage
            let input = storage.string
            let range = NSRange(location: 0, length: storage.length)
            let colors: [UIColor] = [.systemGreen, .systemOrange, .systemPurple, .systemBlue, .systemTeal]
            storage.beginEditing()
            storage.addAttribute(.foregroundColor, value: UIColor.label, range: range)
            pattern.enumerateMatches(in: input, range: range) { match, _, _ in
                guard let match else { return }
                for index in 1..<match.numberOfRanges where match.range(at: index).location != NSNotFound {
                    storage.addAttribute(.foregroundColor, value: colors[index - 1], range: match.range)
                    break
                }
            }
            storage.endEditing()
            view.typingAttributes[.foregroundColor] = UIColor.label
        }
    }
}
