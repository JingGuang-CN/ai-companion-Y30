package com.y30.app.ui.settings

import android.widget.Toast
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.y30.app.net.ApiSettings
import com.y30.app.net.Llm

/** 由 SettingsScreen.kt 拆分而来（设置归位）。页面级函数请保持 internal，供路由调用。 */

@Composable
internal fun ApiDetail(onBack: () -> Unit, vm: SettingsViewModel) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val saved by vm.api.collectAsState()
    var base by remember { mutableStateOf(saved.baseUrl) }
    var key by remember { mutableStateOf(saved.apiKey) }
    var model by remember { mutableStateOf(saved.model) }
    var enabled by rememberSaveable { mutableStateOf(saved.enabled) }
    var showKey by rememberSaveable { mutableStateOf(false) }
    // 图片识别模型：与主聊天模型分开的独立一组字段
    var vBase by remember { mutableStateOf(saved.visionBaseUrl) }
    var vKey by remember { mutableStateOf(saved.visionApiKey) }
    var vModel by remember { mutableStateOf(saved.visionModel) }
    var vEnabled by rememberSaveable { mutableStateOf(saved.visionEnabled) }
    // 主模型多模态（图片直通）
    var mEnabled by rememberSaveable { mutableStateOf(saved.multimodalEnabled) }
    var showVKey by rememberSaveable { mutableStateOf(false) }

    val configured = Llm.current().isConfigured

    // 两处按钮都保存「整份配置」，不会互相覆盖掉对方刚填的内容
    fun persist() = vm.saveApi(
        ApiSettings(base, key, model, enabled, vBase, vKey, vModel, vEnabled, mEnabled)
    )

    Column(detailContainer(Modifier)) {
        DetailHeader("API 配置", onBack)
        Spacer(Modifier.height(8.dp))
        Text(
            if (configured) "已接入模型，当前消息可正常对话。" else "未接入模型。「设置」里填好以下信息并保存即可启用。",
            style = MaterialTheme.typography.bodySmall,
            color = if (configured) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error
        )
        Spacer(Modifier.height(12.dp))
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用该接入", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                TextField(
                    value = base,
                    onValueChange = { base = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("接口地址（完整 URL）") },
                    placeholder = { Text("https://api.deepseek.com/v1/chat/completions") },
                    supportingText = { Text("请填到 /chat/completions 为止，应用不会自动补任何路径") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = RoundedCornerShape(20.dp),
                    colors = fieldColors()
                )
                TextField(
                    value = key,
                    onValueChange = { key = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("API Key") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    shape = RoundedCornerShape(20.dp),
                    colors = fieldColors(),
                    trailingIcon = {
                        IconButton(onClick = { showKey = !showKey }) {
                            Icon(
                                if (showKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showKey) "隐藏" else "显示"
                            )
                        }
                    }
                )
                TextField(
                    value = model,
                    onValueChange = { model = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("模型名称") },
                    placeholder = { Text("deepseek-chat") },
                    singleLine = true,
                    shape = RoundedCornerShape(20.dp),
                    colors = fieldColors()
                )
                TextButton(
                    enabled = enabled && base.isNotBlank() && key.isNotBlank() && model.isNotBlank(),
                    onClick = {
                        persist()
                        Toast.makeText(context, "已保存并生效", Toast.LENGTH_SHORT).show()
                    }
                ) { Text("保存并启用") }
            }
        }
        Spacer(Modifier.height(16.dp))

        // —— 图片识别模型（与主模型独立）——
        Text("图片识别模型", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "和上面的聊天模型分开配置：你在聊天里发一张图片时，程序先把图片发给这个模型，取回一段不超过 100 字的简介，" +
                "再以「[用户发来一张图片，画面内容：……]」的形式附在这条消息后面交给聊天模型 —— 于是聊天模型就能“看到”图片，" +
                "并且知道这是程序对画面的描述、不是你自己说的话。这段描述不会显示在聊天界面里，你的气泡仍然只是一张图。\n" +
                "必须填一个「看得见图」的模型（比如通义千问 VL、GPT-4o 这类多模态模型）；" +
                "只填聊天模型的名字是识别不出图片的。不填就代表不启用，图片只保存在本机、不会上传。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // 主模型多模态（图片直通）：开启后图片不再经视觉模型转述，
                // 直接内联进主请求，模型当场看图当场答（详见 ImageWindow / 图片活跃窗口设计）。
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("主模型支持多模态（图片直通）", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "主模型本身看得见图（如 Qwen-VL、GPT-4o、Gemini）时开启：图片直接随消息发给主模型，" +
                                "省去视觉模型转述的往返。图片在上下文里只活跃 3 轮，之后撤出、可由模型调用" +
                                " view_image 按编号调取重看。开启后「图片识别模型」不再参与主聊，两者二选一。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = mEnabled, onCheckedChange = { mEnabled = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用图片识别", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Switch(checked = vEnabled, onCheckedChange = { vEnabled = it })
                }
                TextField(
                    value = vBase,
                    onValueChange = { vBase = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("图片识别接口地址（完整 URL）") },
                    placeholder = { Text("https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions") },
                    supportingText = { Text("和主模型一样，请填到 /chat/completions 为止，应用不会自动补路径") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = RoundedCornerShape(20.dp),
                    colors = fieldColors()
                )
                TextField(
                    value = vKey,
                    onValueChange = { vKey = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("图片识别 API Key") },
                    singleLine = true,
                    visualTransformation = if (showVKey) VisualTransformation.None else PasswordVisualTransformation(),
                    shape = RoundedCornerShape(20.dp),
                    colors = fieldColors(),
                    trailingIcon = {
                        IconButton(onClick = { showVKey = !showVKey }) {
                            Icon(
                                if (showVKey) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                contentDescription = if (showVKey) "隐藏" else "显示"
                            )
                        }
                    }
                )
                TextField(
                    value = vModel,
                    onValueChange = { vModel = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("图片识别模型名称") },
                    placeholder = { Text("qwen-vl-max") },
                    supportingText = { Text("只认「看得见图」的多模态模型名，填聊天模型（如 deepseek-chat）会识别不出") },
                    singleLine = true,
                    shape = RoundedCornerShape(20.dp),
                    colors = fieldColors()
                )
                TextButton(
                    enabled = vEnabled && vBase.isNotBlank() && vKey.isNotBlank() && vModel.isNotBlank(),
                    onClick = {
                        persist()
                        Toast.makeText(context, "图片识别配置已保存", Toast.LENGTH_SHORT).show()
                    }
                ) { Text("保存图片识别配置") }
            }
        }
        Spacer(Modifier.height(16.dp))

        // —— 各用途模型（预留，留空 = 跟随主聊天模型）——
        Text("各用途模型（可选）", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(4.dp))
        Text(
            "轻量任务（心跳判定、主动消息生成、L3 裁决、记忆提炼、语音补选、脚本问答）默认都用上面的主聊天模型。" +
                "这里可以给每个用途单独填一个模型名（例如更便宜的对话模型）；**留空就是跟随主聊天模型**，" +
                "行为和现在完全一致。只填模型名，接口地址和 Key 仍用上面那套主配置。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(8.dp))
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                com.y30.app.net.AuxModelConfig.usages.forEach { u ->
                    androidx.compose.runtime.key(u.key) {
                        var v by remember { mutableStateOf(com.y30.app.net.AuxModelConfig.model(context, u.key)) }
                        TextField(
                            value = v,
                            onValueChange = {
                                v = it
                                com.y30.app.net.AuxModelConfig.setModel(context, u.key, it)
                            },
                            modifier = Modifier.fillMaxWidth(),
                            label = { Text(u.label) },
                            placeholder = { Text("留空 = 跟随主模型（${saved.model.ifBlank { "主模型" }}）") },
                            supportingText = { Text(u.hint) },
                            singleLine = true,
                            shape = RoundedCornerShape(20.dp),
                            colors = fieldColors()
                        )
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
@Composable
internal fun TtsDetail(onBack: () -> Unit, vm: SettingsViewModel) {
    BackHandler { onBack() }
    val enabled by vm.ttsEnabled.collectAsState()
    val rate by vm.ttsRate.collectAsState()
    val pitch by vm.ttsPitch.collectAsState()
    val kukiOn by vm.ttsKukiEnabled.collectAsState()
    val kukiUrl by vm.ttsKukiUrl.collectAsState()
    val kukiConn by vm.kukiConn.collectAsState()
    Column(detailContainer(Modifier)) {
        DetailHeader("TTS 语音", onBack)
        Spacer(Modifier.height(12.dp))
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("启用语音朗读", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { vm.setTtsEnabled(it) })
                }
                Text("语速：${"%.1f".format(rate)}×",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(value = rate, onValueChange = { vm.setTtsRate(it) }, enabled = enabled,
                    valueRange = 0.5f..2.0f)
                Text("音调：${"%.1f".format(pitch)}",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(value = pitch, onValueChange = { vm.setTtsPitch(it) }, enabled = enabled,
                    valueRange = 0.5f..2.0f)
            }
        }
        Spacer(Modifier.height(16.dp))
        // 「单轮语音输出概率」是发送策略而非合成参数，已移到「参数调整 → 发消息行为」。
        // Kuki(Genie 服务端) 可选音源
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Kuki 云端音源（服务端合成）", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                    Switch(checked = kukiOn, onCheckedChange = { vm.setTtsKukiEnabled(it) })
                }
                TextField(
                    value = kukiUrl,
                    onValueChange = { vm.setTtsKukiUrl(it) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("TTS 服务器地址") },
                    placeholder = { Text("局域网 http://192.168.1.13:8000　或公网穿透域名") },
                    singleLine = true,
                    enabled = kukiOn,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    shape = RoundedCornerShape(20.dp),
                    colors = fieldColors()
                )
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Button(onClick = { vm.testKukiConnection() }, enabled = kukiOn && kukiUrl.isNotBlank(),
                        shape = RoundedCornerShape(20.dp)) {
                        Text("测试连接")
                    }
                    Text(kukiConn ?: "点“测试连接”确认服务器可达",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (kukiConn?.startsWith("可 达") == true) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f))
                }
                Text("开启后在服务器可达时优先用 Kuki 音色，连不上自动回退本地语音。需电脑上运行 Genie-TTS 服务（周末局域网直连 / 平时经内网穿透）。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
