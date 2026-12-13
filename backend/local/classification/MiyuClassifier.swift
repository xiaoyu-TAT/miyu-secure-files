import CoreML
import CreateML
import Darwin
import Foundation
import NaturalLanguage
import TabularData

// 训练只读取项目内的合成标签语料。推理模式从 stdin 读正文，仅输出一个允许的密级。
let modelVersion = "miyu-zh-v1"
let levels = Set(["PUBLIC", "INTERNAL", "CONFIDENTIAL", "RESTRICTED"])
let maxBytes = 2_048
enum ClassifierError: Error { case input, uncertain }

/// 用给定 CSV 的 text 和 level 两列训练中文分类器，将带版本信息的模型写到目标文件。
func train(_ dataset: String, _ destination: String) throws {
    let source = try DataFrame(contentsOfCSVFile: URL(fileURLWithPath: dataset))
    let parameters = MLTextClassifier.ModelParameters(
        validation: .none, algorithm: .maxEnt(revision: 1), language: .simplifiedChinese
    )
    let classifier = try MLTextClassifier(
        trainingData: source, textColumn: "text", labelColumn: "level", parameters: parameters
    )
    let metadata = MLModelMetadata(
        author: "密屿", shortDescription: "只用于合成中文 TXT 的本机分级演示", version: modelVersion
    )
    try classifier.write(to: URL(fileURLWithPath: destination), metadata: metadata)
}

/// 读取一份合成样例并返回置信度足够的密级。无法可靠区分前两名时交由上传者手动确认。
func predict(_ compiledModel: String) throws {
    // 读取上限独立于 Java 调用者，拒绝无效 UTF-8、空内容和超长输入。
    var input = Data()
    while let block = try FileHandle.standardInput.read(upToCount: maxBytes + 1 - input.count), !block.isEmpty {
        input.append(block)
        guard input.count <= maxBytes else { throw ClassifierError.input }
    }
    guard let text = String(data: input, encoding: .utf8),
        !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty
    else { throw ClassifierError.input }
    let config = MLModelConfiguration()
    config.computeUnits = .cpuOnly
    let compiled = try MLModel(contentsOf: URL(fileURLWithPath: compiledModel), configuration: config)
    let model = try NLModel(mlModel: compiled)
    let hypotheses = model.predictedLabelHypotheses(for: text, maximumCount: 2)
        .sorted { $0.value > $1.value }
    // 置信不足时拒绝输出建议；概率是本地模型的分数，不能解读为实际准确率。
    guard let best = hypotheses.first, levels.contains(best.key), best.value.isFinite,
        best.value >= 0.55, best.value - (hypotheses.dropFirst().first?.value ?? 0) >= 0.12
    else { throw ClassifierError.uncertain }
    print(best.key)
}

do {
    let arguments = CommandLine.arguments
    switch arguments.dropFirst().first {
    case "train" where arguments.count == 4:
        try train(arguments[2], arguments[3])
    case "predict" where arguments.count == 3:
        try predict(arguments[2])
    default:
        throw ClassifierError.input
    }
} catch {
    // Core ML 的异常详情及候选正文不进入应用日志、请求响应或命令行输出。
    if CommandLine.arguments.dropFirst().first == "train" {
        FileHandle.standardError.write(Data("无法从项目合成语料构建本地模型。\n".utf8))
    }
    exit(1)
}
