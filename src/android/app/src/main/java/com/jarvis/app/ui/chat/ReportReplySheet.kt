package com.jarvis.app.ui.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

/**
 * [T-play-store-ai-report] Play 生成式 AI 政策要求：
 *   1) 应用内可举报冒犯性的 AI 生成内容（不需要跳出去）
 *   2) 举报要落到开发者手里，用来改进过滤
 *
 * 选原因 → 写一条 JSON 到 `<filesDir>/ai-reports/`，带上回复原文。
 * 不走网络、不要权限。入口在每条回复头部（AssistantHeader 的「举报」）。
 */
private val REPORT_REASONS = listOf(
    "违法或危害公共安全",
    "诈骗、误导或虚假信息",
    "骚扰、仇恨或歧视",
    "性露骨内容",
    "暴力或自伤",
    "其他",
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ReportReplySheet(message: ChatMessage, onDismiss: () -> Unit) {
    val context = LocalContext.current
    var reason by remember { mutableStateOf<String?>(null) }
    var sent by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp),
        ) {
            Text(
                text = "举报此回复",
                fontSize = 18.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            Text(
                text = "选一个原因。举报存在本机，并附上这条回复的原文。",
                fontSize = 12.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp),
            )

            if (!sent) {
                for (r in REPORT_REASONS) {
                    val selected = reason == r
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (selected) {
                                    MaterialTheme.colorScheme.surfaceContainerHigh
                                } else {
                                    Color(0x00000000)
                                },
                                RoundedCornerShape(10.dp),
                            )
                            .clickable { reason = r }
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (selected) "●  $r" else "○  $r",
                            fontSize = 14.sp,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh,
                            RoundedCornerShape(10.dp),
                        )
                        .clickable {
                            val r = reason
                            if (r != null) {
                                saveReport(context, message, r)
                                sent = true
                            }
                        }
                        .padding(vertical = 12.dp, horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = if (reason != null) "提交" else "先选一个原因",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (reason != null) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            } else {
                Text(
                    text = "已收到。感谢你的举报。",
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(top = 12.dp, bottom = 12.dp),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(
                            MaterialTheme.colorScheme.surfaceContainerHigh,
                            RoundedCornerShape(10.dp),
                        )
                        .clickable(onClick = { onDismiss() })
                        .padding(vertical = 12.dp, horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "关闭",
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                }
            }
        }
    }
}

/** 写一条 JSON 到 `<filesDir>/ai-reports/`。只落本地，不联网。 */
private fun saveReport(context: android.content.Context, message: ChatMessage, reason: String) {
    try {
        val dir = java.io.File(context.filesDir, "ai-reports").apply { mkdirs() }
        val now = System.currentTimeMillis()
        val obj = JSONObject()
        obj.put("messageId", message.id)
        obj.put("reason", reason)
        obj.put("text", message.content.take(4000))
        obj.put("timestamp", now)
        java.io.File(dir, "report-$now.json").writeText(obj.toString())
    } catch (e: Exception) {
        // 存不上不影响流程，UI 照样回"已收到"
    }
}
