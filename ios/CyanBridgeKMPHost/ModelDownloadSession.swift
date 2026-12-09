import CyanBridgeShared
import Foundation

/// On-device model downloads in a background `URLSession` for the shared `ModelDownloadBridge`.
///
/// iOS runs the transfer outside the app, so it keeps going while CyanBridge is suspended (locked iPhone, another
/// app in front) or after iOS closed it, and relaunches the app in the background when it ends. Kotlin
/// (IosLocalModels) still checks the file (size, format, checksum) and installs it; this class only downloads.
///
/// - The finished file is moved to the `.part` path Kotlin gave before the delegate returns (iOS deletes its
///   temporary copy right after).
/// - A result that arrives while Kotlin is not listening yet (a background relaunch) is kept in UserDefaults and
///   handed over by `attach`.
/// - A download iOS cancelled (the app was closed from the app switcher, or a network error) keeps its resume data, so
///   the next start continues where it stopped instead of starting over.
/// - The Hugging Face token (Authorization header) is only kept in memory.
final class ModelDownloadSession: NSObject, ModelDownloadBridge, URLSessionDownloadDelegate {
    static let shared = ModelDownloadSession()

    /// Recreates the session at launch so iOS delivers the events of downloads from an earlier launch, then lets
    /// Kotlin reattach running downloads and install finished ones (also during a background relaunch).
    static func register() {
        ModelDownloadRegistry.shared.bridge = shared
        shared.activate()
        IosLocalModels.shared.attachBackgroundDownloads()
    }

    /// The app delegate's `handleEventsForBackgroundURLSession`: [completion] runs once the session delivered every
    /// event (urlSessionDidFinishEvents), so iOS can take a new snapshot and suspend the app again.
    func handleEvents(forSession identifier: String, completion: @escaping () -> Void) {
        guard identifier == sessionIdentifier else {
            completion()
            return
        }
        // The session is created at launch (register), so its events may all be delivered before iOS calls this.
        let alreadyDone: Bool = locked {
            if eventsDeliveredWithoutHandler {
                eventsDeliveredWithoutHandler = false
                return true
            }
            backgroundCompletion = completion
            return false
        }
        activate()
        if alreadyDone { DispatchQueue.main.async(execute: completion) }
    }

    /// Kotlin's IosLocalModels.SWIFT_CANCELLED_MESSAGE: a download the user cancelled.
    private static let cancelledMessage = "cancelled"
    private static let recordsKey = "cyanbridge.modelDownloads.records"
    private static let outcomesKey = "cyanbridge.modelDownloads.outcomes"
    /// At most one progress event per download this often (Kotlin also throttles the Live Activity).
    private static let progressInterval: TimeInterval = 0.5

    private struct Record: Codable {
        /// The `.part` path, relative to the app's home directory when inside it (the container path can change).
        var part: String
        var url: String
    }

    private struct Outcome: Codable {
        var status: Int
        var error: String
        var saved: Bool
        var interrupted: Bool
    }

    private struct ResumeFile: Codable {
        var url: String
        var data: Data
    }

    private let sessionIdentifier = (Bundle.main.bundleIdentifier ?? "com.fersaiyan.cyanbridge") + ".model-downloads"
    private let lock = NSLock()
    private let delegateQueue: OperationQueue = {
        let queue = OperationQueue()
        queue.maxConcurrentOperationCount = 1
        queue.name = "CyanBridge model downloads"
        return queue
    }()

    // Guarded by `lock`.
    private var session: URLSession?
    private var backgroundCompletion: (() -> Void)?
    private var eventsDeliveredWithoutHandler = false
    private var listener: ModelDownloadListener?
    private var records: [String: Record]
    private var outcomes: [String: Outcome]
    private var authorizations: [String: String] = [:]
    private var userCancelled: Set<String> = []
    private var fromResumeData: Set<String> = []
    private var saved: Set<String> = []
    private var lastProgress: [String: (received: Int64, expected: Int64)] = [:]
    private var lastProgressSent: [String: TimeInterval] = [:]

