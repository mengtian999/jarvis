package com.jarvis.app.provider.gateway

import android.util.Log
import com.jarvis.app.data.model.LLMModel
import com.jarvis.app.data.model.ModelGroup
import com.jarvis.app.data.model.ProviderCredential
import com.jarvis.app.data.model.ProviderInstance
import com.jarvis.app.data.model.ProviderType
import com.jarvis.app.data.repository.ProviderRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/** Gateway model catalog sync — mirrors iOS GatewaySync.swift and desktop gateway-sync.ts. */
class GatewaySync(
    private val context: android.content.Context,
    private val repository: ProviderRepository,
    private val client: GatewayClient = GatewayClient(context),
) {
    companion object {
        private const val TAG = "GatewaySync"
        const val INSTANCE_ID = "jarvis-gateway"
        const val PROVIDER_LABEL = "Jarvis Cloud"
        const val PROVIDER_NAME = "Jarvis Cloud"
        private const val PREFS_NAME = "gateway_sync_prefs"
        private const val KEY_AGENT_LOOP_MEDIA_SEEDED = "agent_loop_media_models_seeded"

        // ── [T-android-first-run-intro] Process-wide sync outcome ──────────
        //
        // syncState on the instance is useless to the UI: MinisApp creates a
        // throwaway GatewaySync per attempt, so nothing outside can observe
        // whether the gateway is usable yet. The first-run greeting (see
        // ChatViewModel.startIntro) needs exactly that signal, so the latest
        // result is mirrored here. null = no result for the current attempt
        // (never attempted in this process, or a retry is in flight).
        private val _sharedState = MutableStateFlow<SyncResult?>(null)

        /** Latest sync result of the current attempt; null while none has settled. */
        val sharedState: StateFlow<SyncResult?> = _sharedState.asStateFlow()

        /**
         * [T-gateway-sync-singleflight] App start, onboarding and provider detail
         * can all call startSync at once on first launch. Concurrent registration
         * overwrites the device token; the losing sync then saves a token that is
         * already dead, and chat 401s until the next restart. Serialize instead.
         */
        private val syncMutex = Mutex()

        /**
         * Launch a background catalog sync. Shared by MinisApp.onCreate (first
         * attempt of the process) and the first-run Retry strip, so both paths
         * publish to [sharedState]. The previous result is cleared up front —
         * a retry must not be answered by the failure it is retrying.
         */
        fun startSync(context: android.content.Context, repository: ProviderRepository) {
            _sharedState.value = null
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
                try {
                    GatewaySync(context, repository).sync()
                } catch (e: Throwable) {
                    Log.w(TAG, "sync failed: ${e.message}")
                    _sharedState.value = SyncResult.notReached
                }
            }
        }

        fun isOfficeTier(entry: com.jarvis.app.data.model.ModelEntry): Boolean {
            val id = entry.baseModel.id
            val name = entry.model.displayName
            return id.equals("office", ignoreCase = true) ||
                id.contains("office", ignoreCase = true) ||
                name.contains("办公") ||
                name.contains("Office", ignoreCase = true)
        }

        fun isRoleTier(entry: com.jarvis.app.data.model.ModelEntry): Boolean {
            val id = entry.baseModel.id
            val name = entry.model.displayName
            return id.equals("role", ignoreCase = true) ||
                id.contains("role", ignoreCase = true) ||
                name.contains("角色") ||
                name.contains("Role", ignoreCase = true)
        }

        fun isCodingTier(entry: com.jarvis.app.data.model.ModelEntry): Boolean {
            val id = entry.baseModel.id
            val name = entry.model.displayName
            return id.equals("coding", ignoreCase = true) ||
                id.contains("coding", ignoreCase = true) ||
                name.contains("代码") ||
                name.contains("Coding", ignoreCase = true)
        }

        fun isAutoTier(entry: com.jarvis.app.data.model.ModelEntry): Boolean {
            val id = entry.baseModel.id
            val name = entry.model.displayName
            return id.equals("auto", ignoreCase = true) ||
                id.contains("auto", ignoreCase = true) ||
                name.contains("贾维斯") ||
                name.contains("通用") ||
                name.contains("智能推荐") ||
                name.contains("Auto", ignoreCase = true)
        }

        fun defaultGatewayTierEntryIds(entries: List<com.jarvis.app.data.model.ModelEntry>): List<String> {
            val gatewayEntries = entries.filter { it.providerInstanceId == INSTANCE_ID && !it.isHidden }
            val target = if (gatewayEntries.isNotEmpty()) gatewayEntries else entries.filter { !it.isHidden }
            val autoEntry = target.firstOrNull { isAutoTier(it) }
            val officeEntry = target.firstOrNull { isOfficeTier(it) }
            val roleEntry = target.firstOrNull { isRoleTier(it) }
            val preferred = listOfNotNull(autoEntry, officeEntry, roleEntry).distinctBy { it.id }
            if (preferred.size >= 3) return preferred.map { it.id }

            val nonCoding = target.filterNot { isCodingTier(it) }
            return (preferred + nonCoding + target).distinctBy { it.id }.take(3).map { it.id }
        }

        internal data class GatewayTier(
            val id: String,
            val displayName: String,
            /** 英文显示名；旧网关没有 display_name_en 时回退中文名。 */
            val displayNameEn: String = displayName,
            val isDefault: Boolean,
            val contextWindow: Int? = null,
            val maxOutputTokens: Int? = null,
        )

        internal fun parseModels(json: JSONObject, kind: String): List<GatewayTier> {
            val data = json.optJSONArray("data") ?: return emptyList()
            val tiers = mutableListOf<GatewayTier>()
            val seen = mutableSetOf<String>()
            for (i in 0 until data.length()) {
                val entry = data.getJSONObject(i)
                val id = entry.optString("id", "")
                if (id.isEmpty()) continue
                val entryKind = entry.optString("kind", "").ifEmpty { "chat" }
                // kind 缺省视为 chat（OpenAI 兼容默认）；单池后不再有 region 过滤
                if (entryKind != kind) continue
                if (!seen.add(id)) continue
                parseTier(entry)?.let { tiers.add(it) }
            }
            return tiers
        }

        private fun parseTier(entry: JSONObject): GatewayTier? {
            val id = entry.optString("id", "")
            if (id.isEmpty()) return null
            // 0/缺省 = 服务端未声明 → null，由 LLMModel 侧兜底
            fun positive(key: String): Int? = entry.optInt(key, 0).takeIf { it > 0 }
            val displayName = entry.optString("display_name", "").ifEmpty { id }
            // 旧网关没有 display_name_en → 回退中文，避免展示层出现空名
            val displayNameEn = entry.optString("display_name_en", "").ifEmpty { displayName }
            return GatewayTier(
                id = id,
                displayName = displayName,
                displayNameEn = displayNameEn,
                isDefault = entry.optBoolean("is_default", false),
                contextWindow = positive("context_window"),
                maxOutputTokens = positive("max_output_tokens"),
            )
        }
    }

    data class SyncResult(
        val ok: Boolean,
        val models: List<String> = emptyList(),
        val imageModels: List<String> = emptyList(),
        val videoModels: List<String> = emptyList(),
        val defaultModelId: String? = null,
        val deviceId: String? = null,
        val error: String? = null,
    ) {
        companion object {
            val notReached = SyncResult(ok = false, error = "Gateway unreachable")
        }
    }

    private val _syncState = MutableStateFlow<SyncResult?>(null)
    val syncState: StateFlow<SyncResult?> = _syncState.asStateFlow()

    /** Publish to both the instance flow and the process-wide mirror. */
    private fun publish(result: SyncResult) {
        _syncState.value = result
        _sharedState.value = result
    }

    suspend fun sync(): SyncResult = syncMutex.withLock { syncLocked() }

    private suspend fun syncLocked(): SyncResult {
        val identity = try {
            client.ensureDevice()
        } catch (e: Exception) {
            Log.w(TAG, "Device registration failed: ${e.message}")
            val r = SyncResult.notReached
            publish(r)
            return r
        }

        val modelsJSON = try {
            client.listModels()
        } catch (e: Exception) {
            Log.w(TAG, "Model list fetch failed: ${e.message}")
            val r = SyncResult.notReached
            publish(r)
            return r        }

        val chatEntries = parseModels(modelsJSON, "chat")
        val imageEntries = parseModels(modelsJSON, "image")
        val videoEntries = parseModels(modelsJSON, "video")

        if (chatEntries.isEmpty()) {
            Log.w(TAG, "Gateway model list is empty")
            val result = SyncResult(ok = false, deviceId = identity.deviceId, error = "Gateway model list is empty")
            publish(result)
            return result
        }

        val chatModels = chatEntries.map { tier ->
            LLMModel(
                id = tier.id,
                displayName = tier.displayName,
                displayNameEn = tier.displayNameEn,
                provider = PROVIDER_NAME,
                contextWindow = tier.contextWindow,
                maxOutputTokens = tier.maxOutputTokens,
            )
        }
        val imageModels = imageEntries.map { tier ->
            val tierId = if (tier.id.startsWith("image")) tier.id else "image/${tier.id}"
            val displayName = if (tier.displayName.contains("图") || tier.displayName.contains("Image", ignoreCase = true)) {
                tier.displayName
            } else {
                "${tier.displayName} (图片)"
            }
            val displayNameEn = if (tier.displayNameEn.contains("Image", ignoreCase = true)) {
                tier.displayNameEn
            } else {
                "${tier.displayNameEn} (Image)"
            }
            LLMModel(
                id = tierId,
                displayName = displayName,
                displayNameEn = displayNameEn,
                provider = PROVIDER_NAME,
                inputModalities = listOf("text", "image"),
                outputModalities = listOf("image"),
                contextWindow = tier.contextWindow,
                maxOutputTokens = tier.maxOutputTokens,
            )
        }
        val videoModels = videoEntries.map { tier ->
            val tierId = if (tier.id.startsWith("video")) tier.id else "video/${tier.id}"
            val displayName = if (tier.displayName.contains("视") || tier.displayName.contains("Video", ignoreCase = true)) {
                tier.displayName
            } else {
                "${tier.displayName} (视频)"
            }
            val displayNameEn = if (tier.displayNameEn.contains("Video", ignoreCase = true)) {
                tier.displayNameEn
            } else {
                "${tier.displayNameEn} (Video)"
            }
            LLMModel(
                id = tierId,
                displayName = displayName,
                displayNameEn = displayNameEn,
                provider = PROVIDER_NAME,
                inputModalities = listOf("text", "image"),
                outputModalities = listOf("video"),
                contextWindow = tier.contextWindow,
                maxOutputTokens = tier.maxOutputTokens,
            )
        }
        val allModels = chatModels + imageModels + videoModels

        upsertGatewayInstance()
        repository.saveApiKey(INSTANCE_ID, identity.token)
        repository.replaceEntries(INSTANCE_ID, allModels)
        ensureDefaultModelGroup()
        ensureDefaultAgentLoopMediaModels()

        val defaultModelId = chatEntries.firstOrNull { it.isDefault }?.id
            ?: (if (chatEntries.any { it.id == "auto" }) "auto" else chatEntries.firstOrNull()?.id)

        Log.i(TAG, "Synced: ${chatModels.size} chat, ${imageEntries.size} image, ${videoEntries.size} video")

        val result = SyncResult(
            ok = true,
            models = chatModels.map { it.id },
            imageModels = imageEntries.map { it.id },
            videoModels = videoEntries.map { it.id },
            defaultModelId = defaultModelId,
            deviceId = identity.deviceId,
        )
        publish(result)
        return result
    }

    private fun upsertGatewayInstance() {
        val existing = repository.config.value.instances
            .firstOrNull { it.id == INSTANCE_ID }

        if (existing != null) {
            if (existing.customBaseURL != client.baseURL) {
                existing.customBaseURL = client.baseURL
                repository.updateInstance(existing)
            }
            return
        }

        val instance = ProviderInstance(
            id = INSTANCE_ID,
            label = PROVIDER_LABEL,
            providerType = ProviderType.openAI,
            credentialType = ProviderCredential.apiKey,
            customBaseURL = client.baseURL,
        )
        repository.addInstance(instance)
    }

    /**
     * First-install experience: when the user has no model groups yet, auto-create
     * a "Default Models" group seeded with the gateway's preferred chat tiers (capped
     * at 3: auto / office / role — the 4th tier "coding" stays available but unchecked)
     * and set it as the default primary group. The user can enter a conversation
     * directly without opening model selection.
     *
     * Also migrates existing "Default Models" groups if they contain the "coding" tier
     * and are missing "role" or "office".
     *
     * No-op when any group already exists, so users who configured models
     * manually are never touched. Mirrors iOS GatewaySync.
     */
    private fun ensureDefaultModelGroup() {
        val cfg = repository.config.value
        val gatewayEntries = cfg.modelEntries.filter { it.providerInstanceId == INSTANCE_ID && !it.isHidden }

        val existingGroup = cfg.modelGroups.firstOrNull { it.name == "Default Models" }
        if (existingGroup != null) {
            val codingEntry = gatewayEntries.firstOrNull { isCodingTier(it) }
            val roleEntry = gatewayEntries.firstOrNull { isRoleTier(it) }
            val officeEntry = gatewayEntries.firstOrNull { isOfficeTier(it) }
            val targetReplacement = when {
                roleEntry != null && !existingGroup.memberEntryIds.contains(roleEntry.id) -> roleEntry
                officeEntry != null && !existingGroup.memberEntryIds.contains(officeEntry.id) -> officeEntry
                else -> null
            }
            if (codingEntry != null && targetReplacement != null &&
                existingGroup.memberEntryIds.contains(codingEntry.id)
            ) {
                val updatedIds = existingGroup.memberEntryIds.map { id ->
                    if (id == codingEntry.id) targetReplacement.id else id
                }
                val updatedGroup = existingGroup.copy(memberEntryIds = updatedIds.toMutableList())
                repository.updateGroup(updatedGroup)
                Log.i(TAG, "Migrated Default Models group: replaced coding tier with ${targetReplacement.baseModel.id} tier")
            }
            return
        }

        if (cfg.modelGroups.isNotEmpty()) return

        val entryIds = defaultGatewayTierEntryIds(gatewayEntries)
        if (entryIds.isEmpty()) return

        val group = ModelGroup(name = "Default Models")
        group.memberEntryIds.addAll(entryIds)
        repository.addGroup(group)
        if (cfg.defaultPrimaryGroupId == null) {
            repository.defaultPrimaryGroupId = group.id
        }
        Log.i(TAG, "Auto-created Default Models group with ${entryIds.size} gateway tier(s)")
    }

    /**
     * Seeds gateway image and video models into the Agent Loop usable models list
     * (Settings > Model Groups > Usable Models in Agent Loop) on initial setup.
     * Uses a preference flag so if the user explicitly unpins/removes them later,
     * subsequent syncs won't re-add them.
     */
    private fun ensureDefaultAgentLoopMediaModels() {
        val prefs = try {
            context.getSharedPreferences(PREFS_NAME, android.content.Context.MODE_PRIVATE)
        } catch (_: Exception) {
            null
        }
        if (prefs?.getBoolean(KEY_AGENT_LOOP_MEDIA_SEEDED, false) == true) return

        val cfg = repository.config.value
        val gatewayMediaEntries = cfg.modelEntries.filter { entry ->
            entry.providerInstanceId == INSTANCE_ID && !entry.isHidden &&
                (entry.model.outputModalities?.contains("image") == true ||
                 entry.model.outputModalities?.contains("video") == true)
        }
        if (gatewayMediaEntries.isEmpty()) return

        for (entry in gatewayMediaEntries) {
            repository.addAgentLoopEntry(entry.id)
        }
        prefs?.edit()?.putBoolean(KEY_AGENT_LOOP_MEDIA_SEEDED, true)?.apply()
        Log.i(TAG, "Seeded ${gatewayMediaEntries.size} gateway media model(s) into Agent Loop usable set")
    }
}
