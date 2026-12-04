package top.app.market.viewmodel

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import top.app.market.domain.model.download.DownloadState
import top.app.market.domain.model.market.AppComments
import top.app.market.domain.model.market.AppDetail
import top.app.market.domain.model.market.AppSource
import top.app.market.domain.model.market.MarketAppInfo
import top.app.market.domain.model.market.isDownloadBlocked
import top.app.market.domain.model.market.isReservation
import top.app.market.domain.repository.DownloadRepository
import top.app.market.domain.repository.MarketRepository
import top.app.market.domain.repository.MarketSourceRepository
import top.app.market.domain.repository.PackageRepository
import top.app.market.domain.repository.UpdatePreferencesRepository
import top.app.market.platform.UiPlatform
import top.app.market.ui.navigation.AppDetailPrefetchCache
import top.app.market.ui.model.AppActionKind
import top.app.market.ui.model.actionKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope

const val APP_NOT_LISTED_MESSAGE = "应用商店尚未收录此应用"

@Immutable
data class AppDetailUiState(
    val loading: Boolean = true,
    val errorMessage: String = "",
    val detail: AppDetail? = null,
    /** Primary action for [detail]; derived from the app's resolved installed version (no I/O). */
    val actionKind: AppActionKind? = null,
    /** 当前详情是否为列表页数据构造的占位，真实数据到达后置 false。 */
    val isPreview: Boolean = false,
)

class AppDetailViewModel(
    private val sources: MarketSourceRepository,
    private val packages: PackageRepository,
    private val downloads: DownloadRepository,
    private val prefs: UpdatePreferencesRepository,
    private val uiPlatform: UiPlatform,
) : ViewModel() {

    private val _uiState = MutableStateFlow(AppDetailUiState())
    val uiState: StateFlow<AppDetailUiState> = _uiState.asStateFlow()

    val downloadStates: StateFlow<Map<String, DownloadState>> = downloads.states

    // Detail-page sections gated by user preference (all default off).
    val showComments: StateFlow<Boolean> = prefs.showAppComments
    val showSameDeveloper: StateFlow<Boolean> = prefs.showSameDeveloper
    val showPromotions: StateFlow<Boolean> = prefs.showPromotions

    // in-flight 去重靠 job 而非布尔标记：失败后必须允许重新加载，否则错误态永久卡死
    private var loadJob: Job? = null
    private val pendingDownloads = mutableSetOf<String>()

    init {
        viewModelScope.launch {
            packages.changes.collect { change ->
                refreshInstalledState(change)
            }
        }
    }

    fun load(
        appId: Long,
        packageName: String,
        externalQuery: String? = null,
        source: AppSource = AppSource.XIAOMI,
        preview: MarketAppInfo? = null,
    ) {
        if (loadJob?.isActive == true) return
        if (_uiState.value.detail != null && !_uiState.value.isPreview) return
        // 首帧秒出按优先级取数据：
        // 1) 预取缓存（列表页后台已拿到的完整详情，含截图）→ 连预览图都能首帧直出；
        // 2) 列表页 MarketAppInfo 占位 → 只有标题/图标/基础信息，预览图等网络返回；
        // 两者都标记 isPreview=true，网络详情到达后静默覆盖，用户几乎无感。
        val prefetched = AppDetailPrefetchCache.get(packageName)
        if (_uiState.value.detail == null && prefetched != null) {
            _uiState.update {
                it.copy(
                    loading = false,
                    errorMessage = "",
                    detail = prefetched,
                    actionKind = prefetched.app.actionKind(),
                    isPreview = true,
                )
            }
        } else if (_uiState.value.detail == null && preview != null) {
            _uiState.update {
                it.copy(
                    loading = false,
                    errorMessage = "",
                    detail = preview.asPlaceholderDetail(),
                    actionKind = preview.actionKind(),
                    isPreview = true,
                )
            }
        } else {
            _uiState.update { it.copy(loading = true, errorMessage = "") }
        }
        loadJob = viewModelScope.launch {
            try {
                val detail = sources.appDetail(source, appId, packageName, externalQuery).withInstalledState()
                _uiState.update {
                    it.copy(
                        loading = false,
                        detail = detail,
                        actionKind = detail.app.actionKind(),
                        isPreview = false,
                    )
                }
                loadOptionalSections(source, detail)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                _uiState.update {
                    // 占位已在时保留它、静默失败，避免把已显示的内容替换成错误页；
                    // 无占位才落到错误态。
                    if (it.isPreview && it.detail != null) {
                        it.copy(loading = false)
                    } else {
                        it.copy(loading = false, errorMessage = error.message ?: APP_NOT_LISTED_MESSAGE)
                    }
                }
            }
        }
    }

    /** 把列表页已有的 MarketAppInfo 补成最小可用的占位详情，仅填充已掌握的信息。 */
    private fun MarketAppInfo.asPlaceholderDetail(): AppDetail = AppDetail(
        app = this,
        brief = "",
        introduction = "",
        changeLog = changeLog,
        category = category,
        ageClassification = "",
        downloadCount = downloadCount,
        registrationNum = "",
        updateTime = 0L,
        privacyUrl = "",
        screenshots = emptyList(),
        comments = emptyList(),
        sameDeveloperApps = emptyList(),
        promotions = emptyList(),
    )

    private fun loadOptionalSections(source: AppSource, detail: AppDetail) {
        viewModelScope.launch {
            prefs.initialized.first { it }
            supervisorScope {
                if (prefs.showAppComments.value) launch {
                    runCatchingCancellable { sources.appComments(source, detail.app) }
                        .onSuccess { comments ->
                            updateCurrentDetail(detail) {
                                it.copy(
                                    comments = comments.items,
                                    commentCount = maxOf(it.commentCount, comments.totalCount),
                                )
                            }
                        }
                }
                if (prefs.showSameDeveloper.value) launch {
                    runCatchingCancellable { sources.sameDeveloperApps(source, detail.app) }
                        .onSuccess { apps -> updateCurrentDetail(detail) { it.copy(sameDeveloperApps = apps) } }
                }
            }
        }
    }

    /** 匿名第三方商店不认识本机，已安装版本得自己补，否则已装应用会显示成「安装」。 */
    private suspend fun AppDetail.withInstalledState(): AppDetail {
        val name = app.packageName
        val installedVersionCode = packages.installedVersionCodes(listOf(name))[name] ?: 0L
        if (installedVersionCode <= 0L) return this
        return copy(
            app = app.copy(
                installedVersionCode = installedVersionCode,
                installedVersionName = packages.installedVersionName(name).orEmpty(),
            )
        )
    }

    private fun updateCurrentDetail(expected: AppDetail, transform: (AppDetail) -> AppDetail) {
        _uiState.update { state ->
            val current = state.detail
            if (current == null ||
                current.app.appId != expected.app.appId ||
                current.app.packageName != expected.app.packageName
            ) {
                state
            } else {
                state.copy(detail = transform(current))
            }
        }
    }

    private fun refreshInstalledState(change: top.app.market.domain.model.installed.PackageChange) {
        val packageName = change.packageName
        val current = _uiState.value.detail ?: return
        if (current.app.packageName != packageName) return
        _uiState.update { state ->
            val detail = state.detail
            if (detail?.app?.packageName != packageName) {
                state
            } else {
                val app = detail.app.copy(
                    installedVersionCode = change.installedVersionCode ?: 0L,
                    installedVersionName = change.installedVersionName,
                )
                state.copy(
                    detail = detail.copy(app = app),
                    actionKind = app.actionKind(),
                )
            }
        }
    }

    fun install(app: MarketAppInfo) {
        if (app.isReservation() || app.isDownloadBlocked()) return
        if (!pendingDownloads.add(app.packageName)) return
        viewModelScope.launch {
            try {
                runCatchingCancellable { downloadMeta(app, app.actionKind() == AppActionKind.UPDATE) }
                    .onSuccess { downloads.start(it) }
                    .onFailure { uiPlatform.showToast(it.message ?: "Download failed") }
            } finally {
                pendingDownloads.remove(app.packageName)
            }
        }
    }

    fun redownload(app: MarketAppInfo) {
        if (app.isDownloadBlocked()) return
        if (!pendingDownloads.add(app.packageName)) return
        viewModelScope.launch {
            try {
                runCatchingCancellable { downloadMeta(app, update = false) }
                    .onSuccess { downloads.start(it, installAfterDownload = false) }
                    .onFailure { uiPlatform.showToast(it.message ?: "Download failed") }
            } finally {
                pendingDownloads.remove(app.packageName)
            }
        }
    }

    private suspend fun downloadMeta(app: MarketAppInfo, update: Boolean) =
        if (update) sources.downloadUpdateMeta(app.source, app)
        else sources.downloadMeta(app.source, app, app.displayName)

    fun openApp(app: MarketAppInfo) {
        // OPPO/三星/华为的 openLink 只是商店深链回退，不是已安装应用的启动目标
        val opened = if (app.source.capabilities.prefersOpenLinkLaunch) {
            packages.openLink(app.openLink) || packages.openApp(app.packageName)
        } else {
            packages.openApp(app.packageName) || packages.openLink(app.openLink)
        }
        if (!opened) {
            uiPlatform.showToast(app.packageName)
        }
    }

    fun installDownloaded(packageName: String) = downloads.install(packageName)
    fun cancelDownload(packageName: String) = downloads.cancel(packageName)
    fun clearDownload(packageName: String) = downloads.clear(packageName)
}

