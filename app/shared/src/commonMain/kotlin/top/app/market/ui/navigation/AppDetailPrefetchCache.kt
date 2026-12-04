package top.app.market.ui.navigation

import top.app.market.domain.model.market.AppDetail
import top.app.market.domain.model.market.MarketAppInfo
import top.app.market.domain.repository.MarketSourceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 详情页「截图预取」进程内缓存。
 *
 * 列表接口只返回图标、不返回截图，预览图必须等网络详情接口才能拿到 URL（实测 173~401ms）。
 * 为让预览图首帧即出：应用进入列表可视区后就后台预取它的完整详情（含截图）存进这里；
 * 用户点开详情时命中缓存，首帧直接用带截图的详情渲染，不必再等网络详情。
 *
 * 线程模型：cache / inFlight 只在主线程读写——[get] 与去重判断由 UI 调用；
 * 网络拉取在 Default，结果切回主线程写回。无锁，靠单线程访问保证安全。
 * inFlight 记录「正在预取」的包名，避免同一应用重复发请求。
 * LRU 上限防止长会话内存无界增长。纯内存、不持久化，预取失败静默。
 */
object AppDetailPrefetchCache {
    // 列表项进入可视区后需停留这么久才触发预取；快速划过的 item 会被 LazyList 销毁，
    // LaunchedEffect 随之取消、delay 不完成，因此不会为划过的应用发请求。
    const val VISIBLE_SETTLE_DELAY_MS = 150L

    // 可见性预取会随滑动累积更多应用，容量从 24 提到 64
    private const val MAX_ENTRIES = 64

    private val cache = LinkedHashMap<String, AppDetail>(MAX_ENTRIES, 0.75f, true)
    private val inFlight = HashSet<String>()

    /** 命中返回预取详情（含截图），未命中返回 null。同步读取，UI 线程调用。 */
    fun get(packageName: String): AppDetail? = cache[packageName]

    /** 单条写入并淘汰最久未用项（主线程）。 */
    private fun putOne(detail: AppDetail) {
        cache[detail.app.packageName] = detail
        while (cache.size > MAX_ENTRIES) {
            cache.remove(cache.entries.iterator().next().key)
        }
    }

    fun clear() {
        cache.clear()
        inFlight.clear()
    }

    /**
     * 单条预取——列表项进入可视区并停留后调用。
     * 已缓存或正在预取的包名直接跳过（去重），避免快速滑动/重复组合刷屏请求。
     * 拉取在 Default 串行进行，结果切回主线程写回；失败静默、不阻塞列表。
     */
    suspend fun prefetchOne(sources: MarketSourceRepository, app: MarketAppInfo) {
        val pkg = app.packageName
        if (pkg.isBlank() || cache.containsKey(pkg) || !inFlight.add(pkg)) return
        val detail = withContext(Dispatchers.Default) {
            runCatching { sources.appDetail(app.source, app.appId, pkg) }.getOrNull()
        }
        inFlight.remove(pkg)
        if (detail != null) putOne(detail)
    }

    /**
     * 批量预取首屏若干应用的完整详情（含截图）。串行、后台线程、失败静默。
     * 与 [prefetchOne] 共用去重：已缓存 / 预取中的包名不再发请求。
     *
     * @param limit 最多预取几个。
     */
    suspend fun prefetch(
        sources: MarketSourceRepository,
        apps: List<MarketAppInfo>,
        limit: Int = 6,
    ) {
        val targets = apps.asSequence()
            .filter { it.packageName.isNotBlank() && !cache.containsKey(it.packageName) }
            .take(limit)
            .filter { inFlight.add(it.packageName) }
            .toList()
        if (targets.isEmpty()) return
        val fetched = withContext(Dispatchers.Default) {
            targets.mapNotNull { app ->
                runCatching { sources.appDetail(app.source, app.appId, app.packageName) }.getOrNull()
            }
        }
        targets.forEach { inFlight.remove(it.packageName) }
        fetched.forEach(::putOne)
    }
}
