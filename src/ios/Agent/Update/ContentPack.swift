//
//  ContentPack.swift
//  MinisApp
//
//  内容热更层（iOS 侧）。和 Android 的 ContentPack.kt 共用一份清单、
//  同一把 ECDSA P-256 公钥：清单从 AtomGit（主）/ GitHub（备）拉，验签，
//  逐文件 sha256，原子切换目录，然后把官方 skills 导进 SkillStore。
//
//  边界（刻意收窄，别放宽）：
//  - 只下发数据：markdown / json / html 这类文本。Apple 2.5.2 禁止下载
//    可执行代码，所以 scripts/ 目录和 .py/.sh/.mjs/.tgz 之类一律跳过。
//  - 不下发能改变二进制行为的任何东西；Swift 代码只能随 App Store 发版。
//

import CryptoKit
import Foundation

enum ContentPack {

    private static let logger = AppLogger(category: "ContentPack")

    /// 清单地址，按顺序试。AtomGit 在前（境内直连 github.com 经常超时）。
    private static let manifestURLs = [
        "https://atomgit.com/gcw_KxmcQJPr/jarvis/releases/download/content/mobile-content.json",
        "https://github.com/mengtian999/jarvis/releases/download/content/mobile-content.json",
    ]

    /// 与 Android ContentPack.kt 的 PUBLIC_KEY_B64 完全一致（SPKI DER）。
    private static let publicKeyB64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEsJz2Z6tyTCjp6e1VEiqE7GdSfqq5FDGunxNUcziK672HZxJxixSYthOAHE79kZGCc0yeBAGB4wUH0li6vT1/Kw=="

    private static let lastCheckKey = "contentPack.lastCheckAt"
    private static let currentFile = "current.json"
    private static let checkInterval: TimeInterval = 24 * 3600
    private static let requestTimeout: TimeInterval = 30

    // MARK: - 模型

    private struct Manifest: Decodable {
        let schema: Int
        let version: String
        let minAppVersion: String?
        let files: [String: FileEntry]
        let skills: [SkillEntry]?
    }

    private struct FileEntry: Decodable {
        let sha256: String
        let size: Int
        let empty: Bool?
        let url: String?
        let mirror: String?
    }

    private struct SkillEntry: Decodable {
        let id: String
        let name: String?
        let version: String?
        let description: String?
        let sourceUrl: String?
    }

    enum SyncOutcome {
        case updated(String)
        case upToDate(String)
        case rejected(String)
    }

    // MARK: - 状态

    /// 启动时写一次，之后只读。Swift 6 的隔离检查不给你"写一次读多次"
    /// 的便宜，这里用 nonisolated(unsafe) 并保证写入只在 bootstrap 里发生。
    nonisolated(unsafe) private(set) static var activeVersion: String?

    private static var contentRoot: URL {
        let library = FileManager.default.urls(for: .libraryDirectory, in: .userDomainMask)[0]
        return library.appendingPathComponent("MinisChat/content", isDirectory: true)
    }

    private static var currentVersionFile: URL {
        contentRoot.appendingPathComponent(currentFile)
    }

    /// 必须在任何读取方之前调用（App.init 早期）。失败就全部回退 bundle。
    static func bootstrap() {
        let version = readCurrentVersion()
        activeVersion = version
        logger.info("content pack: \(version ?? "none (bundle only)")")
    }

    /// 读一份随包资源，热更目录优先。路径和 bundle 里的相对路径一致。
    static func readText(_ relativePath: String) -> String? {
        if let version = activeVersion {
            let file = contentRoot.appendingPathComponent(version).appendingPathComponent(relativePath)
            if let text = try? String(contentsOf: file, encoding: .utf8) {
                return text
            }
        }
        guard let url = Bundle.main.url(forResource: relativePath, withExtension: nil),
              let text = try? String(contentsOf: url, encoding: .utf8) else {
            return nil
        }
        return text
    }

    // MARK: - 同步

    /// 每 24h 最多一次。后台调用，永不抛。
    @MainActor
    static func syncIfDue(skills: SkillStore) async {
        let last = UserDefaults.standard.double(forKey: lastCheckKey)
        let elapsed = Date().timeIntervalSince1970 - last
        guard elapsed >= checkInterval else { return }
        UserDefaults.standard.set(Date().timeIntervalSince1970, forKey: lastCheckKey)

        let outcome = await syncNow(skills: skills)
        switch outcome {
        case .updated(let v): logger.info("content pack activated: \(v)")
        case .upToDate(let v): logger.info("content pack up to date: \(v)")
        case .rejected(let why): logger.warning("content sync rejected: \(why)")
        }
    }

    /// 立即同步一程。失败以 .rejected 返回，不抛。
    @MainActor
    static func syncNow(skills: SkillStore?) async -> SyncOutcome {
        do {
            return try await applyOnce(skills: skills)
        } catch {
            return .rejected(error.localizedDescription)
        }
    }

