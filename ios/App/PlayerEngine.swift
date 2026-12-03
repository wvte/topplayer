import AVFoundation
import TopplayerCore
#if os(macOS)
import AppKit
#else
import UIKit
#endif

/// Chooses the engine per stream: Apple's player for HLS, mp4 and mov (picture in picture, AirPlay), VLC for the rest
/// (mkv, avi, raw MPEG-TS ...). If Apple's player fails on a stream, VLC takes over by itself.
final class PlayerEngine: NSObject {
    let view = PlatformView()
    private let av: AVEngine
    private let vlc: VLCEngine
    private enum Active { case none, av, vlc }
    private var active: Active = .none
    private var lastArgs: [String: Any] = [:]
    private let emit: (String, [String: Any]) -> Void
    private let relay = Relay()

    /// Sees every event of the engines on its way to the page (for the watchdog).
    private final class Relay {
        weak var hub: PlayerEngine?
        var out: ((String, [String: Any]) -> Void)?
        func send(_ n: String, _ d: [String: Any]) {
            guard Thread.isMainThread else { DispatchQueue.main.async { [weak self] in self?.send(n, d) }; return }
            hub?.observe(n, d)
            if n == "player.error", let h = hub, h.swallowEngineError(d) { return }
            out?(n, d)
        }
    }

    // MARK: watchdog
    // A stream that never shows a picture used to leave the page waiting forever. Now: no progress within a few seconds
    // on Apple's player means VLC gets a go; nothing on VLC either (or a stall that lasts) ends with an error the page
    // shows with a code, after a quick look at what the server answers.

    private var timer: Timer?
    private var startedAt = Date()
    private var lastProgress = Date()
    private var lastPos: Int64 = -1
    private var started = false
    private var userPaused = false
    private var triedVLC = false
    private var failed = false
    private var vlcError: String?
    /// how often this stream was refused and tried again (a server often still counts the stream before for a moment)
    private var refusals = 0
    /// Servers where Apple's player failed and VLC then played: their streams go to VLC straight away from then on.
    private var vlcHosts: Set<String> = []
    /// whether Apple's player showed a picture (a size) for this stream, and since when its clock runs
    private var sawVideo = false
    private var playingSince: Date?
    /// Streams where Apple's player gave sound without a picture (MPEG-2 and other formats it cannot show): VLC plays
    /// them from then on.
    private var vlcURLs: Set<String> = []
    private var noVideoSwitch = false
    /// answers that mean "not now": too many connections, busy, blocked for a moment
    private static let notNow: Set<Int> = [403, 429, 458, 509, 512]
    private static let startAV: TimeInterval = 12
    private static let startVLC: TimeInterval = 25
    private static let stall: TimeInterval = 45
    /// how long Apple's player may play sound without a picture before VLC takes over
    private static let noPicture: TimeInterval = 4
    private static let startAVLive: TimeInterval = 10
    private static let startVLCLive: TimeInterval = 20

    /// Xtream servers give every live channel as HLS too (same address, .m3u8): Apple's player starts that fastest.
    /// Both forms are handled: /live/U/P/123.ts and the short /U/P/123 that m3u lists with output=ts use.
    static func hlsVariant(_ s: String) -> String? {
        guard var c = URLComponents(string: s), c.query == nil else { return nil }
        let parts = c.percentEncodedPath.split(separator: "/", omittingEmptySubsequences: true).map(String.init)
        func isId(_ x: String) -> Bool { !x.isEmpty && x.allSatisfy { $0.isNumber } }
        if parts.count == 4, parts[0] == "live", parts[3].hasSuffix(".ts"), isId(String(parts[3].dropLast(3))) {
            c.percentEncodedPath = "/live/" + parts[1] + "/" + parts[2] + "/" + String(parts[3].dropLast(3)) + ".m3u8"
        } else if parts.count == 3, isId(parts[2]), !["live", "movie", "series"].contains(parts[0]) {
            c.percentEncodedPath = "/live/" + parts.joined(separator: "/") + ".m3u8"
        } else {
            return nil
        }
        return c.string
    }

    private func armWatchdog() {
        timer?.invalidate()
        startedAt = Date(); lastProgress = Date(); lastPos = -1
        started = false; userPaused = false; failed = false; vlcError = nil
        timer = Timer.scheduledTimer(withTimeInterval: 1, repeats: true) { [weak self] _ in self?.tick() }
    }

