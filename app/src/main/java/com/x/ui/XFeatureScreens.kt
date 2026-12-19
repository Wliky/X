package com.x.ui

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.x.ui.components.*
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.ScrollBehavior
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun FeaturesPage(
        title: String,
        features: List<FeatureUi>,
        scrollBehavior: ScrollBehavior,
        contentBottomPadding: Dp,
        onOpen: (FeatureUi) -> Unit,
        onToggle: (String, Boolean) -> Unit
) {
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var category by rememberSaveable { mutableStateOf("") }
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    fun leaveSearch() {
        if (!searching) return
        keyboard?.hide()
        focusManager.clearFocus()
        searching = false
        query = ""
    }
    Scaffold(
            topBar = {
                XTopBar(
                        title = title,
                        scrollBehavior = scrollBehavior,
                        actions = {
                            if (!searching) {
                                IconButton(
                                        onClick = { searching = true },
                                        minWidth = 48.dp,
                                        minHeight = 48.dp
                                ) {
                                    Icon(
                                            imageVector = XIcons.Search,
                                            contentDescription = "搜索功能",
                                            tint = MiuixTheme.colorScheme.onSurface,
                                            modifier = Modifier.size(24.dp)
                                    )
                                }
                            }
                        }
                )
            }
    ) { pagePadding ->
        FeaturesScreen(
                features = features,
                scrollBehavior = scrollBehavior,
                topInset = pagePadding.calculateTopPadding(),
                contentBottomPadding = contentBottomPadding,
                searching = searching,
                query = query,
                onQueryChange = { query = it },
                category = category,
                onCategoryChange = { category = it },
                onLeaveSearch = ::leaveSearch,
                onOpen = onOpen,
                onToggle = onToggle
        )
    }
}

@Composable
internal fun FeaturesScreen(
        features: List<FeatureUi>, scrollBehavior: ScrollBehavior, topInset: Dp, contentBottomPadding: Dp,
        searching: Boolean, query: String, onQueryChange: (String) -> Unit,
        category: String, onCategoryChange: (String) -> Unit, onLeaveSearch: () -> Unit,
        onOpen: (FeatureUi) -> Unit, onToggle: (String, Boolean) -> Unit
) {
    val groups = remember(features) { featureTabItems(features).groupBy { it.group } }
    val categories = remember(groups) { FeatureGroup.entries.filter { it in groups && it != FeatureGroup.AI } }
    val selected = categories.firstOrNull { it.name == category } ?: categories.firstOrNull()
    val sections = remember(selected, groups) { groups[selected].orEmpty().groupBy { it.sectionTitle() } }
    val listState = rememberLazyListState()
    val words = if (searching) query.trim() else ""
    val search = remember(features) { FeatureSearch(features) }
    val hits = remember(search, words) {
        if (words.isBlank()) emptyList() else search.find(words)
    }
    val keyboard = LocalSoftwareKeyboardController.current
    val tabLabels = remember(categories) { categories.map { it.title } }
    fun selectPage(index: Int) {
        val next = categories.getOrNull(index) ?: return
        if (next.name == category) return
        onCategoryChange(next.name)
        listState.requestScrollToItem(0)
    }
    val currentQuery by rememberUpdatedState(query)
    val currentCategories by rememberUpdatedState(categories)
    val currentSelected by rememberUpdatedState(selected)
    val currentTabLabels by rememberUpdatedState(tabLabels)
    val currentSelectPage by rememberUpdatedState(::selectPage)
    val currentOnQueryChange by rememberUpdatedState(onQueryChange)
    val currentOnLeaveSearch by rememberUpdatedState(onLeaveSearch)
    val currentKeyboard by rememberUpdatedState(keyboard)
    LaunchedEffect(words) { listState.requestScrollToItem(0) }
    XPage(scrollBehavior, topInset = topInset, contentBottomPadding = contentBottomPadding, listState = listState) {
        if (searching || categories.size > 1) {
            item(key = "features_header") {
                Crossfade(
                        targetState = searching,
                        animationSpec = tween(180),
                        modifier = Modifier.fillMaxWidth(),
                        label = "featureHeader"
                ) { inSearch ->
                    if (inSearch) {
                        XSearchInput(
                                query = currentQuery,
                                onQueryChange = { currentOnQueryChange(it) },
                                label = "搜索功能",
                                expanded = true,
                                onExpandedChange = { if (!it) currentOnLeaveSearch() },
                                onSearch = { currentKeyboard?.hide() },
                                collapseOnFocusLost = false,
                                modifier = Modifier.padding(top = 12.dp).padding(horizontal = 12.dp)
                        )
                    } else {
                        XTabs(currentTabLabels, currentCategories.indexOf(currentSelected),
                                onSelected = { currentSelectPage(it) },
                                modifier = Modifier.padding(top = 12.dp))
                    }
                }
            }
        }
        if (words.isNotBlank()) group(title = "搜索结果 · ${hits.size} 项", key = "feature_results") {
            if (hits.isEmpty()) XTextRow("没有相关功能", "换个关键词试试")
            hits.forEach { feature -> key(feature.id) { FeatureRow(feature, true, onOpen, onToggle) } }
        } else {
            sections.forEach { (section, items) ->
                val enabled = items.count { it.enabled }
                group(title = "$section · 已开启 $enabled/${items.size}", key = section) {
                    items.forEach { feature ->
                        key(feature.id) { FeatureRow(feature, onOpen = onOpen, onToggle = onToggle) }
                    }
                }
            }
        }
    }
}
