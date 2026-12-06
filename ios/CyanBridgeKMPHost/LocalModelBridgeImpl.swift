import CyanBridgeShared
import CyanLocalModels
import Foundation
import UIKit

/// Runs on-device models for the shared `LocalModelBridge` (llama.cpp + LiteRT-LM via CyanLocalModels).
final class LocalModelBridgeImpl: NSObject, LocalModelBridge {
    static let shared = LocalModelBridgeImpl()

    static func register() {
        LocalModelRegistry.shared.bridge = shared
    }

    /// Serializes load/generate so a model is never swapped mid-reply.
    private let worker = LocalModelWorker()

    /// iOS refuses Metal work from a background app ("Insufficient Permission (to submit GPU work
    /// from background)"). IosLocalModels already sends those turns to the relay (logged under
    /// IosBackground); this is the last guard so a GPU load or generation never starts while
    /// CyanBridge is in the background, and the caller gets an error instead of a stuck GPU run.
    private let appState = AppStateMonitor()
    private let gpuModel = LockedFlag()
    /// The loaded model hears recordings (LiteRT-LM loaded with an audio encoder); read without the worker.
    private let audioModel = LockedFlag()
    private static let backgroundGpuMessage =
        "the GPU (Metal) cannot be used while CyanBridge is in the background"

    func gpuAvailable() -> Bool { LocalModelLoader.gpuAvailable }

    func load(path: String, useGpu: Bool, contextTokens: Int32, cacheDir: String, completion: LocalModelResultCallback) {
        if useGpu && appState.isInBackground {
            completion.onResult(success: false, message: Self.backgroundGpuMessage)
            return
        }
        Task {
            do {
                gpuModel.value = false
                audioModel.value = false
                let loaded = try await worker.load(
                    path: path, useGpu: useGpu, contextTokens: Int(contextTokens), cacheDir: cacheDir.isEmpty ? nil : cacheDir
                )
                // A GPU load can fall back to the CPU.
                gpuModel.value = loaded.onGpu
                audioModel.value = loaded.hearsAudio
                await MainActor.run { completion.onResult(success: true, message: "") }
            } catch {
                let message = error.localizedDescription
                await MainActor.run { completion.onResult(success: false, message: message) }
            }
        }
    }

    func loadedModelHearsAudio() -> Bool { audioModel.value }

    func loadedModelOnGpu() -> Bool { gpuModel.value }

    func loadedModelNote() -> String { worker.loadNote }

    func lastPromptCacheNote() -> String { worker.cacheNote }

    func generate(
        messagesJson: String,
        systemPrompt: String,
        maxTokens: Int32,
        temperature: Double,
        topK: Int32,
        topP: Double,
        repetitionPenalty: Double,
        seed: Int32,
        imagePath: String,
        cacheMode: Int32,
        cacheKey: String,
        onToken: LocalModelTokenCallback,
        completion: LocalModelResultCallback
    ) {
        run(messagesJson, systemPrompt, maxTokens, temperature, topK, topP, repetitionPenalty, seed,
            imagePath: imagePath, imageNote: "", audioPath: "", cache: Self.cache(cacheMode, cacheKey),
            onToken: onToken, completion: completion)
    }

    func generateWithAudio(
        messagesJson: String,
        systemPrompt: String,
        maxTokens: Int32,
        temperature: Double,
        topK: Int32,
        topP: Double,
        repetitionPenalty: Double,
        seed: Int32,
        imagePath: String,
        imageNote: String,
        audioPath: String,
        cacheMode: Int32,
        cacheKey: String,
        onToken: LocalModelTokenCallback,
        completion: LocalModelResultCallback
    ) {
        run(messagesJson, systemPrompt, maxTokens, temperature, topK, topP, repetitionPenalty, seed,
            imagePath: imagePath, imageNote: imageNote, audioPath: audioPath, cache: Self.cache(cacheMode, cacheKey),
            onToken: onToken, completion: completion)
    }

    /// Kotlin's PromptCacheMode ordinal and LocalPromptCache key.
    private static func cache(_ mode: Int32, _ key: String) -> LocalPromptCacheRequest {
        LocalPromptCacheRequest(mode: LocalPromptCacheMode(rawValue: Int(mode)) ?? .fresh, key: key)
    }

    private func run(
        _ messagesJson: String,
        _ systemPrompt: String,
        _ maxTokens: Int32,
        _ temperature: Double,
        _ topK: Int32,
        _ topP: Double,
        _ repetitionPenalty: Double,
        _ seed: Int32,
        imagePath: String,
        imageNote: String,
        audioPath: String,
        cache: LocalPromptCacheRequest,
        onToken: LocalModelTokenCallback,
        completion: LocalModelResultCallback
    ) {
        if gpuModel.value && appState.isInBackground {
            completion.onResult(success: false, message: Self.backgroundGpuMessage)
            return
        }
        let messages = Self.decode(messagesJson)
        let options = LocalGenerationOptions(
            maxTokens: Int(maxTokens),
            temperature: Float(temperature),
            topK: Int(topK),
            topP: Float(topP),
            repetitionPenalty: Float(repetitionPenalty),
            seed: Int(seed)
        )
        Task {
            do {
                let reply = try await worker.generate(
                    messages: messages,
                    systemPrompt: systemPrompt,
                    options: options,
                    imagePath: imagePath.isEmpty ? nil : imagePath,
                    imageNote: imageNote.isEmpty ? nil : imageNote,
                    audioPath: audioPath.isEmpty ? nil : audioPath,
                    cache: cache
                ) { piece in
                    DispatchQueue.main.async { onToken.onToken(text: piece) }
                }
                await MainActor.run { completion.onResult(success: true, message: reply) }
                // GPU spare for the next spoken question, primed while this answer is spoken. Metal work is refused
                // in the background, so only in the foreground.
                if cache.mode == .spare && !appState.isInBackground {
                    await worker.primeSpare()
                }
            } catch {
                let message = error.localizedDescription
                await MainActor.run { completion.onResult(success: false, message: message) }
            }
        }
    }