    fileprivate func observe(_ n: String, _ d: [String: Any]) {
        if n == "player.video", ((d["w"] as? NSNumber)?.intValue ?? (d["w"] as? Int) ?? 0) > 0 { sawVideo = true; return }
        guard n == "player.time", let pos = (d["pos"] as? NSNumber)?.int64Value ?? (d["pos"] as? Int64) else { return }
        // started = the clock moved forward (a resume position alone is not a picture)
        if lastPos >= 0, pos > lastPos {
            if !started, active == .vlc, triedVLC, !noVideoSwitch, let h = Self.host(lastArgs), vlcHosts.insert(h).inserted {
                AppLog.add("afspelen: \(h) speelt met VLC en niet met de Apple speler, VLC gaat daar voortaan eerst")
            }
            if !started { playingSince = Date() }
            started = true
            lastProgress = Date()
        }
        lastPos = pos
    }

    /// VLC's own "cannot play" ends the attempt here, so the page gets one error with a code instead of two.
    fileprivate func swallowEngineError(_ d: [String: Any]) -> Bool {
        guard active == .vlc, !started, !lastArgs.isEmpty, (d["retry"] as? Bool) != true else { return false }
        vlcError = d["msg"] as? String
        fail(reason: "VLC")
        return true
    }

    private func tick() {
        guard !lastArgs.isEmpty, !failed else { return }
        let live = lastArgs["live"] as? Bool ?? false
        let now = Date()
        if !started {
            let waited = now.timeIntervalSince(startedAt)
            if active == .av, waited > (live ? Self.startAVLive : Self.startAV) {
                if !switchToVLC() { fail(reason: "START") }
            } else if active == .vlc, waited > (live ? Self.startVLCLive : Self.startVLC) {
                fail(reason: "START")
            }
        } else if active == .av, !sawVideo, let since = playingSince, now.timeIntervalSince(since) > Self.noPicture {
            // Apple's player plays the sound but shows no picture: a video format it cannot show. VLC can.
            let u = lastArgs["url"] as? String ?? ""
            AppLog.add("afspelen: geluid zonder beeld bij de Apple speler (\(URL(string: u)?.host ?? "?")), VLC neemt het over")
            if !u.isEmpty { vlcURLs.insert(u) }
            if !live, lastPos > 0 { lastArgs["start"] = lastPos }
            noVideoSwitch = true
            _ = switchToVLC()
        } else if !live, !userPaused, PlayerEngine.appActive, now.timeIntervalSince(lastProgress) > Self.stall {
            fail(reason: "STALL")
        }
    }

    private func fail(reason: String) {
        guard !failed else { return }
        failed = true
        timer?.invalidate()
        let args = lastArgs
        let engine = active == .vlc ? "vlc" : "av"
        let urlString = args["url"] as? String ?? ""
        let ua = (args["ua"] as? String).flatMap { $0.isEmpty ? nil : $0 } ?? "VLC/3.0.20 LibVLC/3.0.20"
        Self.probe(urlString, ua: ua) { [weak self] status, type, netErr, serverText in
            guard let self = self, !self.lastArgs.isEmpty, (self.lastArgs["url"] as? String) == urlString else { return }
            let u = URL(string: urlString)
            // "not now" right at the start: wait a moment and try again, twice, before showing an error
            if let st = status, !self.started, Self.notNow.contains(st) || st >= 500, self.refusals < 2 {
                self.refusals += 1
                let wait: Double = self.refusals == 1 ? 3 : 6
                AppLog.add("afspelen: \(u?.host ?? "?") zegt HTTP \(st), over \(Int(wait)) s opnieuw (\(self.refusals)/2)")
                self.av.stop(); self.vlc.stop(); self.show(.none)
                self.emit("player.error", ["code": -1, "name": "", "msg": "De server is nog bezet, even wachten", "retry": true, "attempt": self.refusals])
                DispatchQueue.main.asyncAfter(deadline: .now() + wait) { [weak self] in
                    guard let self = self, (self.lastArgs["url"] as? String) == urlString else { return }
                    self.begin(args)
                }
                return
            }
            let ext = (u?.pathExtension ?? "").lowercased()
            let code: String
            var msg: String
            if let e = netErr {
                code = "TP-NET\(abs(e))"
                msg = e == NSURLErrorTimedOut ? "De server reageert niet" : "Geen verbinding met de server"
            } else if let st = status, st >= 400 {
                code = "TP-\(st)"
                switch st {
                case 401, 403: msg = "De server weigert deze aflevering (te veel verbindingen of geen toegang)"
                case 404, 410: msg = "Deze aflevering bestaat niet (meer) op de server"
                case 429: msg = "De server heeft het te druk"
                default: msg = st >= 500 ? "Fout op de server" : "De server geeft een fout"
                }
            } else {
                code = reason == "STALL" ? "TP-STALL" : reason == "VLC" ? "TP-VLC" : "TP-START"
                msg = reason == "STALL" ? "Het beeld bleef te lang stilstaan" : "De server stuurt wel iets, maar het beeld start niet"
                if let ve = self.vlcError, !ve.isEmpty, reason == "VLC" { msg = ve }
            }
            var detail = [engine == "vlc" ? "VLC" : "Apple"]
            if self.triedVLC && engine == "vlc" { detail.insert("Apple", at: 0) }
            var info = detail.joined(separator: " + ")
            if !ext.isEmpty { info += " · ." + ext }
            if let st = status { info += " · HTTP \(st)" }
            if let t = type, !t.isEmpty { info += " · " + (t.split(separator: ";").first.map(String.init) ?? t) }
            if let st = status, let said = serverText, said.count > "HTTP \(st)".count {
                info += " · \"" + String(said.dropFirst("HTTP \(st): ".count)) + "\""
            }
            AppLog.add("afspelen mislukt: \(code) · \(info)")
            if let h = u?.host { info += " · " + h }
            self.av.stop(); self.vlc.stop(); self.lastArgs = [:]; self.show(.none)
            self.emit("player.error", ["code": code, "name": code, "msg": msg, "info": info, "engine": engine, "fatal": true, "retry": false, "attempt": 0])
        }
    }