    private override init() {
        records = Self.load([String: Record].self, key: Self.recordsKey) ?? [:]
        outcomes = Self.load([String: Outcome].self, key: Self.outcomesKey) ?? [:]
        super.init()
    }

    // MARK: - ModelDownloadBridge

    func start(modelId: String, url: String, authorization: String, partPath: String) -> Bool {
        guard let remote = URL(string: url) else { return false }
        let session = activate()
        let resumeData = takeResumeData(modelId: modelId, url: url)
        let task: URLSessionDownloadTask
        if let resumeData {
            task = session.downloadTask(withResumeData: resumeData)
        } else {
            task = session.downloadTask(with: Self.request(remote, authorization: authorization))
        }
        task.taskDescription = modelId
        locked {
            records[modelId] = Record(part: Self.storable(partPath), url: url)
            outcomes[modelId] = nil
            authorizations[modelId] = authorization
            userCancelled.remove(modelId)
            saved.remove(modelId)
            lastProgress[modelId] = nil
            lastProgressSent[modelId] = nil
            if resumeData != nil { fromResumeData.insert(modelId) } else { fromResumeData.remove(modelId) }
            persist()
        }
        task.resume()
        downloadLog("\(resumeData != nil ? "resuming" : "starting") \(modelId)")
        return true
    }

    func cancel(modelId: String) {
        locked { _ = userCancelled.insert(modelId) }
        deleteResumeData(modelId: modelId)
        activate().getAllTasks { [weak self] tasks in
            guard let self else { return }
            let matching = tasks.filter { $0.taskDescription == modelId }
            if matching.isEmpty {
                // Nothing runs for it (a stale record): end it here, or Kotlin would wait forever.
                self.finish(modelId: modelId, outcome: Outcome(status: 0, error: Self.cancelledMessage, saved: false, interrupted: false))
            } else {
                matching.forEach { $0.cancel() }
            }
        }
    }

    func attach(listener: ModelDownloadListener) {
        let deliver: () -> Void = {
            let (running, pending): ([(String, Int64, Int64)], [(String, Outcome)]) = self.locked {
                self.listener = listener
                let pending = self.outcomes.map { ($0.key, $0.value) }
                self.outcomes = [:]
                self.persist()
                let running = self.records.keys.map { id -> (String, Int64, Int64) in
                    let progress = self.lastProgress[id]
                    return (id, progress?.received ?? 0, progress?.expected ?? -1)
                }
                return (running, pending)
            }
            for (id, received, expected) in running {
                listener.onProgress(modelId: id, received: received, expected: expected)
            }
            for (id, outcome) in pending {
                listener.onFinished(
                    modelId: id, httpStatus: Int32(outcome.status), errorMessage: outcome.error,
                    saved: outcome.saved, interrupted: outcome.interrupted
                )
            }
        }
        // Kotlin's state lives on the main thread.
        if Thread.isMainThread { deliver() } else { DispatchQueue.main.async(execute: deliver) }
    }

    // MARK: - URLSessionDownloadDelegate (on delegateQueue, one at a time)

    func urlSession(
        _ session: URLSession,
        downloadTask: URLSessionDownloadTask,
        didWriteData bytesWritten: Int64,
        totalBytesWritten: Int64,
        totalBytesExpectedToWrite: Int64
    ) {
        guard let modelId = downloadTask.taskDescription else { return }
        let now = Date.timeIntervalSinceReferenceDate
        let target: ModelDownloadListener? = locked {
            lastProgress[modelId] = (totalBytesWritten, totalBytesExpectedToWrite)
            if let last = lastProgressSent[modelId], now - last < Self.progressInterval { return nil }
            lastProgressSent[modelId] = now
            return listener
        }
        guard let target else { return }
        DispatchQueue.main.async {
            target.onProgress(modelId: modelId, received: totalBytesWritten, expected: totalBytesExpectedToWrite)
        }
    }

