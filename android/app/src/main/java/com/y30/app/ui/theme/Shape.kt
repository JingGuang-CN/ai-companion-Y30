package com.y30.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

// M3 Expressive 默认圆角：按钮胶囊、卡片 20dp、对话框 28dp
val Y30Shapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(50),                 // 胶囊（按钮 / chip）
    medium = RoundedCornerShape(20.dp),             // 卡片
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(28.dp)          // 对话框
)