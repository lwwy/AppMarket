package top.app.market.ui.navigation

import top.app.market.domain.model.market.MarketAppInfo

/**
 * 详情页「缓存优先秒出」的进程内一次性占位缓存。
 *
 * 列表页点开应用时把已有的 [MarketAppInfo] 存进来，详情页首帧用它构造轻量占位详情，
 * 立即显示标题/图标/版本/按钮；网络详情返回后静默覆盖，消除点击后的空白等待。
 *
 * 只保留最近一次点击（用户不会同时打开两个详情），取用后立即清空，避免陈旧数据串页。
 * 纯内存、不持久化。
 */
object AppDetailPlaceholderCache {
    private var pending: MarketAppInfo? = null

    /** 打开详情页前调用，记录该应用已有的列表数据。 */
    fun remember(app: MarketAppInfo) {
        pending = app
    }

    /**
     * 详情页首帧取用并清空。仅当 packageName 与目标一致才返回，
     * 防止外部链接等无来源场景串入陈旧占位；命中与否都清空，保证一次性。
     */
    fun consume(packageName: String): MarketAppInfo? {
        val value = pending
        pending = null
        return value?.takeIf { it.packageName == packageName }
    }
}
