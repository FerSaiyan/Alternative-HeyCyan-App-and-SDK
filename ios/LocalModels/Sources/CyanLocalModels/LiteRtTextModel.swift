import Foundation
import LiteRTLM

/// .litertlm models through Google LiteRT-LM (Android: LiteRtLocalInferenceEngine).
///
/// System-prompt cache (rules in the shared Kotlin `LocalPromptCache`, the same as Android's): on the CPU one
/// conversation primed with the system turn is cloned for every request with the same key; on the GPU the system turn
/// of a spoken question is prefilled into a "spare" conversation after the turn, for the next question. Priming needs
/// `ConversationConfig.prefillPrefaceOnInit`, which Google's prebuilt iOS runtime lacks: the app links our build of
/// LiteRT-LM with it (ios/scripts/build_litertlm_xcframework.sh), and Google's runtime compiles the GPU programs ours
/// cannot ([GoogleGpuWarmup]). With a runtime without the option every request is fresh and [promptCacheNote] says so.
final class LiteRtTextModel: LocalTextModel, @unchecked Sendable {
    let runtime = LocalModelRuntime.liteRtLm
    let supportsImages: Bool
    let supportsAudio: Bool
    /// Largest image token budget the package offers (more detail for text in photos).
    private let visionTokenBudget: Int32?
    /// The engine runs on the GPU (false after a GPU load failed and the model loaded on the CPU).
    let onGpu: Bool

    private let engine: Engine
    private let lock = NSLock()
    private var conversation: Conversation?

    /// A conversation with a system turn already prefilled, and the key (system text + sampler) it was primed for.
    private final class Primed {
        let key: String
        let conversation: Conversation
        init(key: String, conversation: Conversation) {
            self.key = key
            self.conversation = conversation
        }
    }

    /// The system turn and sampler of the last spare turn: what [primeSpare] prefills.
    private struct SpareBase {
        let key: String
        let systemPrompt: String
        let options: LocalGenerationOptions
        let seed: Int
    }

    /// CPU: the conversation every clone is made from. Guarded by [lock].
    private var root: Primed?
    /// GPU: the next spoken question's conversation, primed after the last one. Guarded by [lock].
    private var spare: Primed?
    private var spareBase: SpareBase?
    /// The spare being primed; a request waits for it (it is the same prefill the request would do).
    private var priming: Task<Void, Never>?
    /// Turned off for this load after a priming or clone error.
    private var cacheUsable = true
    private var lastCacheNote = ""
    /// A request is between its start and its end (a spare is never primed next to it). Guarded by [lock].
    private var running = false

    /// The audio encoder comes on top of the model and the image encoder; iPhones with 4 GB RAM skip it (jetsam).
    private static let minAudioMemoryBytes: UInt64 = 5 * 1024 * 1024 * 1024

    private init(engine: Engine, onGpu: Bool, supportsImages: Bool, supportsAudio: Bool, visionTokenBudget: Int32?) {
        self.engine = engine
        self.onGpu = onGpu
        self.supportsImages = supportsImages
        self.supportsAudio = supportsAudio
        self.visionTokenBudget = visionTokenBudget
        if !ConversationConfig.supportsPrefillPrefaceOnInit {
            cacheUsable = false
            lastCacheNote = "unavailable: this LiteRT-LM runtime cannot prefill a system turn on its own"
        }
    }

    /// How the model was loaded (backends, warm-up), for the app log.
    private(set) var loadNote = ""