    @MainActor
    private static func applyOnce(skills: SkillStore?) async throws -> SyncOutcome {
        let (manifestData, signature) = try await fetchManifestAndSignature()
        try verifySignature(manifestData, signature: signature)

        let manifest = try JSONDecoder().decode(Manifest.self, from: manifestData)
        guard manifest.schema == 1 else {
            throw ContentPackError.invalid("unsupported content schema \(manifest.schema)")
        }
        if manifest.version == activeVersion {
            return .upToDate(manifest.version)
        }
        if let minApp = manifest.minAppVersion, !minApp.isEmpty,
           compareVersions(currentAppVersion(), minApp) < 0 {
            throw ContentPackError.invalid("content \(manifest.version) needs app >= \(minApp) (this build is \(currentAppVersion()))")
        }

        // ── 逐文件拉到暂存目录 ──
        let staged = contentRoot.appendingPathComponent("\(manifest.version).tmp", isDirectory: true)
        try? FileManager.default.removeItem(at: staged)
        try FileManager.default.createDirectory(at: staged, withIntermediateDirectories: true)

        var skipped = 0
        for (rel, entry) in manifest.files {
            guard isAllowedForIOS(rel) else {
                skipped += 1
                continue
            }
            let target = staged.appendingPathComponent(rel)
            try FileManager.default.createDirectory(
                at: target.deletingLastPathComponent(), withIntermediateDirectories: true)

            if entry.empty == true {
                try Data().write(to: target, options: .atomic)
            } else {
                let data = try await downloadFile(entry)
                guard data.count == entry.size else {
                    throw ContentPackError.invalid("size mismatch for \(rel): \(data.count) != \(entry.size)")
                }
                guard sha256Hex(data) == entry.sha256.lowercased() else {
                    throw ContentPackError.invalid("sha256 mismatch for \(rel)")
                }
                try data.write(to: target, options: .atomic)
            }
        }
        logger.info("content staged: \(manifest.files.count - skipped) files, \(skipped) skipped for iOS policy")

        // ── 原子切换 ──
        let finalDir = contentRoot.appendingPathComponent(manifest.version, isDirectory: true)
        try? FileManager.default.removeItem(at: finalDir)
        try FileManager.default.moveItem(at: staged, to: finalDir)
        try writeCurrentVersion(manifest.version)
        activeVersion = manifest.version
        pruneOlder(keep: manifest.version)

        // skills 放在激活之后：内容层已经可用，skill 导入失败不该回滚整个包。
        if let skills, let entries = manifest.skills {
            await importSkills(entries, packDir: finalDir, skills: skills)
        }
        return .updated(manifest.version)
    }

    // MARK: - skills

    @MainActor
    private static func importSkills(_ entries: [SkillEntry], packDir: URL, skills: SkillStore) {
        let fm = FileManager.default
        for entry in entries {
            let sourceDir = packDir.appendingPathComponent("skills/\(entry.id)", isDirectory: true)
            let md = sourceDir.appendingPathComponent("SKILL.md")
            guard let content = try? String(contentsOf: md, encoding: .utf8) else {
                logger.warning("skill \(entry.id) has no SKILL.md in pack; skipped")
                continue
            }
            do {
                let imported = try skills.importSkill(
                    content: content,
                    source: .url(entry.sourceUrl ?? "")
                )
                let targetDir = skills.skillDirectoryURL(for: imported.id)
                copyTree(from: sourceDir, to: targetDir, skipSkillMD: true)
                logger.info("official skill synced: \(imported.id) v\(imported.version)")
            } catch {
                logger.warning("skill \(entry.id) import failed: \(error.localizedDescription)")
            }
        }
    }

    private static func copyTree(from source: URL, to target: URL, skipSkillMD: Bool) {
        let fm = FileManager.default
        guard let enumerator = fm.enumerator(at: source, includingPropertiesForKeys: [.isDirectoryKey]) else { return }
        for case let item as URL in enumerator {
            let rel = item.path.replacingOccurrences(of: source.path + "/", with: "")
            if skipSkillMD && rel == "SKILL.md" { continue }
            guard isAllowedForIOS(rel) else { continue }
            let dest = target.appendingPathComponent(rel)
            if (try? item.resourceValues(forKeys: [.isDirectoryKey]).isDirectory) == true {
                try? fm.createDirectory(at: dest, withIntermediateDirectories: true)
            } else if let data = try? Data(contentsOf: item) {
                try? fm.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
                try? data.write(to: dest, options: .atomic)
            }
        }
    }