    func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        guard let modelId = downloadTask.taskDescription, let record = locked({ records[modelId] }) else { return }
        let status = (downloadTask.response as? HTTPURLResponse)?.statusCode ?? 0
        // An error page (401, 404...) is not a model: drop it; didCompleteWithError reports the status.
        guard (200...299).contains(status) else { return }
        let part = URL(fileURLWithPath: Self.resolve(record.part))
        let manager = FileManager.default
        do {
            try manager.createDirectory(at: part.deletingLastPathComponent(), withIntermediateDirectories: true)
            if manager.fileExists(atPath: part.path) { try manager.removeItem(at: part) }
            try manager.moveItem(at: location, to: part)
            locked { _ = saved.insert(modelId) }
        } catch {
            downloadLog("could not keep \(modelId): \(error.localizedDescription)")
        }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        guard let modelId = task.taskDescription else { return }
        let status = (task.response as? HTTPURLResponse)?.statusCode ?? 0
        var message = ""
        var interrupted = false
        if let error = error as NSError? {
            let cancelledByUser = locked { userCancelled.contains(modelId) }
            let resumeData = error.userInfo[NSURLSessionDownloadTaskResumeData] as? Data
            if !cancelledByUser, let resumeData, let url = locked({ records[modelId]?.url }) {
                saveResumeData(resumeData, modelId: modelId, url: url)
            }
            let cancelled = error.domain == NSURLErrorDomain && error.code == NSURLErrorCancelled
            if cancelledByUser {
                message = Self.cancelledMessage
            } else if cancelled {
                // iOS cancelled it (app closed from the app switcher, background transfers off...): it can resume.
                interrupted = true
            } else if resumeData == nil, restartFresh(modelId: modelId) {
                // Resume data that no longer works (the signed download link expired): started over instead.
                return
            } else {
                message = error.localizedDescription
            }
            downloadLog("\(modelId) ended: \(error.localizedDescription) (\(error.domain) \(error.code))")
        }
        let wasSaved = locked { saved.contains(modelId) }
        if error == nil && wasSaved { deleteResumeData(modelId: modelId) }
        finish(modelId: modelId, outcome: Outcome(status: status, error: message, saved: wasSaved, interrupted: interrupted))
    }

    func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        let completion: (() -> Void)? = locked {
            let completion = backgroundCompletion
            backgroundCompletion = nil
            eventsDeliveredWithoutHandler = completion == nil
            return completion
        }
        // After the onFinished calls queued above, so Kotlin's file check holds its own background task first.
        DispatchQueue.main.async { completion?() }
    }

    // MARK: - Internals

    @discardableResult
    private func activate() -> URLSession {
        let (session, created): (URLSession, Bool) = locked {
            if let existing = self.session { return (existing, false) }
            let configuration = URLSessionConfiguration.background(withIdentifier: self.sessionIdentifier)
            configuration.isDiscretionary = false
            configuration.sessionSendsLaunchEvents = true
            let made = URLSession(configuration: configuration, delegate: self, delegateQueue: self.delegateQueue)
            self.session = made
            return (made, true)
        }
        if created { scheduleReconcile() }
        return session
    }

    /// Records whose task iOS no longer has (the app was reinstalled, or the event got lost) end as interrupted, so
    /// Kotlin restarts them instead of showing a download that never moves. Runs once the session had time to
    /// deliver the events of an earlier launch.
    private func scheduleReconcile() {
        DispatchQueue.global(qos: .utility).asyncAfter(deadline: .now() + 15) { [weak self] in
            guard let self, let session = self.locked({ self.session }) else { return }
            session.getAllTasks { tasks in
                let live = Set(tasks.compactMap { $0.taskDescription })
                let stale = self.locked { self.records.keys.filter { !live.contains($0) } }
                for id in stale {
                    downloadLog("\(id) has no task any more")
                    self.finish(modelId: id, outcome: Outcome(status: 0, error: "", saved: false, interrupted: true))
                }
            }
        }
    }

    /// Hands the result to Kotlin, or keeps it for `attach` when nobody listens yet.
    private func finish(modelId: String, outcome: Outcome) {
        let target: ModelDownloadListener? = locked {
            guard records[modelId] != nil || outcome.error == Self.cancelledMessage else { return nil }
            records[modelId] = nil
            authorizations[modelId] = nil
            userCancelled.remove(modelId)
            fromResumeData.remove(modelId)
            saved.remove(modelId)
            lastProgress[modelId] = nil
            lastProgressSent[modelId] = nil
            if listener == nil { outcomes[modelId] = outcome }
            persist()
            return listener
        }
        guard let target else { return }
        DispatchQueue.main.async {
            target.onFinished(
                modelId: modelId, httpStatus: Int32(outcome.status), errorMessage: outcome.error,
                saved: outcome.saved, interrupted: outcome.interrupted
            )
        }
    }

    /// A download that started from resume data failed: start it once more from the beginning.
    private func restartFresh(modelId: String) -> Bool {
        let retry: (Record, String)? = locked {
            guard fromResumeData.contains(modelId), let record = records[modelId], let authorization = authorizations[modelId]
            else { return nil }
            return (record, authorization)
        }
        guard let retry else { return false }
        let (record, authorization) = retry
        deleteResumeData(modelId: modelId)
        downloadLog("resume of \(modelId) failed, starting over")
        return start(modelId: modelId, url: record.url, authorization: authorization, partPath: Self.resolve(record.part))
    }

    private func persist() {
        let defaults = UserDefaults.standard
        defaults.set(try? JSONEncoder().encode(records), forKey: Self.recordsKey)
        defaults.set(try? JSONEncoder().encode(outcomes), forKey: Self.outcomesKey)
    }

    private func locked<T>(_ body: () throws -> T) rethrows -> T {
        lock.lock()
        defer { lock.unlock() }
        return try body()
    }

    private static func load<T: Decodable>(_ type: T.Type, key: String) -> T? {
        guard let data = UserDefaults.standard.data(forKey: key) else { return nil }
        return try? JSONDecoder().decode(type, from: data)
    }

    private static func request(_ url: URL, authorization: String) -> URLRequest {
        var request = URLRequest(url: url)
        if !authorization.isEmpty { request.setValue(authorization, forHTTPHeaderField: "Authorization") }
        return request
    }

    private static func storable(_ path: String) -> String {
        let home = NSHomeDirectory()
        return path.hasPrefix(home + "/") ? "~" + String(path.dropFirst(home.count)) : path
    }

    private static func resolve(_ stored: String) -> String {
        stored.hasPrefix("~/") ? NSHomeDirectory() + String(stored.dropFirst()) : stored
    }

    // MARK: - Resume data (Library/Caches/model-download-resume)

    private static var resumeDirectory: URL {
        FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
            .appendingPathComponent("model-download-resume", isDirectory: true)
    }

    private static func resumeFile(_ modelId: String) -> URL {
        let name = modelId.addingPercentEncoding(withAllowedCharacters: .alphanumerics) ?? "model"
        return resumeDirectory.appendingPathComponent(name + ".resume")
    }

    private func saveResumeData(_ data: Data, modelId: String, url: String) {
        do {
            try FileManager.default.createDirectory(at: Self.resumeDirectory, withIntermediateDirectories: true)
            try JSONEncoder().encode(ResumeFile(url: url, data: data)).write(to: Self.resumeFile(modelId), options: .atomic)
        } catch {
            downloadLog("could not keep the resume data of \(modelId): \(error.localizedDescription)")
        }
    }

    /// The saved resume data of [modelId] for the same URL, removed from disk (a new task gets new data when it stops).
    private func takeResumeData(modelId: String, url: String) -> Data? {
        let file = Self.resumeFile(modelId)
        defer { try? FileManager.default.removeItem(at: file) }
        guard let encoded = try? Data(contentsOf: file),
              let saved = try? JSONDecoder().decode(ResumeFile.self, from: encoded),
              saved.url == url else { return nil }
        return saved.data
    }

    private func deleteResumeData(modelId: String) {
        try? FileManager.default.removeItem(at: Self.resumeFile(modelId))
    }
}

/// Into the app's debug log (Settings ▸ Send debug logs, Documents/cyanbridge-debug.log) and the device console.
private func downloadLog(_ message: String) {
    PlatformLogger.shared.i(tag: "ModelDownloadSession", message: message)
}