    /**
     * On the GPU, then on the CPU when the GPU load fails (Android: "falls back to CPU if initialization fails"). Our
     * runtime cannot compile an LLM's GPU programs itself: when the GPU load fails that way, Google's runtime compiles
     * them into the cache folder ([GoogleGpuWarmup]) and the GPU load is tried once more.
     */
    static func load(path: String, useGpu: Bool, contextTokens: Int, cacheDir: String?) async throws -> LiteRtTextModel {
        let cache = usableCacheDir(cacheDir)
        guard useGpu else {
            return try await load(path: path, backendGpu: false, contextTokens: contextTokens, cacheDir: cache, note: "CPU")
        }
        var note = "GPU"
        do {
            return try await load(path: path, backendGpu: true, contextTokens: contextTokens, cacheDir: cache, note: note)
        } catch {
            NSLog("CyanLocalModels: GPU load of %@ failed (%@)", (path as NSString).lastPathComponent, error.localizedDescription)
            if GoogleGpuWarmup.isCompileFailure(error) && GoogleGpuWarmup.available {
                let (hasVision, hasAudio) = encoders(path)
                let started = Date()
                let failure = await Task.detached(priority: .userInitiated) {
                    GoogleGpuWarmup.warm(
                        modelPath: path, visionGpu: hasVision ? true : nil, audio: hasAudio, maxTokens: contextTokens, cacheDir: cache
                    )
                }.value
                let warmMs = Int(Date().timeIntervalSince(started) * 1000)
                if let failure {
                    note = "GPU warm-up with Google's runtime failed in \(warmMs) ms (\(failure))"
                } else {
                    note = "GPU after a warm-up with Google's runtime (\(warmMs) ms)"
                    if let model = try? await load(path: path, backendGpu: true, contextTokens: contextTokens, cacheDir: cache, note: note) {
                        return model
                    }
                    note += ", which did not help"
                }
            } else {
                note = "GPU failed (\(error.localizedDescription.prefix(120)))"
            }
            return try await load(path: path, backendGpu: false, contextTokens: contextTokens, cacheDir: cache, note: note + "; CPU instead")
        }
    }

    /// Whether the file has an image encoder, and an audio encoder that fits in memory.
    private static func encoders(_ path: String) -> (vision: Bool, audio: Bool) {
        let capabilities = ModelInfo(modelPath: path)
        let hasVision = capabilities?.inputModalities.vision ?? false
        let fileHasAudio = capabilities?.inputModalities.audio ?? false
        return (hasVision, fileHasAudio && ProcessInfo.processInfo.physicalMemory >= minAudioMemoryBytes)
    }

    /**
     * Vision models (Gemma 4, Gemma 3n...) also get an image encoder, and audio models an audio encoder for spoken
     * questions; whatever does not load is left out (audio first, then vision). On the GPU the image encoder runs on
     * the GPU when it can (LiteRT-LM 0.20.0, iPhone 16e: a photo question's first token 2.4 s instead of 3.0-3.2 s on
     * the CPU encoder; 0.17.1 could not open conversations with it), else on the CPU. The audio encoder runs on the CPU.
     * A GPU failure of the model itself ([GoogleGpuWarmup.isCompileFailure]) is thrown at once: smaller sets fail too.
     */
    private static func load(
        path: String, backendGpu useGpu: Bool, contextTokens: Int, cacheDir cache: String, note: String
    ) async throws -> LiteRtTextModel {
        let backend: Backend = useGpu ? .gpu : .cpu()
        let capabilities = ModelInfo(modelPath: path)
        let (hasVision, hasAudio) = encoders(path)
        if (capabilities?.inputModalities.audio ?? false) && !hasAudio {
            NSLog("CyanLocalModels: audio encoder skipped for %@ (%.1f GB RAM)", (path as NSString).lastPathComponent,
                  Double(ProcessInfo.processInfo.physicalMemory) / 1_073_741_824)
        }
        let budget = capabilities.map { Int32($0.maxVisionTokenBudget()) }.flatMap { $0 > 0 ? $0 : nil }
        let visionChoices: [Backend?] = hasVision ? (useGpu ? [.gpu, .cpu()] : [.cpu()]) : [nil]
        var candidates: [(vision: Backend?, audio: Backend?)] = []
        if hasAudio { candidates += visionChoices.map { ($0, Backend.cpu()) } }
        if hasVision { candidates += visionChoices.map { ($0, nil) } }
        candidates.append((nil, nil))
        var lastError: Error?
        for candidate in candidates {
            do {
                let engine = try await makeEngine(path, backend, vision: candidate.vision, audio: candidate.audio, contextTokens, cache)
                guard await canConverse(engine) else { continue }
                let model = LiteRtTextModel(
                    engine: engine, onGpu: useGpu, supportsImages: candidate.vision != nil, supportsAudio: candidate.audio != nil,
                    visionTokenBudget: candidate.vision != nil ? budget : nil
                )
                let vision = candidate.vision.map { $0.rawValue.uppercased() } ?? "none"
                model.loadNote = "\(note); image encoder \(vision); audio encoder \(candidate.audio == nil ? "none" : "CPU")"
                return model
            } catch {
                lastError = error
                if useGpu && GoogleGpuWarmup.isCompileFailure(error) { throw error }
            }
        }
        throw LocalModelError.loadFailed(lastError?.localizedDescription ?? "no engine could open a conversation")
    }

