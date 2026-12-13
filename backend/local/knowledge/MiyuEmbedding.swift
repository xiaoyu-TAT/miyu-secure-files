import Foundation
import NaturalLanguage

// 进程只收发受限 JSON。问题和片段从标准输入进入，不出现在命令行、文件或日志中。
/// 按输入顺序返回问题和候选片段的向量。模型不可用、维度或条数不符时整批失败，避免错配。
func embed() throws -> Data? {
    let input = FileHandle.standardInput.readDataToEndOfFile()
    let texts = try JSONDecoder().decode([String].self, from: input)
    guard (2...5).contains(texts.count), texts.allSatisfy({ (1...220).contains($0.unicodeScalars.count) }),
          let model = NLEmbedding.sentenceEmbedding(for: .simplifiedChinese, revision: 1),
          model.dimension == 640 else { return nil }
    let vectors = texts.compactMap { model.vector(for: $0) }
    guard vectors.count == texts.count else { return nil }
    return try JSONEncoder().encode(vectors)
}

do {
    guard let vectors = try embed() else { exit(1) }
    FileHandle.standardOutput.write(vectors)
} catch {
    exit(1)
}
