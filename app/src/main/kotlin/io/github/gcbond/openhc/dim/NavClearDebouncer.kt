package io.github.gcbond.openhc.dim

/**
 * 导航卡片清卡去抖状态机（纯 JVM、无线程依赖，由调用方保证单线程串行调用）。
 *
 * 解决的问题：高德偶发瞬时 `503 HICAR_STOP` / `517 remove` 后几十毫秒又继续推 `517 update`，
 * 原先收到 remove 立刻清卡会导致「清卡后 10ms 又重推」的仪表闪烁。
 *
 * 规则：
 * - [onRemove]（517 remove 或 503 `HICAR_STOP`）：不立即清卡，只在当前有卡片且未排任务时产出一次 [Action.SCHEDULE_CLEAR]；
 *   重复 remove 不叠加、不推迟原任务。[navigationActive] 在去抖窗口内保持 true（卡片仍在仪表上）。
 * - [onUpdate]（有效非 remove 的 517 更新）：若有待清任务立即产出 [Action.CANCEL_CLEAR] 取消，卡片照常更新；
 *   被取消后即便旧的延迟任务回调迟到，[onDelayedClear] 也返回空，绝不再误清一次。
 * - [onDelayedClear]（延迟任务到点）：只清一次 [Action.CLEAR_NOW]。
 * - 15 秒无更新兜底 [onIdleTimeout]、连接结束 [onConnectionEnded]、能力复位 [onCapability]：
 *   取消所有待清任务并立即清卡（若窗口内挂着未执行清卡也会先 [Action.CANCEL_CLEAR] 再 [Action.CLEAR_NOW]），
 *   保证延迟任务不会跨会话或跨状态泄漏到后面。
 */
internal class NavClearDebouncer {

    enum class Action { SCHEDULE_CLEAR, CANCEL_CLEAR, CLEAR_NOW }

    /** 仪表盘上是否应认为本应用导航卡片在显示（去抖窗口内仍为 true）。 */
    var navigationActive: Boolean = false
        private set

    /** 是否有一个等待到点执行的延迟清卡任务。 */
    var clearPending: Boolean = false
        private set

    fun onUpdate(): List<Action> {
        val cancel = clearPending
        clearPending = false
        navigationActive = true
        return if (cancel) listOf(Action.CANCEL_CLEAR) else emptyList()
    }

    fun onRemove(): List<Action> {
        if (clearPending || !navigationActive) return emptyList()
        clearPending = true
        return listOf(Action.SCHEDULE_CLEAR)
    }

    fun onDelayedClear(): List<Action> {
        if (!clearPending) return emptyList()
        clearPending = false
        if (!navigationActive) return emptyList()
        navigationActive = false
        return listOf(Action.CLEAR_NOW)
    }

    fun onIdleTimeout(): List<Action> = clearImmediately()

    fun onConnectionEnded(): List<Action> = clearImmediately()

    fun onCapability(): List<Action> = clearImmediately()

    private fun clearImmediately(): List<Action> {
        val hadPending = clearPending
        val wasActive = navigationActive
        clearPending = false
        navigationActive = false
        val actions = ArrayList<Action>(2)
        if (hadPending) actions += Action.CANCEL_CLEAR
        if (wasActive || hadPending) actions += Action.CLEAR_NOW
        return actions
    }

    companion object {
        /** 清卡去抖延迟（毫秒）：取文档建议 300~500ms 的中点 400ms。 */
        const val DEBOUNCE_DELAY_MS = 400L
    }
}