    /// [requested] when it exists or can be created, else the temporary folder.
    private static func usableCacheDir(_ requested: String?) -> String {
        guard let requested, !requested.isEmpty else { return NSTemporaryDirectory() }
        do {
            try FileManager.default.createDirectory(atPath: requested, withIntermediateDirectories: true)
            return requested
        } catch {
            NSLog("CyanLocalModels: cache folder %@ unavailable (%@); using the temporary folder", requested, error.localizedDescription)
            return NSTemporaryDirectory()
        }
    }

    /** Some backend combinations initialize but cannot open a conversation; detect that at load. */
    private static func canConverse(_ engine: Engine) async -> Bool {
        (try? await engine.createConversation(with: ConversationConfig())) != nil
    }

    private static func makeEngine(
        _ path: String, _ backend: Backend, vision: Backend?, audio: Backend?, _ contextTokens: Int, _ cacheDir: String
    ) async throws -> Engine {
        let config = try EngineConfig(
            modelPath: path,
            backend: backend,
            visionBackend: vision,
            audioBackend: audio,
            maxNumTokens: contextTokens,
            cacheDir: cacheDir
        )
        let engine = Engine(engineConfig: config)
        try await engine.initialize()
        return engine
    }

    var promptCacheNote: String {
        lock.lock()
        defer { lock.unlock() }
        return lastCacheNote
    }

    func cancel() {
        lock.lock()
        let active = conversation
        lock.unlock()
        try? active?.cancel()
    }

    func generate(
        messages: [LocalChatMessage],
        systemPrompt: String,
        options: LocalGenerationOptions,
        imagePath: String?,
        onToken: @escaping (String) -> Void
    ) async throws -> String {
        try await generate(
            messages: messages, systemPrompt: systemPrompt, options: options, imagePath: imagePath,
            imageNote: nil, audioPath: nil, cache: .fresh, onToken: onToken
        )
    }

    func generate(
        messages: [LocalChatMessage],
        systemPrompt: String,
        options: LocalGenerationOptions,
        imagePath: String?,
        imageNote: String?,
        audioPath: String?,
        onToken: @escaping (String) -> Void
    ) async throws -> String {
        try await generate(
            messages: messages, systemPrompt: systemPrompt, options: options, imagePath: imagePath,
            imageNote: imageNote, audioPath: audioPath, cache: .fresh, onToken: onToken
        )
    }

