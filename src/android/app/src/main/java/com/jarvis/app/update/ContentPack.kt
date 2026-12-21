package com.jarvis.app.update

import android.content.Context
import android.util.Log
import com.jarvis.app.BuildConfig
import com.jarvis.app.data.repository.SkillRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * 内容热更层：签名清单 → 下载 → 校验 → 落盘 → 切换指针。
 *
 * 覆盖的是 assets 里那些"会改、改了不用发版"的东西——规则表、prompt 片段、
 * 官方 skills。Kotlin 代码不在范围内，也不打算在范围内：Play 明令禁止下载
 * 可执行代码，这套东西一个字节都不能沾。
 *
 * 读取走 [readText]：热更目录优先，没有就回退 assets。调用点不用知道
 * 自己读到的是哪一层。
 *
 * 签名的意义：清单从 GitHub 拉。GitHub 账号失守时，攻击者能改清单——但改不
 * 了签名。模型读到假规则比崩溃更糟，所以这道门必须有。用 ECDSA P-256
 * 而不是桌面那套 Ed25519：Android 全版本原生支持，不引 BouncyCastle。
 *
 * 生效时机：启动时 init()，之后所有读取都是本地的。内容换了要重启进程
 * 才会被已加载的 object（比如 BashismDetector）看见——这是刻意的，不做
 * 热重载。规则表换一半比不换更危险。
 */
object ContentPack {

    private const val TAG = "ContentPack"

    /**
     * 清单地址，按顺序试。AtomGit 在前（境内直连 github.com 经常超时），
     * 两个源都是移动端仓库：AtomGit gcw_KxmcQJPr/jarvis，GitHub mengtian999/jarvis。
     * 两个源字节一致，签名只验内容，不关心从哪来。
     */
    private val MANIFEST_URLS = listOf(
        "https://atomgit.com/gcw_KxmcQJPr/jarvis/releases/download/content/mobile-content.json",
        "https://github.com/mengtian999/jarvis/releases/download/content/mobile-content.json",
    )

    /** 对应私钥 C:\Users\mt\.jarvis\keys\mobile-content\content-sign-ec256.key（不入库）。 */
    private const val PUBLIC_KEY_B64 =
        "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAEsJz2Z6tyTCjp6e1VEiqE7GdSfqq5FDGunxNUcziK672HZxJxixSYthOAHE79kZGCc0yeBAGB4wUH0li6vT1/Kw=="

    private const val PREFS = "content_pack"
    private const val KEY_LAST_CHECK = "last_check_at"
    private const val CHECK_INTERVAL_MS = 24L * 3600 * 1000
    private const val CURRENT_FILE = "current.json"

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var activeVersion: String? = null

    sealed interface SyncResult {
        data class Updated(val version: String) : SyncResult
        data class UpToDate(val version: String) : SyncResult
        data class Rejected(val reason: String) : SyncResult
    }

    // -- 读取 --

    /** 必须在任何读取方之前调用（Application.onCreate 早期）。失败只用 assets。 */
    fun init(context: Context) {
        activeVersion = runCatching {
            val f = File(contentDir(context), CURRENT_FILE)
            if (!f.isFile) null else JSONObject(f.readText()).getString("version")
        }.getOrNull()
        Log.i(TAG, "content pack: ${activeVersion ?: "none (assets only)"}")
    }

    /** 当前生效的内容版本；null 表示全部走安装包里的 assets。 */
    fun currentVersion(): String? = activeVersion

    /**
     * 读一个 assets 路径，热更目录优先。
     * 调用点原先写 `context.assets.open(path)` 的地方都应该换成这个。
     */
    fun readText(context: Context, assetPath: String): String {
        val version = activeVersion
        if (version != null) {
            val file = File(File(contentDir(context), version), assetPath)
            if (file.isFile) return file.readText()
        }
        return context.assets.open(assetPath).bufferedReader().use { it.readText() }
    }

    // -- 同步 --

