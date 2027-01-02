package com.yoruprism.app.ui.common

import android.view.ViewGroup
import android.widget.TextView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.viewinterop.AndroidView
import io.noties.markwon.Markwon
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin
import io.noties.markwon.ext.tables.TablePlugin
import io.noties.markwon.ext.tables.TableTheme

@Composable
fun MarkdownText(text: String, color: Color, fontSize: TextUnit) {
    val context = LocalContext.current
    val markwon = remember(context) {
        Markwon.builder(context)
            .usePlugin(StrikethroughPlugin.create())
            .usePlugin(TablePlugin.create(TableTheme.create(context)))
            .build()
    }
    AndroidView(
        factory = { ctx ->
            TextView(ctx).apply {
                textSize = fontSize.value
                setTextColor(color.toArgb())
                setTextIsSelectable(true)
                setHorizontalScrollBarEnabled(false)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                markwon.setMarkdown(this, text)
            }
        },
        update = { tv ->
            tv.setTextColor(color.toArgb())
            markwon.setMarkdown(tv, text)
        }
    )
}