    func generate(
        messages: [LocalChatMessage],
        systemPrompt: String,
        options: LocalGenerationOptions,
        imagePath: String?,
        imageNote: String?,
        audioPath: String?,
        cache: LocalPromptCacheRequest,
        onToken: @escaping (String) -> Void
    ) async throws -> String {
        guard let last = messages.last else { return "" }
        if imagePath != nil && !supportsImages {
            throw LocalModelError.generationFailed("this model has no image support (or its image encoder did not fit in memory)")
        }
        if audioPath != nil && !supportsAudio {
            throw LocalModelError.generationFailed("this model has no audio input (or its audio encoder did not fit in memory)")
        }
        lock.lock()
        running = true
        let pending = priming
        lock.unlock()
        defer {
            lock.lock()
            running = false
            lock.unlock()
        }
        // A spare being primed is the prefill this request would do anyway: wait for it, then use or drop it.
        await pending?.value
        let history = messages.dropLast().filter { $0.role != "system" }.map { turn in
            Message(turn.content, role: turn.role == "assistant" ? .model : .user)
        }
        // Earlier turns change the context, so only single-turn requests use a primed system turn.
        let request = history.isEmpty && !systemPrompt.isEmpty ? cache : .fresh
        let seed = options.seed >= 0 ? options.seed : Int.random(in: 0...Int(Int32.max))
        let conversation: Conversation
        do {
            conversation = try await conversationFor(
                request, systemPrompt: systemPrompt, history: Array(history), options: options, seed: seed,
                withImage: imagePath != nil
            )
        } catch {
            throw LocalModelError.generationFailed(error.localizedDescription)
        }
        lock.lock()
        self.conversation = conversation
        if request.mode == .spare {
            spareBase = SpareBase(key: request.key, systemPrompt: systemPrompt, options: options, seed: seed)
        }
        lock.unlock()
        defer {
            lock.lock()
            self.conversation = nil
            lock.unlock()
        }

        var reply = ""
        do {
            for try await chunk in conversation.sendMessageStream(
                audioPath.map { spokenMessage(last.content, imagePath, imageNote, $0) } ?? userMessage(last.content, imagePath),
                repetitionPenaltyConfig: options.repetitionPenalty != 1
                    ? RepetitionPenaltyConfig(repetitionPenalty: options.repetitionPenalty) : nil,
                maxOutputTokens: options.maxTokens
            ) {
                let text = chunk.toString
                guard !text.isEmpty else { continue }
                reply += text
                onToken(text)
            }
        } catch {
            if reply.isEmpty { throw LocalModelError.generationFailed(error.localizedDescription) }
        }
        return reply
    }

    /// The request's conversation: a clone of the primed root (CPU), the primed spare (GPU), or a new one.
    private func conversationFor(
        _ request: LocalPromptCacheRequest,
        systemPrompt: String,
        history: [Message],
        options: LocalGenerationOptions,
        seed: Int,
        withImage: Bool
    ) async throws -> Conversation {
        switch request.mode {
        case .cloneRoot where usable():
            if let clone = await cloneOfRoot(request.key, systemPrompt, options, seed) { return clone }
        case .spare where usable():
            if let primed = takeSpare(request.key) {
                note("spare hit")
                return primed
            }
            note("spare miss")
        default:
            note("")
        }
        // On the GPU a second live conversation makes the runtime copy KV caches on every switch: drop the spare first.
        dropSpare()
        return try await engine.createConversation(
            with: config(systemPrompt, history: history, options: options, seed: seed, withImage: withImage, prefill: false)
        )
    }

    private func cloneOfRoot(_ key: String, _ systemPrompt: String, _ options: LocalGenerationOptions, _ seed: Int) async -> Conversation? {
        lock.lock()
        var primed = root?.key == key ? root : nil
        if primed == nil { root = nil }
        lock.unlock()
        var primedNow = false
        if primed == nil {
            let started = Date()
            do {
                // Never clone an unprimed (step 0) conversation: LiteRT-LM then reuses another conversation's KV.
                let conversation = try await engine.createConversation(
                    with: config(systemPrompt, history: [], options: options, seed: seed, withImage: supportsImages, prefill: true)
                )
                primed = Primed(key: key, conversation: conversation)
                lock.lock()
                root = primed
                lock.unlock()
                primedNow = true
                note(String(format: "root primed in %.0f ms (%d chars)", Date().timeIntervalSince(started) * 1000, systemPrompt.count))
            } catch {
                disableCache("priming the system turn failed: \(error.localizedDescription)")
                return nil
            }
        }
        do {
            let clone = try primed!.conversation.clone()
            if !primedNow { note("root clone") }
            return clone
        } catch {
            disableCache("clone failed: \(error.localizedDescription)")
            return nil
        }
    }

