// Opens and runs LiteRT 2.4.0 models by handle. Kotlin (shared/src/iosMain/.../litert/IosLiteRtModels.kt) decides which
// file, accelerator and precision; this only talks to LiteRT. The settings are the ones measured on Google Device Run
// iPhones with ios/LiteRtGpuBench (2026-11-27): Metal accelerator found without extra environment options, GPU
// options passed as the "gpu_options" TOML payload (the Swift package has no GpuOptions type in 2.4.0).

import Foundation
import LiteRT
import Metal

public enum CyanLiteRtError: Error, CustomStringConvertible {
    case badHandle(Int64)
    case badInput(String)
    case unsupported(String)

    public var description: String {
        switch self {
        case .badHandle(let h): return "no open LiteRT model with handle \(h)"
        case .badInput(let s): return s
        case .unsupported(let s): return s
        }
    }
}

public struct CyanLiteRtOpenResult {
    public let handle: Int64
    /// "gpu" or "cpu": where the model really runs.
    public let accelerator: String
    /// Why a GPU open fell back to the CPU, if it did.
    public let gpuError: String?
}

public final class CyanLiteRtRunner {
    public static let shared = CyanLiteRtRunner()

    private let lock = NSLock()
    private var sessions: [Int64: Session] = [:]
    private var nextHandle: Int64 = 1

    public init() {}

    public var gpuAvailable: Bool { MTLCreateSystemDefaultDevice() != nil }

    /// Opens [path] on "gpu" or "cpu". [gpuPrecision]: LiteRtDelegatePrecision code (0 default, 1 FP16, 2 FP32,
    /// 3 FP16 with FP32 accumulation) or -1. [cacheDir]: GPU program cache directory or nil. A GPU open that fails falls
    /// back to the CPU. Throws when the CPU open fails too.
    public func open(path: String, accelerator: String, gpuPrecision: Int, cacheDir: String?) throws -> CyanLiteRtOpenResult {
        var gpuError: String?
        var session: Session?
        if accelerator == "gpu" {
            do {
                session = try Session(path: path, gpu: true, gpuPrecision: gpuPrecision, cacheDir: cacheDir)
            } catch {
                gpuError = "\(error)"
            }
        }
        if session == nil {
            session = try Session(path: path, gpu: false, gpuPrecision: -1, cacheDir: nil)
        }
        let opened = session!
        lock.lock()
        let handle = nextHandle
        nextHandle += 1
        sessions[handle] = opened
        lock.unlock()
        return CyanLiteRtOpenResult(handle: handle, accelerator: opened.accelerator, gpuError: gpuError)
    }

    /// Opens [path] on the CPU with [threads] XNNPACK threads, without the single-float-input rule of [open]: models
    /// with several inputs, int32 inputs or named signatures (Parakeet's split decoder), run with [runSignature].
    public func openCpu(path: String, threads: Int) throws -> Int64 {
        let opened = try Session(path: path, gpu: false, gpuPrecision: -1, cacheDir: nil, threads: threads, strict: false)
        lock.lock()
        let handle = nextHandle
        nextHandle += 1
        sessions[handle] = opened
        lock.unlock()
        return handle
    }

    /// Index of the signature named [key], or -1.
    public func signatureIndex(handle: Int64, key: String) throws -> Int {
        return try session(handle).signatureIndex(key)
    }

    public func inputNames(handle: Int64, signature: Int) throws -> [String] {
        return try session(handle).inputNames(signature)
    }

    public func outputNames(handle: Int64, signature: Int) throws -> [String] {
        return try session(handle).outputNames(signature)
    }

    /// One inference of [signature]: raw bytes per input (in the signature's input order, each in its tensor's
    /// element type) -> raw bytes per output.
    public func runSignature(handle: Int64, signature: Int, inputs: [Data]) throws -> [Data] {
        return try session(handle).runSignature(signature, inputs)
    }

    private func session(_ handle: Int64) throws -> Session {
        lock.lock()
        let session = sessions[handle]
        lock.unlock()
        guard let session else { throw CyanLiteRtError.badHandle(handle) }
        return session
    }

    public func accelerator(of handle: Int64) -> String? {
        lock.lock()
        defer { lock.unlock() }
        return sessions[handle]?.accelerator
    }

    /// One inference: float32 bytes of input 0 -> float32 bytes per output.
    public func run(handle: Int64, input: Data) throws -> [Data] {
        lock.lock()
        let session = sessions[handle]
        lock.unlock()
        guard let session else { throw CyanLiteRtError.badHandle(handle) }
        return try session.run(input)
    }

    public func close(handle: Int64) {
        lock.lock()
        let session = sessions.removeValue(forKey: handle)
        lock.unlock()
        session?.close()
    }
}

/// One compiled model with its buffers. Buffers are released before the model and the environment (Metal resources).
private final class Session {
    let accelerator: String
    private let runLock = NSLock()
    private var environment: Environment?
    private var model: CompiledModel?
    private var inputs: [TensorBuffer] = []
    private var outputs: [TensorBuffer] = []
    /// One float32 input and float32 outputs on signature 0: what [run] needs. Always true for strict sessions.
    private var singleFloat = true
    /// Buffers per signature for [runSignature], created on first use.
    private var signatureInputs: [Int: [TensorBuffer]] = [:]
    private var signatureOutputs: [Int: [TensorBuffer]] = [:]

