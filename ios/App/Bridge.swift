import Foundation
#if os(macOS)
import AppKit
#else
import UIKit
#endif
import WebKit
import TopplayerCore

/// Connects the web UI to the native side: same method names and answers as the Android bridge (TPN.request).
final class Bridge: NSObject, WKScriptMessageHandler {
    weak var web: WKWebView?
    let db: Db
    let dbPath: String
    let cacheDir: URL
    var importer: Importer!
    var epg: EpgImporter!
    var xtream: XtreamExtras!
    var player: PlayerEngine!
    /// the screen around the page (iPhone view controller or Mac window)
    weak var host: AppHost?

    private let work = DispatchQueue(label: "tp.bridge", qos: .userInitiated, attributes: .concurrent)
    private let importQueue = DispatchQueue(label: "tp.import", qos: .utility)
    private let defaults = UserDefaults.standard
    private var sleepEndsAt: Int64 = 0
    private var sleepWarnTimer: Timer?
    private var sleepFireTimer: Timer?

    init(web: WKWebView?, db: Db, dbPath: String, cacheDir: URL) {
        self.web = web
        self.db = db
        self.dbPath = dbPath
        self.cacheDir = cacheDir
        super.init()
        importer = Importer(db: db, dbPath: dbPath, cacheDir: cacheDir) { [weak self] n, d in self?.emit(n, d) }
        importer.demoFile = Bundle.main.url(forResource: "demo", withExtension: "m3u")
        epg = EpgImporter(db: db, dbPath: dbPath, cacheDir: cacheDir) { [weak self] n, d in self?.emit(n, d) }
        xtream = XtreamExtras(db: db)
        Net.log = { AppLog.add($0) }
    }

    // MARK: preferences kept for the injected script

    var prefsJSON: String {
        if let s = defaults.string(forKey: "settings") { return s }
        // phones and tablets are smaller than a TV: start with a bigger interface; a Mac window scales like the TV
        #if os(macOS)
        let scale = 1.0
        #else
        let scale = UIDevice.current.userInterfaceIdiom == .pad ? 1.5 : 2.0
        #endif
        return "{\"uiScale\":\(scale),\"startScreen\":\"last\"}"
    }
    var stateJSON: String { defaults.string(forKey: "state") ?? "{}" }

    // MARK: messages from the web page

    func userContentController(_ c: WKUserContentController, didReceive message: WKScriptMessage) {
        guard let m = message.body as? [String: Any], let t = m["t"] as? String else { return }
        switch t {
        case "prefs": defaults.set(m["v"] as? String ?? "{}", forKey: "settings")
        case "state": defaults.set(m["v"] as? String ?? "{}", forKey: "state")
        case "log": NSLog("Topplayer: %@", m["v"] as? String ?? "")
        case "req":
            guard let id = (m["id"] as? NSNumber)?.intValue, let method = m["m"] as? String else { return }
            let json = m["j"] as? String ?? "{}"
            let args = (try? JSONSerialization.jsonObject(with: Data(json.utf8))) as? [String: Any] ?? [:]
            if Bridge.writes.contains(method) {
                writeQueue.async { [weak self] in self?.dispatch(id, method, args, write: true) }
            } else {
                work.async { [weak self] in self?.dispatch(id, method, args) }
            }
        default: break
        }
    }

    // Requests that write go one by one over their own connection. While an import holds the database for writing
    // they wait there (as long as needed) instead of blocking the connection that reading and playing use, so lists
    // stay on screen and things play during a refresh.
    private static let writes: Set<String> = ["fav.toggle", "fav.order", "progress.save", "progress.hide", "progress.watched",
                                              "progress.clear", "recent.add", "history.clear"]
    private let writeQueue = DispatchQueue(label: "tp.write", qos: .userInitiated)
    private lazy var writeDb: Db = {
        guard let d = try? Db(path: dbPath) else { return db }
        d.conn.setBusyTimeout(ms: 600_000)
        return d
    }()

