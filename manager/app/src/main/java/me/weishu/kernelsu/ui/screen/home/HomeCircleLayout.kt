package me.weishu.kernelsu.ui.screen.home

import androidx.compose.runtime.Composable

/**
 * Old-style home: one horizontal status card on top, then the info list
 * (rendered by HomeBody) with superuser / module counts as rows.
 */
@Composable
internal fun CircleHomeContent(
    state: HomeUiState,
    actions: HomeActions,
    superuserCount: Int,
    moduleEnabledCount: Int,
) {
    StatusCard(
        state = state,
        actions = actions,
    )
}
