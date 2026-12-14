package com.hxy.codeforge.ui.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * 防止 Composer 把局部函数引用（如 `::doSend`）传给子组件导致切会话/切工作区后永久卡死旧 input 闭包。
 *
 * Kotlin 局部函数引用编译为 `FunctionReferenceImpl`，其 `equals()` 忽略捕获的 `MutableState` 委托；
 * 切换 `sessionId` 重建 `rememberSaveable(sessionId)` 后，Compose 参数比对与 `rememberUpdatedState`
 * 会误判回调未变化，导致发送按钮永远读到首个会话的空输入。
 */
class ComposerSendClosureTest {

    private fun stripComments(src: String): String =
        src.lines()
            .filterNot { it.trimStart().startsWith("//") || it.trimStart().startsWith("*") }
            .joinToString("\n")

    @Test
    fun composerDoesNotPassLocalFunctionReferences() {
        val file = File("src/main/java/com/hxy/codeforge/ui/chat/Composer.kt")
        assertTrue("找不到 Composer.kt：${file.absolutePath}", file.isFile)
        val code = stripComments(file.readText())
        for (ref in listOf("::doSend", "::toggleVoice", "::takePhoto")) {
            assertFalse("Composer 不得传递局部函数引用 $ref，请改用普通 lambda", code.contains(ref))
        }
        assertTrue("MainButton 应使用引用相等策略持有最新回调", code.contains("referentialEqualityPolicy()"))
    }

    @Test
    fun proguardKeepsJsBridgeAndWebSocketListenerClass() {
        val file = File("proguard-rules.pro")
        assertTrue("找不到 proguard-rules.pro：${file.absolutePath}", file.isFile)
        val text = file.readText()
        assertTrue(text.contains("@android.webkit.JavascriptInterface"))
        assertTrue(text.contains("PageBridge\$AndroidBridge"))
        assertTrue(text.contains("class okhttp3.WebSocketListener"))
        assertFalse(text.contains("interface okhttp3.WebSocketListener"))
    }
}
