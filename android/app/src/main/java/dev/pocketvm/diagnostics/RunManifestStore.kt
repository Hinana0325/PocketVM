package dev.pocketvm.diagnostics

import dev.pocketvm.core.model.RunManifest
import dev.pocketvm.storage.AtomicPublish
import dev.pocketvm.storage.VmStorageLayout
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject

class RunManifestStore @Inject constructor(private val layout: VmStorageLayout) {

    private val json = Json {
        prettyPrint = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    fun write(manifest: RunManifest) {
        val file = layout.manifestFile(manifest.vmId, manifest.runId)
        file.parentFile?.mkdirs()
        // 事务发布：staging 写完、回读可解析才 rename，半成品不冒充正式清单。
        val tmp = AtomicPublish.stagingFor(file)
        tmp.writeText(json.encodeToString(RunManifest.serializer(), manifest))
        val published = AtomicPublish.publish(tmp, file) { staging ->
            runCatching {
                json.decodeFromString<RunManifest>(staging.readText())
            }.isSuccess
        }
        if (!published) tmp.delete()
    }

    fun read(vmId: String, runId: String): RunManifest? {
        val file = layout.manifestFile(vmId, runId)
        if (!file.isFile) return null
        return runCatching { json.decodeFromString<RunManifest>(file.readText()) }.getOrNull()
    }

    fun latest(vmId: String): RunManifest? =
        layout.logDir(vmId).listFiles()
            ?.filter { it.name.endsWith(".json") }
            ?.maxByOrNull { it.lastModified() }
            ?.let { runCatching { json.decodeFromString<RunManifest>(it.readText()) }.getOrNull() }

    /**
     * 一台 VM 的全部 run-*.json，最新在前；读不出的文件跳过而不是让整份报表失败。
     * 只收 `.json`（`.watchdog.jsonl` 以 `.jsonl` 结尾，天然被排除）。
     */
    fun listAll(vmId: String): List<RunManifest> =
        layout.logDir(vmId).listFiles()
            ?.filter { it.isFile && it.name.startsWith("run-") && it.name.endsWith(".json") }
            ?.mapNotNull { runCatching { json.decodeFromString<RunManifest>(it.readText()) }.getOrNull() }
            ?.sortedByDescending { it.startedAtEpochMs }
            ?: emptyList()
}