    /// Asks the server for the first bytes: says whether it answers, with which status and type. Over our own socket
    /// first, the way the players connect (not through iCloud Private Relay, which some providers refuse); through
    /// URLSession for https or when the socket cannot connect.
    private static func probe(_ s: String, ua: String, done: @escaping (Int?, String?, Int?, String?) -> Void) {
        if s.lowercased().hasPrefix("http://") {
            DispatchQueue.global(qos: .userInitiated).async {
                if case let .answer(st, type, text)? = try? DirectHTTP.probe(s, ua: ua) {
                    DispatchQueue.main.async { done(st, type, nil, text) }
                } else {
                    systemProbe(s, ua: ua, done: done)
                }
            }
            return
        }
        systemProbe(s, ua: ua, done: done)
    }

    private static func systemProbe(_ s: String, ua: String, done: @escaping (Int?, String?, Int?, String?) -> Void) {
        guard let u = URL(string: s), u.scheme?.hasPrefix("http") == true else { DispatchQueue.main.async { done(nil, nil, nil, nil) }; return }
        var r = URLRequest(url: u, timeoutInterval: 8)
        r.setValue("bytes=0-1023", forHTTPHeaderField: "Range")
        r.setValue(ua, forHTTPHeaderField: "User-Agent")
        URLSession.shared.dataTask(with: r) { _, resp, err in
            let h = resp as? HTTPURLResponse
            let ne = (err as NSError?).map { $0.code }
            DispatchQueue.main.async { done(h?.statusCode, h?.value(forHTTPHeaderField: "Content-Type"), h == nil ? ne : nil, nil) }
        }.resume()
    }

    init(emit: @escaping (String, [String: Any]) -> Void) {
        self.emit = emit
        relay.out = emit
        let r = relay
        av = AVEngine(emit: { r.send($0, $1) })
        vlc = VLCEngine(emit: { r.send($0, $1) })
        super.init()
        relay.hub = self
        #if os(macOS)
        view.wantsLayer = true
        view.layer?.backgroundColor = NSColor.black.cgColor
        #else
        view.backgroundColor = .black
        #endif
        view.isHidden = true
        for v in [av.view, vlc.view] {
            v.frame = view.bounds
            v.followParentSize()
            v.isHidden = true
            view.addSubview(v)
        }
        av.fallback = { [weak self] in self?.switchToVLC() ?? false }
    }

    private static let appleFormats: Set<String> = ["m3u8", "m3u", "mp4", "m4v", "mov", "mp3", "m4a", "aac"]