    /// The spare when it was primed for [key]; a spare for another key is dropped.
    private func takeSpare(_ key: String) -> Conversation? {
        lock.lock()
        defer { lock.unlock() }
        guard let primed = spare else { return nil }
        spare = nil
        return primed.key == key ? primed.conversation : nil
    }

    private func dropSpare() {
        lock.lock()
        spare = nil
        lock.unlock()
    }

    func primeSpare() {
        lock.lock()
        guard cacheUsable, onGpu, priming == nil, !running, let base = spareBase, spare?.key != base.key else {
            lock.unlock()
            return
        }
        // Only the spare may be alive on the GPU (a root would be copied out on every switch).
        root = nil
        let task = Task { [weak self] in
            guard let self else { return }
            let started = Date()
            do {
                let primed = try await self.engine.createConversation(
                    with: self.config(
                        base.systemPrompt, history: [], options: base.options, seed: base.seed,
                        withImage: self.supportsImages, prefill: true
                    )
                )
                self.lock.lock()
                self.spare = Primed(key: base.key, conversation: primed)
                self.lock.unlock()
                self.note(String(format: "spare primed in %.0f ms (%d chars)", Date().timeIntervalSince(started) * 1000, base.systemPrompt.count))
            } catch {
                self.disableCache("priming the spare failed: \(error.localizedDescription)")
            }
            self.lock.lock()
            self.priming = nil
            self.lock.unlock()
        }
        priming = task
        lock.unlock()
    }

    private func config(
        _ systemPrompt: String,
        history: [Message],
        options: LocalGenerationOptions,
        seed: Int,
        withImage: Bool,
        prefill: Bool
    ) throws -> ConversationConfig {
        var config = ConversationConfig(
            systemMessage: systemPrompt.isEmpty ? nil : Message(systemPrompt, role: .system),
            initialMessages: history,
            samplerConfig: try SamplerConfig(
                topK: options.topK,
                topP: options.topP,
                temperature: options.temperature,
                seed: seed
            ),
            visualTokenBudget: withImage ? visionTokenBudget : nil
        )
        config.prefillPrefaceOnInit = prefill
        return config
    }

    private func usable() -> Bool {
        lock.lock()
        defer { lock.unlock() }
        return cacheUsable
    }

    private func disableCache(_ reason: String) {
        NSLog("CyanLocalModels: system-prompt cache off for this load: %@", reason)
        lock.lock()
        cacheUsable = false
        root = nil
        spare = nil
        lastCacheNote = "cache off: \(reason)"
        lock.unlock()
    }

    private func note(_ text: String) {
        lock.lock()
        lastCacheNote = text
        lock.unlock()
    }

    private func userMessage(_ text: String, _ imagePath: String?) -> Message {
        guard let imagePath else { return Message(text) }
        return Message(of: .imageFile(imagePath), .text(text))
    }

    /// A spoken question: context text first, then the photo and its note, then the recording with no text after
    /// it (Android: text after the audio made Gemma 4 E2B reply that no audio was attached).
    private func spokenMessage(_ text: String, _ imagePath: String?, _ imageNote: String?, _ audioPath: String) -> Message {
        var contents: [Content] = []
        if !text.isEmpty { contents.append(.text(text)) }
        if let imagePath {
            contents.append(.imageFile(imagePath))
            if let imageNote, !imageNote.isEmpty { contents.append(.text(imageNote)) }
        }
        contents.append(.audioFile(audioPath))
        return Message(contents: contents)
    }
}