    /// iOS 只收数据文件。脚本和归档一律跳过：Apple 2.5.2 不许下载可执行代码。
    private static func isAllowedForIOS(_ relativePath: String) -> Bool {
        let lower = relativePath.lowercased()
        if lower.contains("/scripts/") || lower.hasPrefix("scripts/") { return false }
        let blocked: Set<String> = ["py", "sh", "bash", "zsh", "mjs", "cjs", "tgz", "tar", "gz", "zip", "bin", "exe", "dylib", "so", "wasm"]
        return !blocked.contains((lower as NSString).pathExtension)
    }

    // MARK: - 网络

    private static func fetchManifestAndSignature() async throws -> (Data, Data) {
        var lastError: Error = ContentPackError.invalid("no content manifest source reachable")
        for base in manifestURLs {
            do {
                let manifest = try await get(base)
                let signature = try await get(base + ".sig")
                logger.info("manifest fetched from \(base)")
                return (manifest, signature)
            } catch {
                lastError = error
                logger.warning("manifest source failed (\(base)): \(error.localizedDescription)")
            }
        }
        throw lastError
    }

    private static func downloadFile(_ entry: FileEntry) async throws -> Data {
        var lastError: Error = ContentPackError.invalid("no url for entry")
        for url in [entry.url, entry.mirror].compactMap({ $0 }) where !url.isEmpty {
            do { return try await get(url) } catch { lastError = error }
        }
        throw lastError
    }

    private static func get(_ urlString: String) async throws -> Data {
        guard let url = URL(string: urlString) else {
            throw ContentPackError.invalid("bad url \(urlString)")
        }
        var request = URLRequest(url: url)
        request.timeoutInterval = requestTimeout
        let (data, response) = try await URLSession.shared.data(for: request)
        if let http = response as? HTTPURLResponse, !(200..<300).contains(http.statusCode) {
            throw ContentPackError.invalid("HTTP \(http.statusCode) for \(urlString)")
        }
        return data
    }

    // MARK: - 验签

    private static func verifySignature(_ manifest: Data, signature: Data) throws {
        guard let der = Data(base64Encoded: publicKeyB64) else {
            throw ContentPackError.invalid("bad embedded public key")
        }
        // SPKI DER 尾巴 65 字节就是 0x04 || X || Y。
        guard der.count >= 65, der.suffix(65).first == 0x04 else {
            throw ContentPackError.invalid("unexpected public key encoding")
        }
        let publicKey = try P256.Signing.PublicKey(x963Representation: Data(der.suffix(65)))
        let sig = try P256.Signing.ECDSASignature(derRepresentation: signature)
        guard publicKey.isValidSignature(sig, for: manifest) else {
            throw ContentPackError.invalid("content manifest signature invalid")
        }
    }

    // MARK: - 指针

    private static func readCurrentVersion() -> String? {
        guard let data = try? Data(contentsOf: currentVersionFile),
              let obj = try? JSONSerialization.jsonObject(with: data) as? [String: Any] else {
            return nil
        }
        return obj["version"] as? String
    }

    private static func writeCurrentVersion(_ version: String) throws {
        try FileManager.default.createDirectory(at: contentRoot, withIntermediateDirectories: true)
        let data = try JSONSerialization.data(withJSONObject: ["version": version])
        try data.write(to: currentVersionFile, options: .atomic)
    }

    private static func pruneOlder(keep: String) {
        let fm = FileManager.default
        guard let children = try? fm.contentsOfDirectory(at: contentRoot, includingPropertiesForKeys: nil) else { return }
        for child in children where child.lastPathComponent != keep && child.lastPathComponent != currentFile {
            try? fm.removeItem(at: child)
        }
    }

    // MARK: - 工具

    private static func currentAppVersion() -> String {
        (Bundle.main.infoDictionary?["CFBundleShortVersionString"] as? String) ?? "0.0.0"
    }

    private static func compareVersions(_ a: String, _ b: String) -> Int {
        func parts(_ v: String) -> [Int]? {
            let trimmed = v.trimmingCharacters(in: .whitespaces)
            guard let regex = try? NSRegularExpression(pattern: "^v?(\\d+)\\.(\\d+)\\.(\\d+)"),
                  let match = regex.firstMatch(in: trimmed, range: NSRange(trimmed.startIndex..., in: trimmed)) else {
                return nil
            }
            return (1...3).map { idx in
                let r = Range(match.range(at: idx), in: trimmed)!
                return Int(trimmed[r]) ?? 0
            }
        }
        guard let pa = parts(a), let pb = parts(b) else { return 0 }
        for i in 0..<3 where pa[i] != pb[i] {
            return pa[i] < pb[i] ? -1 : 1
        }
        return 0
    }

    private static func sha256Hex(_ data: Data) -> String {
        SHA256.hash(data: data).map { String(format: "%02x", $0) }.joined()
    }
}

enum ContentPackError: LocalizedError {
    case invalid(String)

    var errorDescription: String? {
        switch self {
        case .invalid(let message): return message
        }
    }
}
