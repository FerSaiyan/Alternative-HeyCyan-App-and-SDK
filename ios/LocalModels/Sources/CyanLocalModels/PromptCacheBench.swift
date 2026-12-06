import Foundation
import LiteRTLM

/// On-device measurement of the system-prompt cache (`-cacheBench` launch argument, IosPromptCacheBench in Kotlin):
/// time to the first token of a fresh conversation versus a clone of a conversation primed with the system turn
/// (only when the runtime offers `prefillPrefaceOnInit`), for a text question and a recorded one. Greedy sampling, so
/// a fresh and a cached answer must start with the same words. One line per measurement, for the app's log.
public enum PromptCacheBench {
    public static func run(
        modelPath: String,
        useGpu: Bool,
        visionGpu: Bool = false,
        imagePaths: [String] = [],
        contextTokens: Int,
        cacheDir: String,
        systemPrompt: String,
        question: String,
        audioPath: String?,
        repeats: Int
    ) async -> String {
        var out: [String] = []
        let images = imagePaths.filter { FileManager.default.fileExists(atPath: $0) }
        let backend = (useGpu ? "GPU" : "CPU") + (images.isEmpty ? "" : (visionGpu ? "+visionGPU" : "+visionCPU"))
        func ms(_ start: Date) -> Int { Int(Date().timeIntervalSince(start) * 1000) }

        let info = ModelInfo(modelPath: modelPath)
        let audio = audioPath.flatMap { FileManager.default.fileExists(atPath: $0) ? $0 : nil }
        // Image runs measure photos only (no audio encoder in memory).
        let hearsAudio = images.isEmpty && audio != nil && (info?.inputModalities.audio ?? false)
        let budget = info.map { Int32($0.maxVisionTokenBudget()) }.flatMap { $0 > 0 ? $0 : nil }
        try? FileManager.default.createDirectory(atPath: cacheDir, withIntermediateDirectories: true)
        let loadStarted = Date()
        let engine: Engine
        do {
            let config = try EngineConfig(
                modelPath: modelPath,
                backend: useGpu ? .gpu : .cpu(),
                visionBackend: images.isEmpty ? nil : (visionGpu ? .gpu : .cpu()),
                audioBackend: hearsAudio ? .cpu() : nil,
                maxNumTokens: contextTokens,
                cacheDir: cacheDir
            )
            engine = Engine(engineConfig: config)
            try await engine.initialize()
        } catch {
            return "[\(backend)] load FAILED after \(ms(loadStarted)) ms: \(error.localizedDescription)"
        }
        let canCache = ConversationConfig.supportsPrefillPrefaceOnInit
        out.append(
            "[\(backend)] loaded in \(ms(loadStarted)) ms; system \(systemPrompt.count) chars; audio=\(hearsAudio); " +
                "cache possible in this runtime=\(canCache)" + (images.isEmpty ? "" : "; vision token budget \(budget.map(String.init) ?? "default")")
        )

        func config(prefill: Bool) throws -> ConversationConfig {
            var config = ConversationConfig(
                systemMessage: Message(systemPrompt, role: .system),
                samplerConfig: try SamplerConfig(topK: 1, topP: 1, temperature: 0, seed: 1),
                visualTokenBudget: images.isEmpty ? nil : budget
            )
            config.prefillPrefaceOnInit = prefill
            return config
        }

        func ask(_ conversation: Conversation, _ message: Message) async throws -> (first: Int, total: Int, text: String) {
            let started = Date()
            var first = -1
            var text = ""
            for try await chunk in conversation.sendMessageStream(message, maxOutputTokens: 24) {
                let piece = chunk.toString
                if first < 0 && !piece.isEmpty { first = ms(started) }
                text += piece
            }
            return (first, ms(started), text.replacingOccurrences(of: "\n", with: " "))
        }

        var cases: [(String, () -> Message)] = []
        if images.isEmpty {
            cases.append(("text", { Message(question) }))
            if hearsAudio, let audio {
                cases.append(("audio", { Message(contents: [.text("O horário agora é 16:30."), .audioFile(audio)]) }))
            }
        } else {
            // The app's photo question: the photo, then what is asked about it.
            for image in images {
                let name = (image as NSString).lastPathComponent
                cases.append(("image \(name)", { Message(of: .imageFile(image), .text("O que estou vendo?")) }))
            }
        }

        for (kind, message) in cases {
            for round in 1...repeats {
                do {
                    let started = Date()
                    let conversation = try await engine.createConversation(with: config(prefill: false))
                    let created = ms(started)
                    let reply = try await ask(conversation, message())
                    out.append(
                        "[\(backend)] \(kind) fresh #\(round): first token \(created + reply.first) ms " +
                            "(create \(created) ms) total \(created + reply.total) ms | \(reply.text.prefix(60))"
                    )
                } catch {
                    out.append("[\(backend)] \(kind) fresh #\(round) FAILED: \(error.localizedDescription)")
                }
            }
            guard canCache else { continue }
            do {
                let primeStarted = Date()
                let root = try await engine.createConversation(with: config(prefill: true))
                out.append("[\(backend)] \(kind) cache: system turn primed in \(ms(primeStarted)) ms")
                for round in 1...repeats {
                    let started = Date()
                    let clone = try root.clone()
                    let cloned = ms(started)
                    let reply = try await ask(clone, message())
                    out.append(
                        "[\(backend)] \(kind) cached #\(round): first token \(cloned + reply.first) ms " +
                            "(clone \(cloned) ms) total \(cloned + reply.total) ms | \(reply.text.prefix(60))"
                    )
                }
            } catch {
                out.append("[\(backend)] \(kind) cache FAILED: \(error.localizedDescription)")
            }
        }
        return out.joined(separator: "\n")
    }
}