    private func handleWrite(_ m: String, _ a: [String: Any]) throws -> Any? {
        let w = writeDb
        switch m {
        case "fav.toggle": return try w.favToggle(kind: try need(a, "kind"), k: try need(a, "k"), title: s(a, "title"), logo: s(a, "logo"))
        case "fav.order": try w.favOrder(kind: try need(a, "kind"), keys: (a["keys"] as? [String]) ?? [])
        case "progress.save": try w.saveProgress(a)
        case "progress.hide": try w.hideProgress(k: s(a, "k"), seriesK: s(a, "series_k"))
        case "progress.watched": try w.setWatched(k: try need(a, "k"), done: b(a, "done", true), meta: a["meta"] as? [String: Any])
        case "progress.clear": return ["removed": try w.clearProgress(scope: s(a, "scope", "one"), seriesK: s(a, "series_k"), k: s(a, "k"))]
        case "recent.add": try w.addRecent(k: try need(a, "k"), title: s(a, "title"), logo: s(a, "logo"))
        case "history.clear": try w.clearHistory()
        default: return try handle(m, a)
        }
        return nil
    }

    private func dispatch(_ id: Int, _ method: String, _ a: [String: Any], write: Bool = false) {
        var ok = true
        var res = "null"
        let started = Date()
        defer {
            let took = Date().timeIntervalSince(started)
            if took > 2.5 || !ok { AppLog.add((ok ? "" : "fout: ") + method + String(format: " · duurde %.1f s", took) + (ok ? "" : " · " + res)) }
        }
        do {
            res = Bridge.json(write ? try handleWrite(method, a) : try handle(method, a))
        } catch {
            ok = false
            res = Bridge.json((error as? DbError)?.message ?? error.localizedDescription)
        }
        eval("TP.resolve(\(id),\(ok),\(res))")
    }

    static func json(_ v: Any?) -> String {
        guard let v = v, !(v is NSNull) else { return "null" }
        if let d = try? JSONSerialization.data(withJSONObject: v, options: [.fragmentsAllowed]), let s = String(data: d, encoding: .utf8) { return s }
        return "null"
    }

    func eval(_ js: String) {
        DispatchQueue.main.async { [weak self] in self?.web?.evaluateJavaScript(js, completionHandler: nil) }
    }

    func emit(_ name: String, _ data: [String: Any]) {
        if name == "import.done" || name == "epg.done" {
            let who = name == "epg.done" ? "tv gids" : "playlist \((data["pid"] as? NSNumber)?.int64Value ?? (data["pid"] as? Int64 ?? 0))"
            if (data["ok"] as? Bool) == false { AppLog.add(who + " mislukt: " + (data["error"] as? String ?? "?")) }
            if let e = data["api_error"] as? String { AppLog.add(who + ": Xtream API mislukt (" + e + "), m3u gebruikt") }
        }
        let n = Bridge.json(name)
        eval("window.TP&&TP.event(\(n),\(Bridge.json(data)))")
    }

    private func onMain<T>(_ f: @escaping () -> T) -> T {
        if Thread.isMainThread { return f() }
        return DispatchQueue.main.sync(execute: f)
    }

    // MARK: argument helpers

    private func s(_ a: [String: Any], _ k: String, _ d: String = "") -> String { a[k] as? String ?? d }
    private func i(_ a: [String: Any], _ k: String, _ d: Int = 0) -> Int { (a[k] as? NSNumber)?.intValue ?? d }
    private func l(_ a: [String: Any], _ k: String, _ d: Int64 = 0) -> Int64 { (a[k] as? NSNumber)?.int64Value ?? d }
    private func b(_ a: [String: Any], _ k: String, _ d: Bool = false) -> Bool { (a[k] as? NSNumber)?.boolValue ?? d }
    private func need(_ a: [String: Any], _ k: String) throws -> String {
        guard let v = a[k] as? String else { throw DbError(message: "Missing \(k)") }
        return v
    }

    private func refreshAsync(_ id: Int64, epgAfter: Bool) {
        // until it really starts (the guide may still be loading) the page says it is waiting
        emit("import.progress", ["pid": id, "phase": epg.isRunning ? "queued-epg" : "queued"])
        AppLog.add("playlist \(id) verversen: in de wachtrij" + (epg.isRunning ? " (tv gids laadt nog)" : ""))
        background { [self] in
            let t0 = Date()
            AppLog.add("playlist \(id) verversen: gestart")
            importer.refresh(id)
            AppLog.add("playlist \(id) verversen: klaar na \(Int(Date().timeIntervalSince(t0))) s")
            if epgAfter { epgNow() }
        }
    }

    private func epgNow() {
        let t0 = Date()
        AppLog.add("tv gids: gestart")
        epg.refresh()
        AppLog.add("tv gids: klaar na \(Int(Date().timeIntervalSince(t0))) s")
    }

