import Foundation

/// One chat turn passed to an on-device model. Roles: "system", "user", "assistant".
public struct LocalChatMessage: Sendable {
    public let role: String
    public let content: String

    public init(role: String, content: String) {
        self.role = role
        self.content = content
    }
}

/// Sampling settings (Android: LocalGenerationSettings).
public struct LocalGenerationOptions: Sendable {
    public let maxTokens: Int
    public let temperature: Float
    public let topK: Int
    public let topP: Float
    public let repetitionPenalty: Float
    /// Negative means random.
    public let seed: Int

    public init(maxTokens: Int, temperature: Float, topK: Int, topP: Float, repetitionPenalty: Float, seed: Int) {
        self.maxTokens = max(16, maxTokens)
        self.temperature = max(0, temperature)
        self.topK = max(1, topK)
        self.topP = min(1, max(0.01, topP))
        self.repetitionPenalty = max(0.5, repetitionPenalty)
        self.seed = seed
    }
}

public enum LocalModelRuntime: String, Sendable {
    /// GGUF files run by llama.cpp.
    case llamaCpp = "gguf"
    /// .litertlm files run by Google LiteRT-LM.
    case liteRtLm = "litertlm"

    public static func forFile(_ path: String) -> LocalModelRuntime? {
        switch (path as NSString).pathExtension.lowercased() {
        case "gguf": return .llamaCpp
        case "litertlm": return .liteRtLm
        default: return nil
        }
    }
}

/// How a request gets its system turn: decided in Kotlin by the shared `LocalPromptCache` (Android uses the same rules).
public enum LocalPromptCacheMode: Int, Sendable {
    /// A new conversation; the system turn is prefilled with the request.
    case fresh = 0
    /// CPU: a clone of the conversation primed with this system turn (primed first when the key changed).
    case cloneRoot = 1
    /// GPU: the conversation primed after the last spoken question with this key; [LocalTextModel.primeSpare] primes
    /// the next one after this turn.
    case spare = 2
}

public struct LocalPromptCacheRequest: Sendable {
    public let mode: LocalPromptCacheMode
    /// System text + sampler (`LocalPromptCache.key`): a primed conversation is reused only for the same key.
    public let key: String

    public init(mode: LocalPromptCacheMode, key: String) {
        self.mode = mode
        self.key = key
    }

    public static let fresh = LocalPromptCacheRequest(mode: .fresh, key: "")
}

public enum LocalModelError: LocalizedError {
    case unsupportedFile(String)
    case loadFailed(String)
    case generationFailed(String)

    public var errorDescription: String? {
        switch self {
        case .unsupportedFile(let name): return "Unsupported model file \(name). Use a .gguf or .litertlm file."
        case .loadFailed(let reason): return "Could not load the model: \(reason)"
        case .generationFailed(let reason): return "Generation failed: \(reason)"
        }
    }
}

/// A loaded on-device text model. Calls are serialized by the caller.
public protocol LocalTextModel: AnyObject {
    var runtime: LocalModelRuntime { get }

    /// True when the model was loaded with an image encoder (for example Gemma 4 on LiteRT-LM).
    var supportsImages: Bool { get }

    /// Generates a reply to the last user message, streaming text pieces to [onToken].
    /// [imagePath] attaches a JPEG/PNG to that message when the model supports images.
    func generate(
        messages: [LocalChatMessage],
        systemPrompt: String,
        options: LocalGenerationOptions,
        imagePath: String?,
        onToken: @escaping (String) -> Void
    ) async throws -> String

    func cancel()

    /// True when the model was loaded with an audio encoder and hears recordings (LiteRT-LM Gemma 3n / Gemma 4).
    var supportsAudio: Bool { get }

    /// [generate] for a spoken question: the last user message's text, then the image ([imageNote] right after it),
    /// then the recording at [audioPath] (16 kHz mono WAV), with no text after the audio.
    func generate(
        messages: [LocalChatMessage],
        systemPrompt: String,
        options: LocalGenerationOptions,
        imagePath: String?,
        imageNote: String?,
        audioPath: String?,
        onToken: @escaping (String) -> Void
    ) async throws -> String

    /// [generate] with the system-prompt cache ([cache] from the shared rules; runtimes without one ignore it).
    func generate(
        messages: [LocalChatMessage],
        systemPrompt: String,
        options: LocalGenerationOptions,
        imagePath: String?,
        imageNote: String?,
        audioPath: String?,
        cache: LocalPromptCacheRequest,
        onToken: @escaping (String) -> Void
    ) async throws -> String

    /// After a [LocalPromptCacheMode.spare] turn: prefills that turn's system turn into a new conversation in the
    /// background, for the next spoken question. Call it only while the GPU may be used (the app in the foreground).
    func primeSpare()

    /// What the system-prompt cache did on the last request, for the app log ("" when nothing to say).
    var promptCacheNote: String { get }

    /// The model runs on the GPU (a GPU load can fall back to the CPU).
    var onGpu: Bool { get }

    /// How the model was loaded (backends, encoders, GPU warm-up), for the app log; "" when nothing to say.
    var loadNote: String { get }
}

public extension LocalTextModel {
    var supportsAudio: Bool { false }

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
        try await generate(
            messages: messages,
            systemPrompt: systemPrompt,
            options: options,
            imagePath: imagePath,
            imageNote: imageNote,
            audioPath: audioPath,
            onToken: onToken
        )
    }

    func primeSpare() {}

    var loadNote: String { "" }

    var promptCacheNote: String { "" }

    func generate(
        messages: [LocalChatMessage],
        systemPrompt: String,
        options: LocalGenerationOptions,
        imagePath: String?,
        imageNote: String?,
        audioPath: String?,
        onToken: @escaping (String) -> Void
    ) async throws -> String {
        if audioPath != nil {
            throw LocalModelError.generationFailed("this model has no audio input")
        }
        return try await generate(
            messages: messages,
            systemPrompt: systemPrompt,
            options: options,
            imagePath: imagePath,
            onToken: onToken
        )
    }
}

public enum LocalModelLoader {
    /// The simulator has no usable GPU path for these runtimes, so it always runs on the CPU.
    public static var gpuAvailable: Bool {
        #if targetEnvironment(simulator)
        return false
        #else
        return true
        #endif
    }

    /// [cacheDir]: where LiteRT-LM keeps compiled programs and weight caches between launches (a folder the system does
    /// not empty like the temporary one); nil uses the temporary folder.
    public static func load(path: String, useGpu: Bool, contextTokens: Int, cacheDir: String? = nil) async throws -> LocalTextModel {
        guard let runtime = LocalModelRuntime.forFile(path) else {
            throw LocalModelError.unsupportedFile((path as NSString).lastPathComponent)
        }
        let gpu = useGpu && gpuAvailable
        switch runtime {
        case .llamaCpp:
            return try await Task.detached(priority: .userInitiated) {
                try LlamaTextModel(path: path, useGpu: gpu, contextTokens: contextTokens)
            }.value
        case .liteRtLm:
            return try await LiteRtTextModel.load(path: path, useGpu: gpu, contextTokens: contextTokens, cacheDir: cacheDir)
        }
    }
}
