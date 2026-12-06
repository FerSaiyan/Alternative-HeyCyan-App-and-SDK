import Foundation

/// Compiles a model's GPU programs with Google's own LiteRT-LM into the shared cache folder.
///
/// The app links our CLiteRTLM build (ios/scripts/build_litertlm_xcframework.sh), which adds `prefillPrefaceOnInit` for
/// the system-prompt cache but lacks Google's closed LLM GPU code: from an empty cache its GPU load fails ("Failed to
/// modify graph with delegate"), yet it runs the programs Google's runtime leaves in the same cache folder (iPhone 16e,
/// 2026-11-30: text first token 1.17 s fresh, 0.05-0.2 s cached, on the GPU). Google's runtime ships renamed as
/// CLiteRTLMGoogle.framework, is not linked, and is opened only here (ios/scripts/fetch_google_litertlm.sh).
enum GoogleGpuWarmup {
    private static let lock = NSLock()
    private static var handle: UnsafeMutableRawPointer?

    private static var frameworkPath: String? {
        guard let frameworks = Bundle.main.privateFrameworksPath else { return nil }
        let path = frameworks + "/CLiteRTLMGoogle.framework/CLiteRTLMGoogle"
        return FileManager.default.fileExists(atPath: path) ? path : nil
    }

    static var available: Bool { frameworkPath != nil }

    /// True for the GPU load failure that a warm-up fixes (our runtime cannot compile the LLM's GPU programs).
    static func isCompileFailure(_ error: Error) -> Bool {
        let text = "\(error) \(error.localizedDescription)"
        return text.contains("Failed to modify graph with delegate")
    }

    private typealias SettingsCreate = @convention(c) (
        UnsafePointer<CChar>?, UnsafePointer<CChar>?, UnsafePointer<CChar>?, UnsafePointer<CChar>?,
        UnsafeMutablePointer<OpaquePointer?>?
    ) -> Int32
    private typealias SettingsDelete = @convention(c) (OpaquePointer?) -> Void
    private typealias SetInt = @convention(c) (OpaquePointer?, Int32) -> Int32
    private typealias SetString = @convention(c) (OpaquePointer?, UnsafePointer<CChar>?) -> Int32
    private typealias EngineCreate = @convention(c) (OpaquePointer?, UnsafeMutablePointer<OpaquePointer?>?) -> Int32
    private typealias Delete = @convention(c) (OpaquePointer?) -> Void
    private typealias ConfigCreate = @convention(c) (UnsafeMutablePointer<OpaquePointer?>?) -> Int32
    private typealias ConversationCreate = @convention(c) (
        OpaquePointer?, OpaquePointer?, UnsafeMutablePointer<OpaquePointer?>?
    ) -> Int32

    /// Loads [modelPath] once with Google's runtime (engine and one conversation, then both closed) so its GPU programs
    /// land in [cacheDir]. Blocking; nil on success, else why it failed.
    static func warm(modelPath: String, visionGpu: Bool?, audio: Bool, maxTokens: Int, cacheDir: String) -> String? {
        lock.lock()
        defer { lock.unlock() }
        guard let path = frameworkPath else { return "Google's LiteRT-LM is not in this build" }
        if handle == nil { handle = dlopen(path, RTLD_NOW | RTLD_LOCAL) }
        guard let handle else { return "dlopen failed: \(dlerror().map { String(cString: $0) } ?? "?")" }
        func symbol<T>(_ name: String, _: T.Type) -> T? {
            dlsym(handle, name).map { unsafeBitCast($0, to: T.self) }
        }
        guard
            let settingsCreate = symbol("litert_lm_engine_settings_create", SettingsCreate.self),
            let settingsDelete = symbol("litert_lm_engine_settings_delete", SettingsDelete.self),
            let setMaxTokens = symbol("litert_lm_engine_settings_set_max_num_tokens", SetInt.self),
            let setCacheDir = symbol("litert_lm_engine_settings_set_cache_dir", SetString.self),
            let engineCreate = symbol("litert_lm_engine_create", EngineCreate.self),
            let engineDelete = symbol("litert_lm_engine_delete", Delete.self),
            let configCreate = symbol("litert_lm_conversation_config_create", ConfigCreate.self),
            let configDelete = symbol("litert_lm_conversation_config_delete", Delete.self),
            let conversationCreate = symbol("litert_lm_conversation_create", ConversationCreate.self),
            let conversationDelete = symbol("litert_lm_conversation_delete", Delete.self)
        else { return "Google's LiteRT-LM lacks a needed function" }

        var settings: OpaquePointer?
        let vision = visionGpu.map { $0 ? "gpu" : "cpu" }
        let status = modelPath.withCString { model in
            "gpu".withCString { backend in
                withOptionalCString(vision) { visionBackend in
                    withOptionalCString(audio ? "cpu" : nil) { audioBackend in
                        settingsCreate(model, backend, visionBackend, audioBackend, &settings)
                    }
                }
            }
        }
        guard status == 0, let settings else { return "settings failed (\(status))" }
        defer { settingsDelete(settings) }
        _ = setMaxTokens(settings, Int32(maxTokens))
        _ = cacheDir.withCString { setCacheDir(settings, $0) }

        var engine: OpaquePointer?
        let created = engineCreate(settings, &engine)
        guard created == 0, let engine else { return "Google's engine failed on the GPU (\(created))" }
        defer { engineDelete(engine) }
        // Parts compiled when the first conversation opens (the image encoder on the GPU).
        var config: OpaquePointer?
        if configCreate(&config) == 0, let config {
            var conversation: OpaquePointer?
            if conversationCreate(engine, config, &conversation) == 0, let conversation { conversationDelete(conversation) }
            configDelete(config)
        }
        return nil
    }

    private static func withOptionalCString<R>(_ text: String?, _ body: (UnsafePointer<CChar>?) -> R) -> R {
        guard let text else { return body(nil) }
        return text.withCString { body($0) }
    }
}