    init(path: String, gpu: Bool, gpuPrecision: Int, cacheDir: String?, threads: Int = 0, strict: Bool = true) throws {
        let env = try Environment()
        let options = try Options()
        if gpu {
            try options.setHardwareAccelerators([.gpu])
            var toml: [String] = []
            if gpuPrecision >= 0 { toml.append("precision = \(gpuPrecision)") }
            if let cacheDir {
                try? FileManager.default.createDirectory(atPath: cacheDir, withIntermediateDirectories: true)
                let size = ((try? FileManager.default.attributesOfItem(atPath: path)[.size]) as? NSNumber)?.intValue ?? 0
                toml.append("serialization_dir = \"\(cacheDir)\"")
                toml.append("model_cache_key = \"\((path as NSString).lastPathComponent)-\(size)\"")
                toml.append("serialize_program_cache = true")
            }
            if !toml.isEmpty {
                guard let payload = strdup(toml.joined(separator: "\n")) else {
                    throw CyanLiteRtError.unsupported("strdup failed")
                }
                let opaque = try OpaqueOptions(
                    identifier: "gpu_options", payload: UnsafeMutableRawPointer(payload),
                    destructor: { pointer in free(pointer) })
                try options.addOpaqueOptions(opaque)
            }
        } else {
            try options.setHardwareAccelerators([.cpu])
            if threads > 0 {
                let cpu = try CpuOptions()
                try cpu.setNumThreads(threads)
                try options.addConcreteOptions(cpu)
            }
        }
        let compiled = try CompiledModel(filePath: path, environment: env, options: options)
        var problem: String?
        if try compiled.inputCount() != 1 {
            problem = "only single-input models are supported"
        } else if try compiled.inputTensorType(inputIndex: 0).elementType != .float32 {
            problem = "only float32 inputs are supported"
        } else {
            for o in 0..<(try compiled.outputCount()) {
                if try compiled.outputTensorType(outputIndex: o).elementType != .float32 {
                    problem = "only float32 outputs are supported"
                }
            }
        }
        if let problem {
            if strict { throw CyanLiteRtError.unsupported(problem) }
            singleFloat = false
        }
        environment = env
        model = compiled
        inputs = try compiled.createInputBuffers()
        outputs = try compiled.createOutputBuffers()
        accelerator = gpu ? "gpu" : "cpu"
    }

    func signatureIndex(_ key: String) throws -> Int {
        guard let model else { throw CyanLiteRtError.unsupported("model is closed") }
        return try model.signatureKeys().firstIndex(of: key) ?? -1
    }

    func inputNames(_ signature: Int) throws -> [String] {
        guard let model else { throw CyanLiteRtError.unsupported("model is closed") }
        return try (0..<(try model.inputCount(signatureIndex: signature))).map {
            try model.inputName(inputIndex: $0, signatureIndex: signature)
        }
    }

    func outputNames(_ signature: Int) throws -> [String] {
        guard let model else { throw CyanLiteRtError.unsupported("model is closed") }
        return try (0..<(try model.outputCount(signatureIndex: signature))).map {
            try model.outputName(outputIndex: $0, signatureIndex: signature)
        }
    }

    func runSignature(_ signature: Int, _ input: [Data]) throws -> [Data] {
        runLock.lock()
        defer { runLock.unlock() }
        guard let model else { throw CyanLiteRtError.unsupported("model is closed") }
        if signatureInputs[signature] == nil {
            signatureInputs[signature] = try model.createInputBuffers(signatureIndex: signature)
            signatureOutputs[signature] = try model.createOutputBuffers(signatureIndex: signature)
        }
        let ins = signatureInputs[signature]!
        let outs = signatureOutputs[signature]!
        guard input.count == ins.count else {
            throw CyanLiteRtError.badInput("signature \(signature) takes \(ins.count) inputs, got \(input.count)")
        }
        for (i, data) in input.enumerated() {
            guard data.count == ins[i].size else {
                throw CyanLiteRtError.badInput("input \(i) of signature \(signature) has \(data.count) bytes, the model expects \(ins[i].size)")
            }
            try ins[i].write(data)
        }
        try model.run(inputs: ins, outputs: outs, signatureIndex: signature)
        return try outs.map { buffer -> Data in
            let bytes: Data = try buffer.read()
            return bytes
        }
    }

    func run(_ input: Data) throws -> [Data] {
        runLock.lock()
        defer { runLock.unlock() }
        guard singleFloat else { throw CyanLiteRtError.unsupported("this model needs runSignature (several or non-float inputs)") }
        guard let model, let buffer = inputs.first else { throw CyanLiteRtError.unsupported("model is closed") }
        guard input.count == buffer.size else {
            throw CyanLiteRtError.badInput("input has \(input.count) bytes, the model expects \(buffer.size)")
        }
        try buffer.write(input)
        try model.run(inputs: inputs, outputs: outputs)
        return try outputs.map { buffer -> Data in
            let bytes: Data = try buffer.read()
            return bytes
        }
    }

    func close() {
        runLock.lock()
        defer { runLock.unlock() }
        signatureInputs.removeAll()
        signatureOutputs.removeAll()
        inputs.removeAll()
        outputs.removeAll()
        model = nil
        environment = nil
    }

    deinit {
        signatureInputs.removeAll()
        signatureOutputs.removeAll()
        inputs.removeAll()
        outputs.removeAll()
        model = nil
        environment = nil
    }
}