    /// Imports run on their own queue and ask iOS for extra time, so switching apps halfway does not freeze them.
    private func background(_ work: @escaping () -> Void) {
        #if os(macOS)
        importQueue.async { work() } // a Mac does not suspend apps in the background
        #else
        importQueue.async {
            var task = UIBackgroundTaskIdentifier.invalid
            task = UIApplication.shared.beginBackgroundTask(withName: "import") {
                UIApplication.shared.endBackgroundTask(task)
                task = .invalid
            }
            work()
            if task != .invalid { UIApplication.shared.endBackgroundTask(task) }
        }
        #endif
    }

    /// Runs `done` on the main thread once every write asked for so far is in the database (before the Mac app quits).
    func afterWrites(_ done: @escaping () -> Void) {
        writeQueue.async { DispatchQueue.main.async(execute: done) }
    }

    // MARK: platform

    #if os(macOS)
    private var awake: NSObjectProtocol?
    /// The Mac's model name, like "MacBookAir10,1".
    static func macModel() -> String {
        var size = 0
        sysctlbyname("hw.model", nil, &size, nil, 0)
        var buf = [CChar](repeating: 0, count: max(1, size))
        sysctlbyname("hw.model", &buf, &size, nil, 0)
        return String(cString: buf)
    }
    #endif

    /// The screen stays on while something plays.
    private func keepScreenOn(_ on: Bool) {
        #if os(macOS)
        if on, awake == nil {
            awake = ProcessInfo.processInfo.beginActivity(options: [.idleDisplaySleepDisabled, .userInitiated], reason: "Playing video")
        } else if !on, let a = awake {
            ProcessInfo.processInfo.endActivity(a)
            awake = nil
        }
        #else
        UIApplication.shared.isIdleTimerDisabled = on
        #endif
    }

    // MARK: backup

    /// The PIN never leaves the device in a backup.
    static func withoutSecrets(_ json: String) -> [String: Any] {
        var o = ((try? JSONSerialization.jsonObject(with: Data(json.utf8))) as? [String: Any]) ?? [:]
        o["pin"] = nil
        return o
    }

    /// Puts a backup back (same file as the TV app makes): content first, then the settings, keeping the PIN and the
    /// settings lock that are set on this phone. New playlists are loaded afterwards.
    func restoreBackup(_ data: Data, done: @escaping (Bool, String?) -> Void) {
        writeQueue.async { [self] in
            do {
                guard let o = (try JSONSerialization.jsonObject(with: data)) as? [String: Any], (o["app"] as? String) == "Topplayer" else {
                    throw DbError(message: "Dit is geen Topplayer back-up")
                }
                let added = try writeDb.importBackup(o)
                if var restored = o["settings"] as? [String: Any] {
                    let current = ((try? JSONSerialization.jsonObject(with: Data(prefsJSON.utf8))) as? [String: Any]) ?? [:]
                    restored["pin"] = nil
                    restored["lockSettings"] = nil
                    for key in ["pin", "lockSettings"] { if let v = current[key] { restored[key] = v } }
                    if let d = try? JSONSerialization.data(withJSONObject: restored), let str = String(data: d, encoding: .utf8) {
                        defaults.set(str, forKey: "settings")
                    }
                }
                AppLog.add("back-up teruggezet: \(added.count) playlist(s) erbij")
                for id in added { refreshAsync(id, epgAfter: id == added.last) }
                DispatchQueue.main.async { done(true, nil) }
            } catch {
                let msg = (error as? DbError)?.message ?? error.localizedDescription
                AppLog.add("back-up terugzetten mislukt: " + msg)
                DispatchQueue.main.async { done(false, msg) }
            }
        }
    }

    // MARK: dispatcher

