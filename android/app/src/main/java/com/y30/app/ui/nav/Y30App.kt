package com.y30.app.ui.nav

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Chat
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.y30.app.ui.calls.CallLogScreen
import com.y30.app.ui.chat.ChatScreen
import com.y30.app.ui.diary.DiaryScreen
import com.y30.app.ui.phone.PhoneScreen
import com.y30.app.ui.settings.SettingsScreen

/**
 * 底部导航的四个屏幕。索引即 Tab 顺序：聊天 → 日记 → 调用审查 → 设置。
 * 切换时按索引方向做左右滑 + 轻微回弹（弹簧）转场，
 * 大体等价于 MotionScheme.expressive 的屏幕过渡语义。
 */
private enum class ScreenTab(val label: String, val icon: ImageVector) {
    Chat("聊天", Icons.Rounded.Chat),
    Diary("日记", Icons.Rounded.EditNote),
    Calls("调用", Icons.Rounded.Warning),
    Settings("设置", Icons.Rounded.Settings)
}

@Composable
fun Y30App() {
    var selected by rememberSaveable { mutableIntStateOf(0) }
    // 通话中：整屏覆盖，隐藏底部导航（通话是"占用麦克风+全屏"的状态，不该和 tab 抢注意力）
    var inCall by rememberSaveable { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme

    if (inCall) {
        PhoneScreen(onHangup = { inCall = false })
        return
    }

    Scaffold(
        containerColor = scheme.surface,
        bottomBar = {
            NavigationBar(containerColor = scheme.surfaceContainer) {
                ScreenTab.entries.forEachIndexed { index, tab ->
                    NavigationBarItem(
                        selected = selected == index,
                        onClick = { selected = index },
                        icon = { Icon(tab.icon, contentDescription = tab.label) },
                        label = {
                            Text(tab.label, style = MaterialTheme.typography.labelMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        },
                        colors = NavigationBarItemDefaults.colors(
                            indicatorColor = scheme.secondaryContainer,
                            selectedIconColor = scheme.onSecondaryContainer,
                            selectedTextColor = scheme.onSurface,
                            unselectedIconColor = scheme.onSurfaceVariant,
                            unselectedTextColor = scheme.onSurfaceVariant
                        )
                    )
                }
            }
        }
    ) { contentPadding ->
        AnimatedContent(
            targetState = selected,
            modifier = Modifier.fillMaxSize().padding(contentPadding).imePadding(),
            transitionSpec = {
                // 新屏在右(index 更大)则从右侧滑入；在左则从左侧滑入。反向退出。
                val direction = if (targetState > initialState) 1 else -1
                val slide = spring<IntOffset>(
                    stiffness = Spring.StiffnessMediumLow,
                    dampingRatio = Spring.DampingRatioLowBouncy // 轻微回弹
                )
                (slideInHorizontally(animationSpec = slide, initialOffsetX = { it * direction }) + fadeIn()) togetherWith
                        (slideOutHorizontally(animationSpec = slide, targetOffsetX = { -it * direction }) + fadeOut())
            },
            label = "mainTabTransition"
        ) { index ->
            when (ScreenTab.entries[index]) {
                ScreenTab.Chat -> ChatScreen(onCall = { inCall = true })
                ScreenTab.Diary -> DiaryScreen()
                ScreenTab.Calls -> CallLogScreen()
                ScreenTab.Settings -> SettingsScreen()
            }
        }
    }
}