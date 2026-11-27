package dev.pocketvm.runtime

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 运行中快照控制：用 QMP 的 HMP `savevm` / `loadvm` 操作 qcow2 内部快照。
 *
 * 覆盖范围只有 qcow2 盘和内存，**不含** UEFI 变量（pflash 不在快照里）和 TPM
 * 状态——恢复后这两项保持恢复那一刻的值。要连变量一起回滚，只能用停止态快照
 * （[dev.pocketvm.storage.SnapshotManager.create]）。
 *
 * `savevm` 是同步 HMP 命令，12 GB 的盘在 TCG 手机上可能几十秒，所以超时给得很宽。
 */
class LiveSnapshotController(
    private val qmpProvider: () -> QmpClient?,
) {

    suspend fun save(tag: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val client = qmpProvider() ?: error("QMP 未连接，无法创建运行时快照")
            val response = client.execute(
                "human-monitor-command",
                mapOf("command-line" to "savevm $tag"),
                timeoutMs = LIVE_SNAPSHOT_TIMEOUT_MS,
            ) ?: error("savevm 没有返回结果（QMP 超时或连接已断开）")
            liveSnapshotError(qmpErrorOf(response), response.optString("return"))?.let { error(it) }
            Unit
        }
    }

    /**
     * 回到运行中快照：HMP `loadvm` 之后 VM 处于暂停态，再补一条 `cont` 让它继续跑。
     *
     * 失败时也尝试 `cont`——不然用户会看到一个「明明在跑却不动」的虚拟机。
     */
    suspend fun load(tag: String): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val client = qmpProvider() ?: error("QMP 未连接，无法恢复运行时快照")
            withGuestResume({ client.execute("cont", null, timeoutMs = 5_000) }) {
                val response = client.execute(
                    "human-monitor-command",
                    mapOf("command-line" to "loadvm $tag"),
                    timeoutMs = LIVE_SNAPSHOT_TIMEOUT_MS,
                ) ?: error("loadvm 没有返回结果（QMP 超时或连接已断开）")
                liveSnapshotError(qmpErrorOf(response), response.optString("return"))?.let { error(it) }
                Unit
            }
        }
    }

    private fun qmpErrorOf(response: JSONObject): String? =
        response.optJSONObject("error")?.optString("desc")?.takeIf { it.isNotBlank() }
            ?: if (response.has("error")) response.get("error").toString() else null

    private companion object {
        const val LIVE_SNAPSHOT_TIMEOUT_MS = 300_000
    }
}