internal suspend fun loadRequestedDetail(
    market: MarketRepository,
    appId: Long,
    packageName: String,
    externalQuery: String?,
): AppDetail {
    val detail = market.appDetail(appId.coerceAtLeast(0L), packageName, externalQuery)
    if (detail.app.appId <= 0L || detail.app.packageName.isBlank()) {
        error(APP_NOT_LISTED_MESSAGE)
    }
    return detail
}

internal suspend fun loadOptionalDetailSections(
    market: MarketRepository,
    detail: AppDetail,
    loadComments: Boolean,
    loadSameDeveloper: Boolean,
    onCommentsLoaded: (AppComments) -> Unit,
    onSameDeveloperLoaded: (List<MarketAppInfo>) -> Unit,
) = supervisorScope {
    if (loadComments) {
        launch {
            loadOptionalSection(
                request = { market.appComments(detail.app.appId, detail.app.versionCode) },
                onLoaded = onCommentsLoaded,
            )
        }
    }
    if (loadSameDeveloper) {
        launch {
            loadOptionalSection(
                request = { market.sameDeveloperApps(detail.app.appId) },
                onLoaded = onSameDeveloperLoaded,
            )
        }
    }
}

private suspend fun <T> loadOptionalSection(
    request: suspend () -> T,
    onLoaded: (T) -> Unit,
) {
    try {
        onLoaded(request())
    } catch (error: CancellationException) {
        throw error
    } catch (_: Throwable) {
        // Optional sections must never hold back or replace the basic detail content.
    }
}