    func cancel() {
        worker.cancelCurrent()
    }

    /// The `-cacheBench` measurement (PromptCacheBench): unloads the model first, so only the bench's engine is in memory.
    func runPromptCacheBench(
        modelPath: String,
        useGpu: Bool,
        visionGpu: Bool,
        imagePaths: String,
        contextTokens: Int32,
        cacheDir: String,
        systemPrompt: String,
        question: String,
        audioPath: String,
        repeats: Int32,
        completion: LocalModelResultCallback
    ) {
        gpuModel.value = false
        audioModel.value = false
        Task {
            await worker.unload()
            let report = await PromptCacheBench.run(
                modelPath: modelPath, useGpu: useGpu, visionGpu: visionGpu,
                imagePaths: imagePaths.split(separator: ",").map(String.init), contextTokens: Int(contextTokens), cacheDir: cacheDir,
                systemPrompt: systemPrompt, question: question, audioPath: audioPath.isEmpty ? nil : audioPath,
                repeats: Int(repeats)
            )
            await MainActor.run { completion.onResult(success: true, message: report) }
        }
    }

    func unload() {
        gpuModel.value = false
        audioModel.value = false
        Task { await worker.unload() }
    }

    private static func decode(_ json: String) -> [LocalChatMessage] {
        guard let data = json.data(using: .utf8),
              let items = try? JSONSerialization.jsonObject(with: data) as? [[String: Any]] else { return [] }
        return items.compactMap { item in
            guard let role = item["role"] as? String, let content = item["content"] as? String else { return nil }
            return LocalChatMessage(role: role, content: content)
        }
    }
}

/// Foreground/background state readable from any thread (UIApplication itself is main-thread only).
private final class AppStateMonitor {
    private let background = LockedFlag()
    private var observers: [NSObjectProtocol] = []

    init() {
        let center = NotificationCenter.default
        // queue nil: delivered synchronously on the posting (main) thread, before any async observer.
        observers.append(center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: nil) {
            [background] _ in background.value = true
        })
        observers.append(center.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: nil) {
            [background] _ in background.value = false
        })
    }

    var isInBackground: Bool {
        if Thread.isMainThread {
            let state = MainActor.assumeIsolated { UIApplication.shared.applicationState == .background }
            background.value = state
            return state
        }
        return background.value
    }
}

private final class LockedFlag: @unchecked Sendable {
    private let lock = NSLock()
    private var stored = false

    var value: Bool {
        get { lock.lock(); defer { lock.unlock() }; return stored }
        set { lock.lock(); stored = newValue; lock.unlock() }
    }
}

private actor LocalModelWorker {
    private var model: LocalTextModel?
    private var path: String?
    private var onGpu = false
    nonisolated(unsafe) private var active: LocalTextModel?
    nonisolated(unsafe) private var current: LocalTextModel?

    /// What the system-prompt cache did on the last request (read without the actor, like [cancelCurrent]).
    nonisolated var cacheNote: String { current?.promptCacheNote ?? "" }

    nonisolated var loadNote: String { current?.loadNote ?? "" }

    /// Whether the loaded model hears audio, and whether it runs on the GPU.
    func load(path: String, useGpu: Bool, contextTokens: Int, cacheDir: String?) async throws -> (hearsAudio: Bool, onGpu: Bool) {
        if self.path == path, onGpu == useGpu, let model { return (model.supportsAudio, model.onGpu) }
        model = nil
        active = nil
        current = nil
        self.path = nil
        let loaded = try await LocalModelLoader.load(path: path, useGpu: useGpu, contextTokens: contextTokens, cacheDir: cacheDir)
        current = loaded
        model = loaded
        self.path = path
        onGpu = useGpu
        return (loaded.supportsAudio, loaded.onGpu)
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
        guard let model else { throw LocalModelError.generationFailed("no model is loaded") }
        active = model
        defer { active = nil }
        return try await model.generate(
            messages: messages,
            systemPrompt: systemPrompt,
            options: options,
            imagePath: imagePath,
            imageNote: imageNote,
            audioPath: audioPath,
            cache: cache,
            onToken: onToken
        )
    }

    func primeSpare() {
        model?.primeSpare()
    }

    nonisolated func cancelCurrent() {
        active?.cancel()
    }

    func unload() {
        model = nil
        active = nil
        current = nil
        path = nil
    }
}
