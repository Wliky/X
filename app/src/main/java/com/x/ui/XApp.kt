package com.x.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerDefaults.flingBehavior
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.x.compat.HostAdapter
import com.x.core.XLog
import com.x.diagnostics.DiagnosticsSnapshot
import com.x.diagnostics.AdaptationDiagnostic
import com.x.feature.FeatureRegistry
import com.x.host.HostVersion
import com.x.ui.blur.BlurredBar
import com.x.ui.blur.LocalEnableBlur
import com.x.ui.blur.XPageBlurScope
import com.x.ui.blur.rememberBlurBackdrop
import com.x.ui.components.XArrowSwitchRow
import com.x.ui.components.XArrowRow
import com.x.ui.components.XBackButton
import com.x.ui.components.XPage
import com.x.ui.components.XSwitchRow
import com.x.ui.components.XTopBar
import com.x.ui.components.group
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationBarDefaults
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.NavigationBar
import top.yukonga.miuix.kmp.basic.NavigationBarItem
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.blur.LayerBackdrop
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.nav.core.NavKey
import top.yukonga.miuix.kmp.nav.core.NavDisplay
import top.yukonga.miuix.kmp.nav.core.rememberNavController
import top.yukonga.miuix.kmp.nav.transition.NavSwipeDirection
import top.yukonga.miuix.kmp.nav.transition.NavTransitions
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PagerNavigationSpringSpec

internal const val TAB_FEATURES = "tab:features"
internal const val TAB_SETTINGS = "tab:settings"
internal const val TAB_HOME = "tab:home"
internal const val TAB_AI = "tab:ai"

/** 底栏项目，按宿主收起没有内容的页面。 */
private fun navItems(hostId: String): List<XNavItem> {
    val items = mutableListOf(
            XNavItem(TAB_HOME, "主页", XIcons.Home),
            XNavItem(TAB_FEATURES, "功能", XIcons.GridView)
    )
    if (!FeatureRegistry.isQq(hostId)) items += XNavItem(TAB_AI, "智能", XIcons.Assistant)
    items += XNavItem(TAB_SETTINGS, "设置", XIcons.Settings)
    return items
}

private data class XNavItem(
        val tab: String,
        val label: String,
        val icon: ImageVector
)

private const val FEATURE_PREFIX = "feature:"

internal const val ROUTE_THEME = "theme"
internal const val ROUTE_DATA = "data"
internal const val ROUTE_LOGS = "logs"
internal const val ROUTE_COMPATIBILITY = "compatibility"
internal const val ROUTE_OPEN_SOURCE = "open_source"
internal const val ROUTE_CHANGELOG = "changelog"
internal const val ROUTE_AVAILABILITY = "availability"
internal const val ROUTE_AI = "ai_config"
internal const val ROUTE_AI_SERVICE = "ai_service"
internal const val ROUTE_API = "api_config"
internal const val ROUTE_API_SERVICE = "api_service"
private const val AI_SERVICE_NEW = "new"

@Serializable
private sealed interface XNavRoute : NavKey {
    @Serializable data object Main : XNavRoute
    @Serializable data class Detail(val route: String) : XNavRoute
}

internal data class XNavPrefs(
        val floatingBar: Boolean = false,
        val swipeBack: Boolean = false,
        val blur: Boolean = false
)