    private func handle(_ m: String, _ a: [String: Any]) throws -> Any? {
        switch m {
        // app
        case "app.log": return AppLog.all()
        case "app.info":
            let v = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "?"
            #if os(macOS)
            let osv = ProcessInfo.processInfo.operatingSystemVersion
            return ["version": v, "sdk": 0, "device": Bridge.macModel() + " (macOS \(osv.majorVersion).\(osv.minorVersion))", "ip": "", "platform": "mac"]
            #else
            return ["version": v, "sdk": 0, "device": UIDevice.current.model + " (iOS " + UIDevice.current.systemVersion + ")", "ip": "", "platform": "ios"]
            #endif
        case "update.check": return ["available": false, "current": Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? "", "code": 0, "name": "", "size": 0, "notes": ""]
        case "update.install": return ["status": "uptodate"]
        case "app.exit":
            onMain { self.player.stop(); self.host?.exitApp() }
            return nil
        case "app.background":
            DispatchQueue.main.async { self.host?.moveToBackground() }
            return nil
        case "app.fullscreen":
            let on = a["on"] as? Bool
            DispatchQueue.main.async { self.host?.setFullScreen(on) }
            return nil
        case "app.keepScreenOn":
            let on = b(a, "on")
            DispatchQueue.main.async { self.keepScreenOn(on) }
            return nil
        case "app.webBg":
            let c = s(a, "color")
            DispatchQueue.main.async { self.host?.setBackground(hex: c) }
            return nil
        case "app.textInput": return nil
        case "app.haptic":
            #if os(iOS)
            let style = s(a, "style", "light")
            DispatchQueue.main.async { Haptics.tap(style) }
            #endif
            return nil
        case "app.airplay":
            DispatchQueue.main.async { self.host?.showAirPlayPicker() }
            return nil
        case "app.pip":
            DispatchQueue.main.async { self.player.togglePictureInPicture() }
            return nil
        case "app.orientation":
            let landscape = b(a, "landscape")
            DispatchQueue.main.async { self.host?.requestOrientation(landscape: landscape) }
            return nil

        // playlists
        case "pl.list":
            var pls = try db.playlists()
            for k in pls.indices {
                let id = pls[k]["id"] as? Int64 ?? 0
                pls[k]["running"] = importer.isRunning(id)
                pls[k]["xtream"] = XtreamAccount.parse(pls[k]["url"] as? String) != nil
            }
            return pls
        case "pl.add":
            let id = try db.addPlaylist(name: s(a, "name", "Playlist"), url: try need(a, "url"), ua: s(a, "ua"), epgUrl: s(a, "epg_url"), autoHours: i(a, "auto_hours", 24))
            refreshAsync(id, epgAfter: b(a, "epg", true))
            return id
        case "pl.addDemo":
            let id = try db.addPlaylist(name: s(a, "name", "Topplayer testlijst"), url: Importer.demoURL, ua: "", epgUrl: "", autoHours: 0)
            refreshAsync(id, epgAfter: false)
            return id
        case "relay.poll": return [Any]()
        case "pl.update":
            try db.updatePlaylist(l(a, "id"), a)
            return nil
        case "pl.delete":
            try db.deletePlaylist(l(a, "id"))
            try? FileManager.default.removeItem(at: cacheDir.appendingPathComponent("playlist_\(l(a, "id")).m3u"))
            return nil
        case "pl.refresh":
            refreshAsync(l(a, "id"), epgAfter: true)
            return nil
        case "pl.autoRefresh":
            let now = Db.nowMs()
            var n = 0
            for p in try db.playlists() {
                let hours = Int64(p["auto_hours"] as? Int64 ?? 24)
                if (p["enabled"] as? Int64 ?? 1) == 0 || hours <= 0 { continue }
                if now - (p["last_refresh"] as? Int64 ?? 0) > hours * 3_600_000 {
                    // an attempt that was cut off (app left halfway) is not started again on every launch
                    let id = p["id"] as? Int64 ?? 0
                    let tryKey = "pl_try_\(id)"
                    let hasContent = (p["n_live"] as? Int64 ?? 0) + (p["n_movie"] as? Int64 ?? 0) + (p["n_series"] as? Int64 ?? 0) > 0
                    if hasContent, let t = db.kvGet(tryKey).flatMap({ Int64($0) }), now - t < 4 * 3_600_000 { continue }
                    db.kvSet(tryKey, String(now))
                    refreshAsync(id, epgAfter: false)
                    n += 1
                }
            }
            let last = db.kvGet("epg_updated").flatMap { Int64($0) }
            if n > 0 || last == nil || now - last! > 12 * 3_600_000 { background { self.epgNow() } }
            return n
        case "epg.refresh":
            background { self.epgNow() }
            return nil
        case "epg.status":
            // counting the whole guide is slow: the importer keeps the number
            let count = db.kvGet("epg_count").flatMap { Int64($0) } ?? (epg.isRunning ? 0 : db.conn.scalar("SELECT COUNT(*) FROM epg"))
            return ["running": epg.isRunning, "updated": db.kvGet("epg_updated") as Any, "count": count]

        // content
        case "groups": return try db.groups(kind: try need(a, "kind"), includeHidden: b(a, "all"))
        case "groups.pref":
            try db.setGroupPref(kind: try need(a, "kind"), name: try need(a, "name"), a)
            return nil
        case "groups.order":
            try db.setGroupOrder(kind: try need(a, "kind"), names: (a["names"] as? [String]) ?? [])
            return nil
        case "groups.resetOrder":
            try db.resetGroupOrder(kind: try need(a, "kind"))
            return nil
        case "live.list": return try db.liveList(group: s(a, "group"), sort: s(a, "sort"), unlocked: b(a, "unlocked"), offset: i(a, "offset"), limit: i(a, "limit", 5000))
        case "live.byKeys": return try db.liveByKeys((a["keys"] as? [String]) ?? [])
        case "movie.list":
            var o: [String: Any] = ["items": try db.movieList(group: s(a, "group"), sort: s(a, "sort"), unlocked: b(a, "unlocked"), offset: i(a, "offset"), limit: i(a, "limit", 60))]
            if b(a, "count") { o["total"] = db.movieCount(group: s(a, "group"), unlocked: b(a, "unlocked")) }
            return o
        case "movie.get": return try db.movie(try need(a, "k"))
        case "series.list":
            var o: [String: Any] = ["items": try db.seriesList(group: s(a, "group"), sort: s(a, "sort"), unlocked: b(a, "unlocked"), offset: i(a, "offset"), limit: i(a, "limit", 60))]
            if b(a, "count") { o["total"] = db.seriesCount(group: s(a, "group"), unlocked: b(a, "unlocked")) }
            return o
        case "series.get":
            let k = try need(a, "k")
            var err: String?
            do { try xtream.ensureEpisodes(k) } catch { err = (error as? DbError)?.message ?? error.localizedDescription }
            guard var sr = try db.series(k) else { return nil }
            if (sr["episodes"] as? [Row])?.isEmpty ?? true, var mem = xtream.memoryEpisodes(k) {
                // with what was already watched, like the rows from the database
                for i in mem.indices { if let ek = mem[i]["k"] as? String, let p = try? db.progress(ek) { mem[i]["progress"] = p } }
                sr["episodes"] = mem
                err = nil
            }
            if let e = err, (sr["episodes"] as? [Row])?.isEmpty ?? true { sr["xt_error"] = e }
            return sr
        case "episode.get": return try db.episode(try need(a, "k"))
        case "search": return try db.search(try need(a, "q"), unlocked: b(a, "unlocked"), limit: i(a, "limit", 40))
        case "xt.movie": return try xtream.movieInfo(try need(a, "k"))
        case "xt.series": return try xtream.seriesInfo(try need(a, "k"))

        // favourites / progress / recents
        case "fav.list": return try db.favList(kind: try need(a, "kind"), unlocked: b(a, "unlocked"))
        case "fav.keys": return try db.favKeys()
        case "fav.toggle": return try db.favToggle(kind: try need(a, "kind"), k: try need(a, "k"), title: s(a, "title"), logo: s(a, "logo"))
        case "fav.order":
            try db.favOrder(kind: try need(a, "kind"), keys: (a["keys"] as? [String]) ?? [])
            return nil
        case "progress.save":
            try db.saveProgress(a)
            return nil
        case "progress.get": return try db.progress(try need(a, "k"))
        case "progress.hide":
            try db.hideProgress(k: s(a, "k"), seriesK: s(a, "series_k"))
            return nil
        case "progress.watched":
            try db.setWatched(k: try need(a, "k"), done: b(a, "done", true), meta: a["meta"] as? [String: Any])
            return nil
        case "continue": return try db.continueList(limit: i(a, "limit", 20), unlocked: b(a, "unlocked"))
        case "recent.add":
            try db.addRecent(k: try need(a, "k"), title: s(a, "title"), logo: s(a, "logo"))
            return nil
        case "recent.list": return try db.recents(limit: i(a, "limit", 20), unlocked: b(a, "unlocked"))
        case "history.list": return try db.historyList()
        case "progress.clear": return ["removed": try db.clearProgress(scope: s(a, "scope", "one"), seriesK: s(a, "series_k"), k: s(a, "k"))]
        case "history.clear":
            try db.clearHistory()
            return nil
        case "epg.nowNext": return try db.nowNext(chans: (a["chans"] as? [String]) ?? [], now: l(a, "now", Db.nowMs()))
        case "epg.programmes": return try db.programmes(chan: try need(a, "chan"), from: l(a, "from"), to: l(a, "to"))
        case "epg.guide": return try db.guide(chans: (a["chans"] as? [String]) ?? [], from: l(a, "from"), to: l(a, "to"))

        // player (main thread)
        case "player.play":
            onMain { self.player.play(a) }
            return nil
        case "player.stop":
            onMain { self.player.stop() }
            return nil
        case "player.pause":
            DispatchQueue.main.async { self.player.pause() }
            return nil
        case "player.resume":
            DispatchQueue.main.async { self.player.resume() }
            return nil
        case "player.toggle":
            DispatchQueue.main.async { self.player.toggle() }
            return nil
        case "player.seekTo":
            DispatchQueue.main.async { self.player.seekTo(self.l(a, "ms")) }
            return nil
        case "player.seekBy":
            DispatchQueue.main.async { self.player.seekBy(self.l(a, "ms")) }
            return nil
        case "player.volume":
            let v = Float((a["volume"] as? NSNumber)?.doubleValue ?? 100)
            DispatchQueue.main.async { self.player.setVolume(v) }
            return nil
        case "player.speed":
            DispatchQueue.main.async { self.player.setSpeed(Float((a["speed"] as? NSNumber)?.doubleValue ?? 1)) }
            return nil
        case "player.aspect":
            DispatchQueue.main.async { self.player.setAspect(self.s(a, "mode", "fit"), zoom: Float((a["zoom"] as? NSNumber)?.doubleValue ?? 1)) }
            return nil
        case "player.rect":
            let x = (a["x"] as? NSNumber)?.doubleValue ?? 0, y = (a["y"] as? NSNumber)?.doubleValue ?? 0
            let w = (a["w"] as? NSNumber)?.doubleValue ?? 0, h = (a["h"] as? NSNumber)?.doubleValue ?? 0
            let vis = b(a, "visible", true)
            DispatchQueue.main.async { self.host?.setVideoRect(x: x, y: y, w: w, h: h, visible: vis) }
            return nil
        case "player.tracks": return onMain { self.player.tracks() }
        case "player.select":
            DispatchQueue.main.async { self.player.selectTrack(type: self.s(a, "type"), id: self.s(a, "id")) }
            return nil
        case "player.configure":
            DispatchQueue.main.async { self.player.configure(a) }
            return nil

        // sleep timer
        case "sleep.set":
            let minutes = l(a, "minutes"), warn = l(a, "warn", 60)
            return onMain { self.setSleep(minutes: minutes, warn: warn); return self.sleepEndsAt }
        case "sleep.status": return sleepEndsAt
        case "img.prefetch": return nil
        case "server.start": return ["port": 0, "ip": "", "token": ""]
        case "server.stop": return nil
        case "backup.share":
            var o = try db.exportBackup()
            o["settings"] = Bridge.withoutSecrets(prefsJSON)
            o["app"] = "Topplayer"
            o["version"] = Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String ?? ""
            let data = try JSONSerialization.data(withJSONObject: o, options: [.prettyPrinted])
            DispatchQueue.main.async { self.host?.shareBackup(data) }
            return nil
        case "backup.pick":
            DispatchQueue.main.async { self.host?.pickBackup() }
            return nil
        case "backup.export":
            var o = try db.exportBackup()
            o["settings"] = (try? JSONSerialization.jsonObject(with: Data(prefsJSON.utf8))) ?? [String: Any]()
            return o
        default:
            throw DbError(message: "Unknown method \(m)")
        }
    }

    private func setSleep(minutes: Int64, warn: Int64) {
        sleepWarnTimer?.invalidate()
        sleepFireTimer?.invalidate()
        if minutes <= 0 { sleepEndsAt = 0; return }
        let ms = minutes * 60_000
        sleepEndsAt = Db.nowMs() + ms
        if warn > 0 && ms > warn * 1000 {
            sleepWarnTimer = Timer.scheduledTimer(withTimeInterval: Double(ms - warn * 1000) / 1000, repeats: false) { [weak self] _ in
                self?.emit("sleep.warning", ["seconds": warn])
            }
        }
        sleepFireTimer = Timer.scheduledTimer(withTimeInterval: Double(ms) / 1000, repeats: false) { [weak self] _ in
            self?.sleepEndsAt = 0
            self?.emit("sleep.fire", ["at": Db.nowMs()])
        }
    }
}
