import AppKit
import AVFoundation
import Combine
import NaturalLanguage
import YallmoBuddyCore

/// Do not follow redirects to an engine or host the operator did not select.
private final class SpeechSessionDelegate: NSObject, URLSessionTaskDelegate {
    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
}

/// In-memory selection/practice and a single cancellable synthesis/playback owner. No history or blobs.
@MainActor
final class ReadAloudTeacher: NSObject, ObservableObject, AVAudioPlayerDelegate {
    @Published var endpoint = UserDefaults.standard.string(forKey: "speechEndpoint") ?? "http://127.0.0.1:6017" {
        didSet {
            guard endpoint != oldValue else { return }
            stop(); voices = []; model = ""; voice = ""
            UserDefaults.standard.removeObject(forKey: "speechModel")
            UserDefaults.standard.set(endpoint, forKey: "speechEndpoint")
        }
    }
    @Published private(set) var model = UserDefaults.standard.string(forKey: "speechModel") ?? ""
    @Published private(set) var voices: [LocalVoice] = []
    @Published var voice = UserDefaults.standard.string(forKey: "speechVoice") ?? "" {
        didSet { if voice != oldValue && !settingDiscoveredVoice { stop() }; UserDefaults.standard.set(voice, forKey: "speechVoice") }
    }
    @Published var speed = UserDefaults.standard.object(forKey: "speechSpeed") as? Double ?? 1 {
        didSet { if speed != oldValue { stop() }; UserDefaults.standard.set(speed, forKey: "speechSpeed") }
    }
    @Published var shortcutKey = UserDefaults.standard.string(forKey: "speechShortcut") ?? "R" {
        didSet { UserDefaults.standard.set(shortcutKey, forKey: "speechShortcut"); onShortcutChanged?() }
    }
    @Published var text = "" {
        didSet { if text != oldValue { practiceTranscript = "" } }
    }
    @Published var practiceTranscript = ""
    @Published private(set) var status = "Select text in another app and press ⌥⌘R, or enter practice text below."
    @Published private(set) var active = false
    @Published private(set) var paused = false
    @Published private(set) var loading = false
    @Published private(set) var sentence = 0
    @Published private(set) var sentenceCount = 0
    var onShortcutChanged: (() -> Void)?
    var onRead: (() -> Void)?
    private var settingDiscoveredVoice = false
    private var task: Task<Void, Never>?
    private var operation: UUID?
    private var player: AVAudioPlayer?
    private var clips: [SpeechClip] = []
    private var clipIndex = 0
    private var nextSynthesis = 0
    private var buffer = SpeechLookaheadBuffer()
    private var activeEndpoint: URL?
    private var activeModel = ""
    private var activeVoice = ""
    private var activeSpeed = 1.0
    private let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil; config.httpCookieStorage = nil; config.urlCredentialStorage = nil
        config.timeoutIntervalForRequest = 15; config.timeoutIntervalForResource = 120
        return URLSession(configuration: config, delegate: SpeechSessionDelegate(), delegateQueue: nil)
    }()

    func report(_ message: String) { status = message }

    func stop() {
        operation = nil; task?.cancel(); task = nil
        player?.stop(); player?.delegate = nil; player = nil
        active = false; paused = false; loading = false; clips = []; activeEndpoint = nil
        buffer = SpeechLookaheadBuffer(); nextSynthesis = 0
        sentence = 0; sentenceCount = 0
        status = "Stopped. Pending speech was discarded."
    }

    private func fetch(_ request: URLRequest, limit: Int) async throws -> Data {
        try Task.checkCancellation()
        let (bytes, response) = try await session.bytes(for: request)
        guard let http = response as? HTTPURLResponse else { throw SpeechFailure("Invalid speech response.") }
        guard http.statusCode == 200 else {
            switch http.statusCode {
            case 404: throw SpeechFailure("Model or voice not found. Discover voices and choose an installed voice.")
            case 413: throw SpeechFailure("The provider rejected the clip length. Try a shorter selection.")
            case 503: throw SpeechFailure("The speech service is busy. Press Read aloud to try again.")
            default: throw SpeechFailure("Speech service returned HTTP \(http.statusCode). Check its configuration.")
            }
        }
        if http.expectedContentLength > Int64(limit) { throw SpeechFailure("Speech response exceeds the size limit.") }
        var data = Data()
        for try await byte in bytes {
            try Task.checkCancellation()
            guard data.count < limit else { throw SpeechFailure("Speech response exceeds the size limit.") }
            data.append(byte)
        }
        return data
    }

    private func discover(at url: URL, id: UUID) async throws {
        let models = try SpeechEndpoint.models(try await fetch(URLRequest(url: url.appendingPathComponent("v1/models")), limit: 65_536))
        var components = URLComponents(url: url.appendingPathComponent("v1/voices"), resolvingAgainstBaseURL: false)!
        components.queryItems = [URLQueryItem(name: "model", value: models[0])]
        let found = try SpeechEndpoint.voices(try await fetch(URLRequest(url: components.url!), limit: 262_144), model: models[0])
        guard operation == id, !Task.isCancelled else { throw CancellationError() }
        model = models[0]; voices = found
        UserDefaults.standard.set(model, forKey: "speechModel")
        settingDiscoveredVoice = true
        if voice.isEmpty { voice = found.first(where: { $0.id == "af_heart" })?.id ?? found[0].id }
        settingDiscoveredVoice = false
        guard found.contains(where: { $0.id == voice }) else {
            throw SpeechFailure("The saved voice is no longer installed. Choose a discovered voice; no fallback was used.")
        }
    }

    func discoverVoices() {
        stop(); let id = UUID(); operation = id; loading = true; status = "Discovering voices…"
        task = Task { [weak self] in
            guard let self else { return }
            do {
                try await discover(at: SpeechEndpoint.parse(endpoint), id: id)
                guard operation == id else { return }
                loading = false; status = "\(voices.count) voices available from \(model)."
            } catch { failed(error, id: id) }
        }
    }

    func testVoice() { read("Hello! I am your read-aloud teacher. Listen, pause, and repeat at your own pace.", replaceText: false) }

    func read(_ value: String, replaceText: Bool = true) {
        stop()
        guard !value.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty else { status = "Select or enter some text first."; return }
        guard value.unicodeScalars.count <= 50_000 else { status = "Please select at most 50,000 code points at a time."; return }
        if replaceText { text = value; practiceTranscript = "" }
        let id = UUID(); operation = id; active = true; loading = true; status = "Preparing teacher voice…"
        onRead?()
        task = Task { [weak self] in
            guard let self else { return }
            do {
                let url = try SpeechEndpoint.parse(endpoint)
                if voices.isEmpty { try await discover(at: url, id: id) }
                guard operation == id, !Task.isCancelled else { return }
                guard voices.contains(where: { $0.id == self.voice && $0.model == self.model }) else { throw SpeechFailure("Discover and select an installed voice first.") }
                let tokenizer = NLTokenizer(unit: .sentence); tokenizer.string = value
                var sentences: [String] = []
                var cursor = value.startIndex
                tokenizer.enumerateTokens(in: value.startIndex..<value.endIndex) { range, _ in
                    sentences.append(String(value[cursor..<range.upperBound])); cursor = range.upperBound
                    return true
                }
                if sentences.isEmpty { sentences = [value] }
                else if cursor < value.endIndex { sentences[sentences.count - 1] += String(value[cursor...]) }
                clips = try SpeechText.clips(sentences: sentences, model: model, voice: voice, speed: speed)
                sentenceCount = sentences.count; clipIndex = 0; nextSynthesis = 0
                activeEndpoint = url; activeModel = model; activeVoice = voice; activeSpeed = speed
                try await fillBuffer(id: id)
            } catch { failed(error, id: id) }
        }
    }

    /// One producer runs independently of playback, filling only the bounded pending queue.
    private func fillBuffer(id: UUID) async throws {
        guard operation == id, let url = activeEndpoint else { return }
        while operation == id, !Task.isCancelled, buffer.canRequest {
            while clips.indices.contains(nextSynthesis), clips[nextSynthesis].text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                nextSynthesis += 1
            }
            guard clips.indices.contains(nextSynthesis) else { break }
            let index = nextSynthesis
            if player == nil {
                sentence = clips[index].sentence + 1; loading = true
                updatePlaybackStatus()
            }
            var request = URLRequest(url: url.appendingPathComponent("v1/audio/speech"))
            request.httpMethod = "POST"; request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.setValue("audio/wav", forHTTPHeaderField: "Accept")
            request.httpBody = try SpeechText.body(model: activeModel, voice: activeVoice, input: clips[index].text, speed: activeSpeed)
            let data = try await fetch(request, limit: SpeechWav.maxBytes)
            guard operation == id, !Task.isCancelled else { return }
            try buffer.append(index: index, data: data)
            nextSynthesis = index + 1
            // Start the first ready clip immediately; synthesize subsequent clips while it plays.
            if player == nil { try playNextBufferedClip() }
        }
        guard operation == id, !Task.isCancelled else { return }
        task = nil
        if player == nil { try playNextBufferedClip() }
    }

    private func startPrefetch(id: UUID) {
        guard operation == id, task == nil, buffer.canRequest, nextSynthesis < clips.count else { return }
        task = Task { [weak self] in
            guard let self else { return }
            do { try await fillBuffer(id: id) } catch { failed(error, id: id) }
        }
    }

    private func playNextBufferedClip() throws {
        guard player == nil else { return }
        guard let item = buffer.popFirst() else {
            if nextSynthesis >= clips.count {
                stop(); status = "Finished. Choose Record practice to repeat the text."
            } else {
                loading = true; sentence = clips[nextSynthesis].sentence + 1
                updatePlaybackStatus()
            }
            return
        }
        clipIndex = item.index; sentence = clips[clipIndex].sentence + 1
        let audio = try AVAudioPlayer(data: item.data); player = audio; audio.delegate = self
        guard audio.prepareToPlay() else { throw SpeechFailure("Could not prepare speech playback.") }
        loading = false
        if !paused, !audio.play() { throw SpeechFailure("Could not start speech playback.") }
        updatePlaybackStatus()
    }

    private func updatePlaybackStatus() {
        if paused { status = "Paused — sentence \(sentence) of \(sentenceCount)." }
        else if loading { status = "Preparing sentence \(sentence) of \(sentenceCount)…" }
        else { status = "Reading sentence \(sentence) of \(sentenceCount)." }
    }

    func togglePause() {
        guard active else { return }
        paused.toggle()
        if paused { player?.pause() }
        else if let player, !player.play() { stop(); status = "Could not resume playback."; return }
        updatePlaybackStatus()
    }

    func navigate(_ delta: Int) {
        guard active, !clips.isEmpty else { return }
        let target = max(0, min(sentenceCount - 1, sentence - 1 + delta))
        guard let index = clips.firstIndex(where: { $0.sentence == target }) else { return }
        task?.cancel(); task = nil; player?.stop(); player?.delegate = nil; player = nil
        buffer = SpeechLookaheadBuffer()
        let id = UUID(); operation = id; clipIndex = index; nextSynthesis = index
        sentence = target + 1; loading = true; updatePlaybackStatus()
        startPrefetch(id: id)
    }

    nonisolated func audioPlayerDidFinishPlaying(_ player: AVAudioPlayer, successfully flag: Bool) {
        Task { @MainActor [weak self] in
            guard let self, self.player === player, let id = operation else { return }
            guard flag else { failed(SpeechFailure("Speech playback failed."), id: id); return }
            self.player?.delegate = nil; self.player = nil
            do {
                try playNextBufferedClip()
                startPrefetch(id: id)
            } catch { failed(error, id: id) }
        }
    }

    nonisolated func audioPlayerDecodeErrorDidOccur(_ player: AVAudioPlayer, error: Error?) {
        Task { @MainActor [weak self] in
            guard let self, self.player === player, let id = operation else { return }
            failed(SpeechFailure("Speech audio could not be decoded."), id: id)
        }
    }

    private func failed(_ error: Error, id: UUID) {
        guard operation == id else { return }
        stop()
        status = (error as? SpeechFailure)?.message ?? "Could not reach or decode the speech service. Check the URL and running container, then try again."
    }
}