@Composable
internal fun XApp(
         appVersion: String,
         deviceModel: String?,
         hostVersion: HostVersion?,
        hostAdapter: HostAdapter?,
        diagnostics: DiagnosticsSnapshot?,
        adaptationDiagnostic: AdaptationDiagnostic?,
        diagnosticsRequest: Int = 0,
        openFeatureId: String? = null,
        openFeatureRequest: Int = 0,
        features: List<FeatureUi>,
        themeMode: ThemeMode,
        chat: ChatUi,
        moments: MomentsUi,
        tools: ToolsUi,
        data: DataUi,
        dataActions: DataActions,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateTextSetting: (String, String) -> Unit,
        onUpdateFlagSetting: (String, Boolean) -> Unit,
        onPickLocation: () -> Unit = {},
        onThemeChange: (ThemeMode) -> Unit,
        navPrefs: XNavPrefs,
        onNavPrefsChange: (XNavPrefs) -> Unit,
        logLevel: XLog.Level,
        onLogLevelChange: (XLog.Level) -> Unit,
        pendingRestart: PendingRestart = PendingRestart(),
        onOpenRestart: () -> Unit = {},
        onRefreshDiagnostics: () -> Unit = {},
        onBackState: (Boolean, () -> Unit) -> Unit = { _, _ -> },
        onClose: () -> Unit
) {
    val navController = rememberNavController<XNavRoute>(XNavRoute.Main)
    val items = remember(data.hostId) { navItems(data.hostId) }
    val pagerState = rememberPagerState(pageCount = { items.size })
    val scope = rememberCoroutineScope()

    fun openDetail(route: String) {
        val destination = XNavRoute.Detail(route)
        if (navController.backStack.lastOrNull() != destination) navController.push(destination)
    }

    LaunchedEffect(diagnosticsRequest) {
        if (diagnosticsRequest > 0) {
            val diagnostic = features.firstOrNull { it.kind == FeatureKind.DIAGNOSTICS }
            val route = diagnostic?.let { FEATURE_PREFIX + it.id } ?: ROUTE_COMPATIBILITY
            openDetail(route)
        }
    }

    LaunchedEffect(openFeatureRequest) {
        if (openFeatureRequest > 0) {
            features.firstOrNull { it.id == openFeatureId }?.let { openDetail(FEATURE_PREFIX + it.id) }
        }
    }

    val detailRoute = (navController.backStack.lastOrNull() as? XNavRoute.Detail)?.route
    val feature = detailRoute?.let { current ->
        features.firstOrNull { FEATURE_PREFIX + it.id == current }
    }
    val settingsRoute = detailRoute?.takeIf { isSettingsRoute(it) }
    LaunchedEffect(detailRoute) {
        if (feature?.kind == FeatureKind.DIAGNOSTICS) onRefreshDiagnostics()
    }
    val isDetail = feature != null || settingsRoute != null

    LaunchedEffect(detailRoute, isDetail) {
        if (detailRoute != null && !isDetail) {
            navController.pop()
        }
    }

    SideEffect {
        onBackState(navController.backStack.size == 1) {
            if (navController.backStack.size > 1) navController.pop() else onClose()
        }
    }

    val homeScrollBehavior = MiuixScrollBehavior()
    val featuresScrollBehavior = MiuixScrollBehavior()
    val aiScrollBehavior = MiuixScrollBehavior()
    val settingsScrollBehavior = MiuixScrollBehavior()

    val pageStates = rememberSaveableStateHolder()

    val floatingBar = navPrefs.floatingBar
    val mainPagerState = rememberMainPagerState(pagerState, scope)
    LaunchedEffect(mainPagerState) {
        snapshotFlow { pagerState.currentPage }.collect { mainPagerState.syncFromPager() }
    }
    val onSelectTab: (Int) -> Unit = remember(mainPagerState) { mainPagerState::select }
    val blurEnabled = navPrefs.blur
    val bottomBlurBackdrop = rememberBlurBackdrop(blurEnabled)

    val overview = remember(hostVersion, hostAdapter, diagnostics, features, adaptationDiagnostic, pendingRestart) {
        hostOverview(hostVersion, hostVersion?.let { hostAdapter?.statusFor(it) }, diagnostics, features,
                adaptationDiagnostic, pendingRestart)
    }

    CompositionLocalProvider(LocalEnableBlur provides blurEnabled) {
        NavDisplay(
                navController = navController,
                modifier = Modifier.fillMaxSize().clipToBounds(),
                transition = NavTransitions.MiuixDefault
        ) {
            entry<XNavRoute.Main> {
                Scaffold(
                        modifier = Modifier.fillMaxSize(),
                        containerColor = Color.Transparent,
                        bottomBar = {
                            val selectedIndex = mainPagerState.selectedPage
                            if (floatingBar) {
                                FloatingMainNavigation(items, selectedIndex, bottomBlurBackdrop, onSelectTab)
                            } else {
                                MainNavigation(items, selectedIndex, bottomBlurBackdrop, onSelectTab)
                            }
                        }
                ) { padding ->
                    MainTabs(
                            items = items,
                            pagerState = pagerState,
                            pageStates = pageStates,
                            onSelectTab = onSelectTab,
                            homeScrollBehavior = homeScrollBehavior,
                            featuresScrollBehavior = featuresScrollBehavior,
                            aiScrollBehavior = aiScrollBehavior,
                            settingsScrollBehavior = settingsScrollBehavior,
                            contentBottomPadding = padding.calculateBottomPadding(),
                            navigationBackdrop = bottomBlurBackdrop,
                            appVersion = appVersion,
                            deviceModel = deviceModel,
                            overview = overview,
                            hostVersion = hostVersion,
                            hostAdapter = hostAdapter,
                            diagnostics = diagnostics,
                            adaptationDiagnostic = adaptationDiagnostic,
                            data = data,
                            dataActions = dataActions,
                            themeMode = themeMode,
                            onThemeChange = onThemeChange,
                            features = features,
                            onToggleFeature = onToggleFeature,
                            pendingRestart = pendingRestart,
                            onOpenRestart = onOpenRestart,
                            onOpenDetail = ::openDetail
                    )
                }
            }
            entry<XNavRoute.Detail>(
                    swipeDismiss = if (navPrefs.swipeBack) {
                        NavSwipeDirection.LeftToRight
                    } else {
                        NavSwipeDirection.None
                    }
            ) { destination ->
                val detailScrollBehavior = MiuixScrollBehavior()
                XPageBlurScope {
                    if (destination.route == ROUTE_LOGS) {
                        ModuleLogsDestination(
                                appVersion = appVersion,
                                deviceModel = deviceModel,
                                hostVersion = hostVersion,
                                hostId = data.hostId,
                                logLevel = logLevel,
                                onLogLevelChange = onLogLevelChange,
                                onBack = { navController.pop() }
                        )
                    } else {
                        Scaffold(
                                modifier = Modifier.fillMaxSize(),
                                topBar = {
                                    XDestinationTopBar(
                                            route = destination.route,
                                            features = features,
                                            scrollBehavior = detailScrollBehavior,
                                            onBack = { navController.pop() }
                                    )
                                }
                        ) { detailPadding ->
                            XDestinationContent(
                                    route = destination.route,
                                    topInset = detailPadding.calculateTopPadding(),
                                    contentBottomPadding = detailPadding.calculateBottomPadding(),
                                    overview = overview,
                                    pendingRestart = pendingRestart,
                                    onOpenFeature = { id -> openDetail(FEATURE_PREFIX + id) },
                                    onOpenAvailability = { openDetail(ROUTE_AVAILABILITY) },
                                    onOpenRestart = onOpenRestart,
                                    onOpenData = { openDetail(ROUTE_DATA) },
                                    onOpenAiService = { id -> openDetail(ROUTE_AI_SERVICE + "/" + (id ?: AI_SERVICE_NEW)) },
                                    onOpenApiService = { id -> openDetail(ROUTE_API_SERVICE + "/" + (id ?: AI_SERVICE_NEW)) },
                                    hostVersion = hostVersion,
                                    hostAdapter = hostAdapter,
                                    diagnostics = diagnostics,
                                    adaptationDiagnostic = adaptationDiagnostic,
                                    features = features,
                                    chat = chat,
                                    moments = moments,
                                    tools = tools,
                                    data = data,
                                    dataActions = dataActions,
                                    onToggleFeature = onToggleFeature,
                                    onUpdateText = onUpdateTextSetting,
                                    onUpdateFlag = onUpdateFlagSetting,
                                    onPickLocation = onPickLocation,
                                    navPrefs = navPrefs,
                                    onNavPrefsChange = onNavPrefsChange,
                                    onBack = { navController.pop() },
                                    scrollBehavior = detailScrollBehavior
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun MainTabs(
        items: List<XNavItem>,
        pagerState: PagerState,
        pageStates: SaveableStateHolder,
        onSelectTab: (Int) -> Unit,
        homeScrollBehavior: ScrollBehavior,
        featuresScrollBehavior: ScrollBehavior,
        aiScrollBehavior: ScrollBehavior,
        settingsScrollBehavior: ScrollBehavior,
        contentBottomPadding: Dp,
        navigationBackdrop: LayerBackdrop?,
        appVersion: String,
        deviceModel: String?,
        overview: HostOverview,
        hostVersion: HostVersion?,
        hostAdapter: HostAdapter?,
        diagnostics: DiagnosticsSnapshot?,
        adaptationDiagnostic: AdaptationDiagnostic?,
        data: DataUi,
        dataActions: DataActions,
        themeMode: ThemeMode,
        onThemeChange: (ThemeMode) -> Unit,
        features: List<FeatureUi>,
        onToggleFeature: (String, Boolean) -> Unit,
        pendingRestart: PendingRestart,
        onOpenRestart: () -> Unit,
        onOpenDetail: (String) -> Unit
) {
    val onOpenAvailability = { onOpenDetail(ROUTE_AVAILABILITY) }
    HorizontalPager(
            state = pagerState,
            modifier = Modifier.fillMaxSize().then(
                    if (navigationBackdrop != null) Modifier.layerBackdrop(navigationBackdrop) else Modifier
            ),
            key = { page -> items[page].tab },
            overscrollEffect = null,
            flingBehavior = flingBehavior(state = pagerState, snapAnimationSpec = PagerNavigationSpringSpec)
    ) { page ->
        val item = items[page]
        pageStates.SaveableStateProvider(item.tab) {
            XPageBlurScope {
            if (item.tab == TAB_HOME) {
                Scaffold(
                        topBar = {
                            XTopBar(
                                    title = item.label,
                                    scrollBehavior = homeScrollBehavior
                            )
                        }
                ) { pagePadding ->
                    HomeScreen(
                            appVersion = appVersion,
                            deviceModel = deviceModel,
                            overview = overview,
                            diagnostics = diagnostics,
                            pendingRestart = pendingRestart,
                            data = data,
                            scrollBehavior = homeScrollBehavior,
                            topInset = pagePadding.calculateTopPadding(),
                            contentBottomPadding = contentBottomPadding,
                            onOpenReport = { onOpenDetail(ROUTE_COMPATIBILITY) },
                            onOpenFeatures = {
                                val index = items.indexOfFirst { it.tab == TAB_FEATURES }
                                if (index >= 0) onSelectTab(index)
                            },
                            onOpenAvailability = onOpenAvailability,
                            onOpenRestart = onOpenRestart,
                            onOpenData = { onOpenDetail(ROUTE_DATA) },
                            onOpenDiagnostics = {
                                val diagnostic = features.firstOrNull { it.kind == FeatureKind.DIAGNOSTICS }
                                if (diagnostic != null) onOpenDetail(FEATURE_PREFIX + diagnostic.id)
                            }
                    )
                }
            } else if (item.tab == TAB_FEATURES) {
                FeaturesPage(
                        title = item.label,
                        features = features,
                        scrollBehavior = featuresScrollBehavior,
                        contentBottomPadding = contentBottomPadding,
                        onOpen = { onOpenDetail(FEATURE_PREFIX + it.id) },
                        onToggle = onToggleFeature
                )
            } else if (item.tab == TAB_AI) {
                Scaffold(
                        topBar = { XTopBar(item.label, aiScrollBehavior) }
                ) { pagePadding ->
                    AiHomeScreen(features, aiScrollBehavior,
                            pagePadding.calculateTopPadding(), contentBottomPadding,
                            onOpen = { onOpenDetail(FEATURE_PREFIX + it.id) },
                            onOpenSettings = { onOpenDetail(ROUTE_AI) }, onOpenApi = { onOpenDetail(ROUTE_API) }, onToggle = onToggleFeature,
                            active = pagerState.currentPage == page)
                }
            } else if (item.tab == TAB_SETTINGS) {
                Scaffold(
                        topBar = {
                            XTopBar(
                                    title = item.label,
                                    scrollBehavior = settingsScrollBehavior
                            )
                        }
                ) { pagePadding ->
                    SettingsScreen(
                            overview = overview,
                            themeMode = themeMode,
                            onThemeChange = onThemeChange,
                            data = data,
                            dataActions = dataActions,
                            scrollBehavior = settingsScrollBehavior,
                            topInset = pagePadding.calculateTopPadding(),
                            contentBottomPadding = contentBottomPadding,
                            onOpenRoute = onOpenDetail
                    )
                }
            }
            }
        }
    }
}

/** 主界面 pager 与底栏共享的选中页：点击底栏立即切选中，拖动时跟随 pager 当前页。 */
private class MainPagerState(
        private val pagerState: PagerState,
        private val scope: CoroutineScope
) {
    var selectedPage by mutableIntStateOf(pagerState.currentPage)
        private set

    private var navigating = false
    private var revision = 0
    private var navJob: Job? = null

    fun select(index: Int) {
        if (index == selectedPage) return
        val token = ++revision
        navJob?.cancel()
        selectedPage = index
        navigating = true
        navJob = scope.launch {
            try {
                pagerState.scrollToPage(index)
            } finally {
                if (token == revision) {
                    navigating = false
                    if (pagerState.currentPage != index) selectedPage = pagerState.currentPage
                }
            }
        }
    }

    fun syncFromPager() {
        if (!navigating && selectedPage != pagerState.currentPage) {
            selectedPage = pagerState.currentPage
        }
    }
}

@Composable
private fun rememberMainPagerState(
        pagerState: PagerState,
        scope: CoroutineScope
): MainPagerState = remember(pagerState, scope) { MainPagerState(pagerState, scope) }

@Composable
private fun RowScope.XNavigationItems(
        items: List<XNavItem>,
        selectedIndex: Int,
        onSelect: (Int) -> Unit
) {
    items.forEachIndexed { index, item ->
        NavigationBarItem(
                selected = selectedIndex == index,
                onClick = { onSelect(index) },
                icon = item.icon,
                label = item.label
        )
    }
}

@Composable
private fun MainNavigation(
        items: List<XNavItem>,
        selectedIndex: Int,
        backdrop: LayerBackdrop?,
        onSelect: (Int) -> Unit
) {
    BlurredBar(backdrop) {
        NavigationBar(
                color = if (backdrop != null) Color.Transparent
                else MiuixTheme.colorScheme.surface
        ) {
            XNavigationItems(items, selectedIndex, onSelect)
        }
    }
}

@Composable
private fun FloatingMainNavigation(
        navItems: List<XNavItem>,
        selectedIndex: Int,
        backdrop: LayerBackdrop?,
        onSelect: (Int) -> Unit
) {
    val items = remember(navItems) {
        navItems.map { GlassNavigationItem(icon = it.icon, label = it.label) }
    }
    val itemWidth = GlassNavigationBarDefaults.Height + GlassNavigationBarDefaults.ContentPaddingHorizontal * 2
    val barWidth = itemWidth * items.size + GlassNavigationBarDefaults.ContentPaddingHorizontal * 2
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp), contentAlignment = Alignment.BottomCenter) {
        GlassNavigationBar(
                items = items,
                selectedIndex = selectedIndex.coerceIn(navItems.indices),
                onSelect = onSelect,
                backdrop = backdrop,
                modifier = Modifier.widthIn(max = barWidth)
        )
    }
}

@Composable
private fun XDestinationTopBar(
        route: String,
        features: List<FeatureUi>,
        scrollBehavior: ScrollBehavior,
        onBack: () -> Unit
) {
    val feature = features.firstOrNull { FEATURE_PREFIX + it.id == route }
    val settingsRoute = route.takeIf { isSettingsRoute(it) }
    val isDetail = feature != null || settingsRoute != null
    val title = when {
        feature != null -> feature.title
        settingsRoute != null -> settingsRouteTitle(settingsRoute)
        else -> ""
    }
    XTopBar(
            title = title,
            scrollBehavior = scrollBehavior,
            navigationIcon = {
                if (isDetail) {
                    XBackButton(onClick = onBack)
                }
            }
    )
}

@Composable
private fun XDestinationContent(
        route: String,
        topInset: Dp,
        contentBottomPadding: Dp,
        overview: HostOverview,
        pendingRestart: PendingRestart,
        onOpenFeature: (String) -> Unit,
        onOpenAvailability: () -> Unit,
        onOpenRestart: () -> Unit,
        onOpenData: () -> Unit,
        onOpenAiService: (String?) -> Unit,
        onOpenApiService: (String?) -> Unit,
        hostVersion: HostVersion?,
        hostAdapter: HostAdapter?,
        diagnostics: DiagnosticsSnapshot?,
        adaptationDiagnostic: AdaptationDiagnostic?,
        features: List<FeatureUi>,
        chat: ChatUi,
        moments: MomentsUi,
        tools: ToolsUi,
        data: DataUi,
        dataActions: DataActions,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateText: (String, String) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        onPickLocation: () -> Unit,
        navPrefs: XNavPrefs,
        onNavPrefsChange: (XNavPrefs) -> Unit,
        onBack: () -> Unit,
        scrollBehavior: ScrollBehavior
) {
    val feature = features.firstOrNull { FEATURE_PREFIX + it.id == route }
    val settingsRoute = route.takeIf { isSettingsRoute(it) }

    when {
        feature != null -> FeatureDetailContent(
                feature = feature,
                chat = chat,
                moments = moments,
                tools = tools,
                diagnostics = diagnostics,
                adaptationDiagnostic = adaptationDiagnostic,
                unavailable = overview.unavailable.size,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                onUpdateFlag = onUpdateFlag,
                onPickLocation = onPickLocation,
                onOpenAvailability = onOpenAvailability,
                onOpenApiService = onOpenApiService,
                onBack = onBack
        )

        settingsRoute != null && settingsRoute.startsWith(ROUTE_API_SERVICE) -> ApiServiceScreen(
                settingsRoute.removePrefix(ROUTE_API_SERVICE).trimStart('/').takeIf { it.isNotBlank() && it != AI_SERVICE_NEW },
                scrollBehavior, topInset, contentBottomPadding, onBack)

        settingsRoute != null && settingsRoute.startsWith(ROUTE_AI_SERVICE) -> AiServiceScreen(
                profileId = settingsRoute.removePrefix(ROUTE_AI_SERVICE).trimStart('/')
                        .takeIf { it.isNotBlank() && it != AI_SERVICE_NEW },
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack
        )

        settingsRoute != null -> when (settingsRoute) {
            ROUTE_API -> ApiConfigScreen(
                    scrollBehavior = scrollBehavior,
                    topInset = topInset,
                    contentBottomPadding = contentBottomPadding,
                    onOpenService = onOpenApiService
            )
            ROUTE_AI -> AiConfigScreen(scrollBehavior, topInset, contentBottomPadding, onOpenAiService, onBack)
            ROUTE_THEME -> ThemeConfigScreen(
                    navPrefs = navPrefs,
                    onNavPrefsChange = onNavPrefsChange,
                    scrollBehavior = scrollBehavior,
                    topInset = topInset,
                    contentBottomPadding = contentBottomPadding
            )

            ROUTE_DATA -> DataDetailScreen(
                    data = data,
                    actions = dataActions,
                    scrollBehavior = scrollBehavior,
                    topInset = topInset,
                    contentBottomPadding = contentBottomPadding
            )

            ROUTE_COMPATIBILITY -> CompatibilityDetailScreen(
                    overview = overview,
                    onOpenFeature = onOpenFeature,
                    hostVersion = hostVersion,
                    hostAdapter = hostAdapter,
                    data = data,
                    actions = dataActions,
                    scrollBehavior = scrollBehavior,
                    topInset = topInset,
                    contentBottomPadding = contentBottomPadding
            )

            ROUTE_AVAILABILITY -> AvailabilityScreen(
                    overview = overview,
                    pendingRestart = pendingRestart,
                    data = data,
                    issues = remember(diagnostics, overview.recorded) {
                        if (overview.recorded) diagnostics?.let(::diagnosticsIssues).orEmpty()
                        else emptyList()
                    },
                    scrollBehavior = scrollBehavior,
                    topInset = topInset,
                    contentBottomPadding = contentBottomPadding,
                    onOpenFeature = onOpenFeature,
                    onRestart = onOpenRestart,
                    onData = onOpenData
            )

            ROUTE_OPEN_SOURCE -> OpenSourceLicensesScreen(
                    scrollBehavior = scrollBehavior,
                    topInset = topInset,
                    contentBottomPadding = contentBottomPadding
            )

            ROUTE_CHANGELOG -> ChangelogScreen(
                    scrollBehavior = scrollBehavior,
                    topInset = topInset,
                    contentBottomPadding = contentBottomPadding
            )

            else -> Unit
        }
    }
}

@Composable
private fun FeatureDetailContent(
        feature: FeatureUi,
        chat: ChatUi,
        moments: MomentsUi,
        tools: ToolsUi,
        diagnostics: DiagnosticsSnapshot?,
        adaptationDiagnostic: AdaptationDiagnostic?,
        unavailable: Int,
        scrollBehavior: ScrollBehavior,
        topInset: Dp,
        contentBottomPadding: Dp,
        onToggleFeature: (String, Boolean) -> Unit,
        onUpdateText: (String, String) -> Unit,
        onUpdateFlag: (String, Boolean) -> Unit,
        onPickLocation: () -> Unit,
        onOpenAvailability: () -> Unit,
        onOpenApiService: (String?) -> Unit,
        onBack: () -> Unit
) {
    when (feature.kind) {
        FeatureKind.API -> ApiConfigScreen(scrollBehavior, topInset, contentBottomPadding, onOpenApiService)
        FeatureKind.AI -> AiFeatureScreen(
                feature, scrollBehavior, topInset, contentBottomPadding,
                { onToggleFeature(feature.id, it) }, onBack
        )
        FeatureKind.ANTI_REVOKE -> AntiRevokeDetailScreen(
                chat = chat,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                onUpdateFlag = onUpdateFlag,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack
        )

        FeatureKind.MESSAGE_TIME -> MessageTimeDetailScreen(
                chat = chat,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack
        )

        FeatureKind.REAL_NAME_TAIL -> RealNameTailDetailScreen(
                chat, feature, onToggleFeature, onUpdateText, onUpdateFlag, scrollBehavior,
                topInset, contentBottomPadding, onBack
        )

        FeatureKind.MOMENTS_BOTTOM_DETAIL -> MomentsBottomDetailScreen(
                moments = moments,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                onUpdateFlag = onUpdateFlag,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack
        )

        FeatureKind.FAKE_SNS -> SnsFakeDetailScreen(
                feature = feature,
                onToggleFeature = onToggleFeature,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding
        )

        FeatureKind.SNS_ANTI_RECALL -> SnsAntiRecallDetailScreen(
                moments = moments,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                onUpdateFlag = onUpdateFlag,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack
        )

        FeatureKind.FAKE_LOCATION -> FakeLocationDetailScreen(
                tools = tools,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                onUpdateFlag = onUpdateFlag,
                onPickLocation = onPickLocation,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack
        )

        FeatureKind.GAME_EMOJI -> GameEmojiDetailScreen(
                tools = tools,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding
        )

        FeatureKind.FAKE_BALANCE -> FakeBalanceDetailScreen(
                tools = tools,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack
        )

        FeatureKind.EXT_LOGIN -> ExtLoginDetailScreen(
                tools = tools,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateFlag = onUpdateFlag,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding
        )

        FeatureKind.RED_PACKET_DETAILS -> RedPacketDetailsDetailScreen(
                feature = feature,
                onToggleFeature = onToggleFeature,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding
        )

        FeatureKind.PAYMENT -> PaymentFeatureDetailScreen(
                tools, feature, onToggleFeature, onUpdateText, onUpdateFlag, scrollBehavior,
                topInset, contentBottomPadding, onBack
        )
        FeatureKind.MOMENTS_SOURCE -> MomentsSourceDetailScreen(
                moments, feature, onToggleFeature, onUpdateText, onUpdateFlag, scrollBehavior,
                topInset, contentBottomPadding, onBack
        )
        FeatureKind.GROUP_ACTIVITY -> GroupActivityScreen(
                chat, feature, onToggleFeature, onUpdateText, scrollBehavior, topInset,
                contentBottomPadding, onBack
        )
        FeatureKind.MESSAGE_TAIL -> MessageTailDetailScreen(
                moments, feature, onToggleFeature, onUpdateText, onUpdateFlag, scrollBehavior,
                topInset, contentBottomPadding, onBack
        )
        FeatureKind.REPEAT_MESSAGE -> RepeatMessageDetailScreen(
                chat, feature, onToggleFeature, onUpdateFlag, scrollBehavior, topInset, contentBottomPadding
        )
        FeatureKind.VOICE_FORWARD -> VoiceForwardDetailScreen(
                chat = chat,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateFlag = onUpdateFlag,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding
        )

        FeatureKind.EDIT_MESSAGE -> EditMessageDetailScreen(
                chat = chat,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateFlag = onUpdateFlag,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding
        )

        FeatureKind.FAKE_VOICE_DURATION -> FakeVoiceDurationDetailScreen(
                chat = chat,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                onUpdateFlag = onUpdateFlag,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack
        )

        FeatureKind.AUTO_ORIGINAL_IMAGE -> AutoOriginalImageDetailScreen(
                chat = chat,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateFlag = onUpdateFlag,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onBack = onBack
        )

        FeatureKind.SEC_MSG -> SecMsgDetailScreen(
                chat = chat,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateFlag = onUpdateFlag,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding
        )

        FeatureKind.WECHAT_STEP -> WeChatStepDetailScreen(
                tools = tools,
                feature = feature,
                onToggleFeature = onToggleFeature,
                onUpdateText = onUpdateText,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding
        )

        FeatureKind.FRIEND_CHECK -> FriendCheckDetailScreen(
                feature = feature,
                onToggleFeature = onToggleFeature,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding
        )

        FeatureKind.SCHEDULED_SEND -> ScheduledSendDetailScreen(
                feature = feature,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onToggleFeature = onToggleFeature
        )

        FeatureKind.DIAGNOSTICS -> DiagnosticsDetailScreen(
                diagnostics = diagnostics,
                adaptationDiagnostic = adaptationDiagnostic,
                unavailable = unavailable,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onOpenAvailability = onOpenAvailability
        )

        FeatureKind.GENERIC -> GenericFeatureDetailScreen(
                feature = feature,
                scrollBehavior = scrollBehavior,
                topInset = topInset,
                contentBottomPadding = contentBottomPadding,
                onToggle = { onToggleFeature(feature.id, it) }
        )
    }
}

private fun isSettingsRoute(route: String): Boolean =
        route.startsWith(ROUTE_AI_SERVICE) || route.startsWith(ROUTE_API_SERVICE) || when (route) {
            ROUTE_THEME, ROUTE_DATA, ROUTE_LOGS, ROUTE_COMPATIBILITY, ROUTE_OPEN_SOURCE, ROUTE_CHANGELOG,
            ROUTE_AI, ROUTE_AVAILABILITY, ROUTE_API -> true
            else -> false
        }

private fun settingsRouteTitle(route: String): String = when {
    route.startsWith(ROUTE_API_SERVICE) -> "编辑接口"
    route.startsWith(ROUTE_AI_SERVICE) -> "AI 服务"
    else -> when (route) {
        ROUTE_AI -> "AI 接口配置"
        ROUTE_API -> "API"
        ROUTE_THEME -> "个性化"
        ROUTE_DATA -> "存储与清理"
        ROUTE_COMPATIBILITY -> "版本适配"
        ROUTE_OPEN_SOURCE -> "项目与许可"
        ROUTE_CHANGELOG -> "更新日志"
        ROUTE_AVAILABILITY -> "功能可用性"
        else -> "设置"
    }
}

@Composable
internal fun FeatureRow(
        feature: FeatureUi,
        showGroup: Boolean = false,
        onOpen: (FeatureUi) -> Unit,
        onToggle: (String, Boolean) -> Unit
) {
    if (feature.kind == FeatureKind.DIAGNOSTICS) {
        XArrowRow(
                title = feature.title,
                summary = "常驻记录启动摘要、功能状态与接口解析",
                icon = feature.listIcon(),
                onClick = { onOpen(feature) }
        )
    } else {
        XArrowSwitchRow(
                title = feature.title,
                summary = (if (showGroup) feature.group.title + " · " else "") + feature.listSummary(),
                checked = feature.enabled,
                switchEnabled = feature.switchEnabled,
                icon = feature.listIcon(),
                onCheckedChange = { onToggle(feature.id, it) },
                onClick = { onOpen(feature) }
        )
    }
}

@Composable
private fun GenericFeatureDetailScreen(
        feature: FeatureUi,
        scrollBehavior: ScrollBehavior,
        topInset: Dp = 0.dp,
        contentBottomPadding: Dp = 0.dp,
        onToggle: (Boolean) -> Unit
) {
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding) {
        unavailableNotice(feature, "当前宿主版本不支持该功能。")
        group(title = "开关") {
            XSwitchRow(
                    title = feature.title,
                    icon = feature.listIcon(),
                    summary = if (feature.locked) "必开功能，不能关闭" else feature.listSummary(),
                    checked = feature.enabled,
                    enabled = feature.switchEnabled && !feature.locked,
                    onCheckedChange = onToggle
            )
        }
        featureFooter(feature)
    }
}

internal fun HostVersion?.displayText(): String =
        if (this == null || !isKnown) "未检测到" else displayName()

internal fun HostAdapter?.statusLabel(version: HostVersion? = null): String {
    if (this == null) {
        return "暂无匹配"
    }
    return if (version == null) "未检测到" else statusFor(version).label()
}