    /** 每 24h 最多一次。启动时从后台线程调，永不抛。 */
    suspend fun syncIfDue(context: Context, skills: SkillRepository): SyncResult? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val last = prefs.getLong(KEY_LAST_CHECK, 0L)
        if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS) return null
        prefs.edit().putLong(KEY_LAST_CHECK, System.currentTimeMillis()).apply()
        return syncNow(context, skills)
    }

    /** 立即同步一程。任何失败都以 [SyncResult.Rejected] 返回，不抛。 */
    suspend fun syncNow(context: Context, skills: SkillRepository?): SyncResult = withContext(Dispatchers.IO) {
        try {
            applyOnce(context, skills)
        } catch (err: Throwable) {
            Log.w(TAG, "content sync rejected: ${err.message}")
            SyncResult.Rejected(err.message ?: err::class.java.simpleName)
        }
    }

    private fun applyOnce(context: Context, skills: SkillRepository?): SyncResult {
        val (manifestBytes, sigBytes) = fetchManifestAndSig()
        verifySignature(manifestBytes, sigBytes)

        val manifest = JSONObject(String(manifestBytes, Charsets.UTF_8))
        val schema = manifest.optInt("schema", 0)
        if (schema != 1) throw IOException("unsupported content schema $schema")

        val version = manifest.getString("version")
        if (version == activeVersion) return SyncResult.UpToDate(version)

        val minApp = manifest.optString("minAppVersion", "")
        if (minApp.isNotBlank() && compareVersions(BuildConfig.VERSION_NAME, minApp) < 0) {
            throw IOException("content $version needs app >= $minApp (this build is ${BuildConfig.VERSION_NAME})")
        }

        // ── 逐文件拉取到暂存目录 ──
        // 清单自带每个文件的完整 URL（指向一个固定 commit 的 raw），客户端不用
        // 拼路径，也不用先把整包下下来再挑。总量几百 KB，串行拉就够。
        val staged = File(contentDir(context), "$version.tmp")
        staged.deleteRecursively()
        staged.mkdirs()
        fetchFiles(staged, manifest)

        val finalDir = File(contentDir(context), version)
        finalDir.deleteRecursively()
        if (!staged.renameTo(finalDir)) throw IOException("cannot activate content $version (rename failed)")

        writeCurrent(context, version)
        activeVersion = version
        pruneOlder(context, version)
        Log.i(TAG, "content pack activated: $version")

        // skills 放在激活之后：内容层已经可用，skill 导入失败不该回滚整个包。
        if (skills != null) {
            runCatching { syncSkills(context, File(contentDir(context), version), manifest, skills) }
                .onFailure { Log.w(TAG, "official skills sync failed: ${it.message}") }
        }
        return SyncResult.Updated(version)
    }

    private fun syncSkills(
        context: Context,
        packDir: File,
        manifest: JSONObject,
        skills: SkillRepository,
    ) {
        val arr = manifest.optJSONArray("skills") ?: return
        for (i in 0 until arr.length()) {
            val row = arr.getJSONObject(i)
            val dirName = row.getString("id")
            val source = File(packDir, "skills/$dirName")
            val md = File(source, "SKILL.md")
            if (!md.isFile) {
                Log.w(TAG, "skill $dirName has no SKILL.md in pack; skipped")
                continue
            }
            // 先让 DB 行跟上（解析 frontmatter），拿到真实的 id——
            // 清单里的目录名不一定等于 slug(name)，落盘要按真实 id 走。
            val imported = skills.importFromContent(
                md.readText(),
                SkillRepository.ImportSource.URL,
                sourceURL = row.optString("sourceUrl", "").takeIf { it.isNotBlank() },
            ) ?: run {
                Log.w(TAG, "skill $dirName failed to parse; skipped")
                continue
            }
            val target = skills.skillDir(imported.id)
            copyTree(source, target)
            Log.i(TAG, "official skill synced: ${imported.id} v${imported.version}")
        }
    }

    private fun copyTree(from: File, to: File) {
        if (!from.isDirectory) return
        to.mkdirs()
        for (child in from.listFiles() ?: return) {
            val dest = File(to, child.name)
            if (child.isDirectory) copyTree(child, dest) else child.copyTo(dest, overwrite = true)
        }
    }

    private fun fetchFiles(root: File, manifest: JSONObject) {
        val files = manifest.optJSONObject("files") ?: throw IOException("manifest has no files")
        var count = 0
        val keys = files.keys()
        while (keys.hasNext()) {
            val rel = keys.next()
            val entry = files.getJSONObject(rel)
            val target = File(root, rel)
            target.parentFile?.mkdirs()
            if (entry.optBoolean("empty", false)) {
                // GitHub 拒收 size 0 的 asset，空文件走清单标记，不占下载。
                target.writeBytes(ByteArray(0))
            } else {
                downloadWithFallback(entry, target)
            }
            val expected = entry.getString("sha256")
            val actual = sha256(target)
            if (!actual.equals(expected, ignoreCase = true)) {
                throw IOException("content file sha256 mismatch: $rel")
            }
            count += 1
        }
        Log.i(TAG, "content pack staged: $count files")
    }

    // -- 指针 --

    private fun contentDir(context: Context) = File(context.filesDir, "content")

    private fun writeCurrent(context: Context, version: String) {
        val dir = contentDir(context)
        dir.mkdirs()
        val tmp = File(dir, "$CURRENT_FILE.tmp")
        tmp.writeText(JSONObject().put("version", version).toString())
        val target = File(dir, CURRENT_FILE)
        target.delete()
        if (!tmp.renameTo(target)) throw IOException("cannot write content pointer")
    }

    private fun pruneOlder(context: Context, keep: String) {
        val dir = contentDir(context)
        for (child in dir.listFiles() ?: return) {
            if (child.name != keep && child.name != CURRENT_FILE) child.deleteRecursively()
        }
    }

    // -- 网络 / 校验 --

    private fun getBytes(url: String): ByteArray {
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            return response.body?.bytes() ?: throw IOException("empty body for $url")
        }
    }

    /** 清单 + 签名：按源顺序试，第一个能拉下来完整一对的就用。 */
    private fun fetchManifestAndSig(): Pair<ByteArray, ByteArray> {
        var last: Throwable? = null
        for (base in MANIFEST_URLS) {
            try {
                val manifest = getBytes(base)
                val sig = getBytes("$base.sig")
                Log.i(TAG, "manifest fetched from $base")
                return manifest to sig
            } catch (err: Throwable) {
                last = err
                Log.w(TAG, "manifest source failed ($base): ${err.message}")
            }
        }
        throw last ?: IOException("no content manifest source reachable")
    }

    /** 单文件下载：url 为主、mirror 为备。 */
    private fun downloadWithFallback(entry: JSONObject, dest: File) {
        val urls = listOfNotNull(
            entry.optString("url").takeIf { it.isNotBlank() },
            entry.optString("mirror").takeIf { it.isNotBlank() },
        )
        var last: Throwable? = null
        for (url in urls) {
            try {
                download(url, dest)
                return
            } catch (err: Throwable) {
                last = err
            }
        }
        throw last ?: IOException("no url for ${dest.name}")
    }

    private fun download(url: String, dest: File) {
        dest.parentFile?.mkdirs()
        val request = Request.Builder().url(url).get().build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("HTTP ${response.code} for $url")
            val body = response.body ?: throw IOException("empty body for $url")
            dest.outputStream().use { out -> body.byteStream().copyTo(out) }
        }
    }

    private fun verifySignature(manifestBytes: ByteArray, sigBytes: ByteArray) {
        val keyBytes = Base64.getDecoder().decode(PUBLIC_KEY_B64)
        val publicKey: PublicKey = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(keyBytes))
        val verifier = Signature.getInstance("SHA256withECDSA")
        verifier.initVerify(publicKey)
        verifier.update(manifestBytes)
        if (!verifier.verify(sigBytes)) throw IOException("content manifest signature invalid")
    }

    private fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    /** major.minor.patch，缺位补 0。任何一侧解析不了就返回 0（放行，交给后面别的门）。 */
    private fun compareVersions(a: String, b: String): Int {
        fun parts(v: String): List<Int>? {
            val m = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)").find(v.trim()) ?: return null
            return m.groupValues.drop(1).map { it.toInt() }
        }
        val pa = parts(a) ?: return 0
        val pb = parts(b) ?: return 0
        for (i in 0 until 3) {
            if (pa[i] != pb[i]) return if (pa[i] < pb[i]) -1 else 1
        }
        return 0
    }
}
