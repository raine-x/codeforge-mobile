package com.hxy.codeforge.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

/** 极小本地语音短语匹配的纯逻辑单测（特征 / 量化 / DTW / 匹配门限），零设备。 */
class LocalPhraseKwsTest {

    /** 线性扫频信号：频率随时间单调移动，保证 log-mel 特征随时间变化（纯音会被 CMVN 变成全零）。 */
    private fun sweep(f0: Float, rateHzPerSec: Float, seconds: Float): ShortArray {
        val rate = 16000
        val n = (seconds * rate).toInt()
        val out = ShortArray(n)
        var phase = 0.0
        for (i in 0 until n) {
            val t = i.toFloat() / rate
            val f = f0 + rateHzPerSec * t
            phase += 2.0 * PI * f / rate
            val env = 0.55 + 0.35 * sin(PI * t / seconds)
            out[i] = (sin(phase) * env * 0.6 * 32767).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    @Test
    fun `特征提取输出 16 维 log-mel 帧序列`() {
        val feats = kwsExtractFeatures(sweep(300f, 400f, 0.5f))
        assertNotNull(feats)
        feats!!
        assertEquals(KWS_MEL_BANDS, feats[0].size)
        // 0.5s @16k：1 + (8000-400)/160 = 48 帧
        assertEquals(48, feats.size)
        // 过短音频返回 null
        assertNull(kwsExtractFeatures(ShortArray(100)))
    }

    @Test
    fun `特征量化编码可近似往返`() {
        val feats = kwsExtractFeatures(sweep(300f, 400f, 0.6f))!!
        val b64 = kwsEncode(feats)
        val back = kwsDecode(b64, feats.size, KWS_MEL_BANDS)!!
        assertEquals(feats.size, back.size)
        for (f in feats.indices) for (d in 0 until KWS_MEL_BANDS) {
            assertTrue(abs(feats[f][d] - back[f][d]) <= 1f / 32f + 1e-3f)
        }
        assertNull(kwsDecode(b64, feats.size + 1, KWS_MEL_BANDS))
        assertNull(kwsDecode("!!!not-base64!!!", 3, KWS_MEL_BANDS))
    }

    @Test
    fun `DTW 相同序列距离为零 同轨迹截短可对齐 异频段距离大`() {
        val a = kwsExtractFeatures(sweep(300f, 400f, 0.6f))!!
        assertEquals(0f, kwsDtwDistance(a, a), 1e-4f)

        // 同一扫频轨迹的截短录音（语速/时长不同）也能对齐
        val prefix = kwsExtractFeatures(sweep(300f, 400f, 0.45f))!!
        val dPrefix = kwsDtwDistance(a, prefix)
        assertTrue("同一轨迹截短后应足够近：$dPrefix", dPrefix <= KWS_MATCH_THRESHOLD)

        // 完全不同频段的扫频：距离明显大于阈值
        val high = kwsExtractFeatures(sweep(3000f, 600f, 0.6f))!!
        val dHigh = kwsDtwDistance(a, high)
        assertTrue("异频段距离应大于阈值：$dHigh", dHigh > KWS_MATCH_THRESHOLD)
    }

    @Test
    fun `模板匹配命中最相近短语 静音不命中 间隔不足放弃`() {
        val ret = kwsExtractFeatures(sweep(300f, 400f, 0.5f))!!
        val home = kwsExtractFeatures(sweep(3000f, 600f, 0.5f))!!
        val tpl = listOf("返回" to ret, "回桌面" to home)
        assertEquals("返回", kwsBestMatch(tpl, ret))
        assertEquals("回桌面", kwsBestMatch(tpl, home))
        // 静音（全零特征）不命中
        val silence = kwsExtractFeatures(ShortArray(8000))!!
        assertNull(kwsBestMatch(tpl, silence))
        // 两个模板都同样接近查询（间隔不足）→ 放弃本地命中，交回云端
        val tpl2 = listOf<Pair<String, Array<FloatArray>>>("返回" to ret, "返回2" to ret)
        assertNull(kwsBestMatch(tpl2, ret))
    }
}