    private func prefersApple(_ a: [String: Any]) -> Bool {
        let u = (a["url"] as? String ?? "").lowercased()
        let path = u.split(separator: "?").first.map(String.init) ?? u
        let ext = path.split(separator: ".").last.map(String.init) ?? ""
        return PlayerEngine.appleFormats.contains(ext)
    }

    private func show(_ which: Active) {
        active = which
        av.view.isHidden = which != .av
        vlc.view.isHidden = which != .vlc
        view.isHidden = which == .none
    }

    private func switchToVLC() -> Bool {
        guard active == .av, !lastArgs.isEmpty else { return false }
        av.stop()
        triedVLC = true
        started = false
        playingSince = nil
        startedAt = Date(); lastProgress = Date(); lastPos = -1
        show(.vlc)
        vlc.play(lastArgs)
        return true
    }

    // MARK: control

    private static func host(_ a: [String: Any]) -> String? {
        URL(string: a["url"] as? String ?? "")?.host
    }

    func play(_ a: [String: Any]) {
        refusals = 0
        begin(a)
    }

    private func begin(_ a: [String: Any]) {
        lastArgs = a
        if let v = (a["volume"] as? NSNumber)?.floatValue { setVolume(v) }
        triedVLC = false
        armWatchdog()
        #if os(iOS)
        try? AVAudioSession.sharedInstance().setCategory(.playback, mode: .moviePlayback)
        try? AVAudioSession.sharedInstance().setActive(true)
        #endif
        // stop the other engine without telling the page that playback ended
        var forced = a["engine"] as? String
        let live = a["live"] as? Bool ?? false
        if forced == nil, let h = Self.host(a), vlcHosts.contains(h) { forced = "vlc" }
        if forced == nil, let u = a["url"] as? String, vlcURLs.contains(u) { forced = "vlc" }
        sawVideo = false
        playingSince = nil
        noVideoSwitch = false
        if live, forced != "vlc", let hls = Self.hlsVariant(a["url"] as? String ?? "") {
            // the HLS form with Apple's player first; the address as listed goes to VLC if that does not work
            var b = a
            b["url"] = hls
            vlc.stop()
            show(.av)
            av.play(b)
        } else if forced == "av" || (forced != "vlc" && prefersApple(a)) {
            vlc.stop()
            show(.av)
            av.play(a)
        } else {
            av.stop()
            show(.vlc)
            vlc.play(a)
        }
    }

    func stop() {
        timer?.invalidate()
        av.stop()
        vlc.stop()
        lastArgs = [:]
        show(.none)
    }

    func pause() { userPaused = true; active == .vlc ? vlc.pause() : av.pause() }
    func resume() { userPaused = false; lastProgress = Date(); active == .vlc ? vlc.resume() : av.resume() }
    func toggle() { userPaused.toggle(); lastProgress = Date(); active == .vlc ? vlc.toggle() : av.toggle() }
    func seekTo(_ ms: Int64) { lastProgress = Date(); active == .vlc ? vlc.seekTo(ms) : av.seekTo(ms) }
    func seekBy(_ ms: Int64) { lastProgress = Date(); active == .vlc ? vlc.seekBy(ms) : av.seekBy(ms) }
    func setSpeed(_ s: Float) { active == .vlc ? vlc.setSpeed(s) : av.setSpeed(s) }
    /// The app's own volume (Mac), 0 to 100, for both players and for what plays next.
    func setVolume(_ v: Float) { av.setVolume(v); vlc.setVolume(v) }
    func setAspect(_ mode: String, zoom: Float) { active == .vlc ? vlc.setAspect(mode, zoom: zoom) : av.setAspect(mode, zoom: zoom) }
    func configure(_ a: [String: Any]) { av.configure(a); vlc.configure(a) }
    func tracks() -> [String: Any] { active == .vlc ? vlc.tracks() : av.tracks() }
    func selectTrack(type: String, id: String) { active == .vlc ? vlc.selectTrack(type: type, id: id) : av.selectTrack(type: type, id: id) }
    func togglePictureInPicture() { if active == .av { av.togglePictureInPicture() } }

    func setRect(x: Double, y: Double, w: Double, h: Double, visible: Bool) { view.isHidden = active == .none }

    /// The app is in front (a stall only counts then).
    static var appActive: Bool {
        #if os(macOS)
        return true // a Mac keeps playing in the background, so a stall is a stall
        #else
        return UIApplication.shared.applicationState == .active
        #endif
    }
}
