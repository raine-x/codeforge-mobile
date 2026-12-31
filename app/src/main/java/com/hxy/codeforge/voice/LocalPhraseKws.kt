package com.hxy.codeforge.voice

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Base64
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 极小的本地语音短语匹配（模板 KWS）：**无预训练权重、无第三方依赖**，只有纯 Kotlin 的
 * 16 维 log-mel 特征 + DTW 模板比对。模板来自用户自己说过的短语（云端转写确认后顺手学一条），
 * 所以「同一个人的同一句话」相似度天然够高，不需要训练声学模型。
 *
 * 使用方式：用户点麦克风录音 → 录完先本地比对已学模板 → 命中直接回传短语文本（零上传、离线可用）；
 * 未命中才走原有云端转写。不常驻监听、不后台录⾳，耗电与普通语音输入一致。
 */

private const val KWS_FRAME_LEN = 400 // 25ms @ 16kHz
private const val KWS_HOP = 160 // 10ms @ 16kHz
private const val KWS_FFT = 512
internal const val KWS_MEL_BANDS = 16
private const val KWS_QUANT = 32f
private const val KWS_SAMPLE_RATE = 16000

/** 匹配阈值（DTW 归一化平均余弦距离，越小越严格）：保守取值，宁可回落云端也不误触发。 */
internal const val KWS_MATCH_THRESHOLD = 0.32f

/** 与次优候选的最小间隔：太接近说明区分度不够，放弃本地命中交回云端。 */
internal const val KWS_MATCH_MARGIN = 0.05f

/** 只学「存得下、也值得学」的短语长度范围（样本数）。 */
private const val KWS_MIN_SAMPLES = KWS_SAMPLE_RATE * 3 / 10 // 0.3s
private const val KWS_MAX_SAMPLES = KWS_SAMPLE_RATE * 4 // 4s
private const val KWS_MAX_TEMPLATES = 30

/** 原地 radix-2 FFT（[re] / [im] 长度必须是 2 的幂）。 */
private fun kwsFft(re: FloatArray, im: FloatArray) {
    val n = re.size
    var j = 0
    for (i in 1 until n) {
        var bit = n shr 1
        while (j and bit != 0) {
            j = j xor bit
            bit = bit shr 1
        }
        j = j xor bit
        if (i < j) {
            val tr = re[i]; re[i] = re[j]; re[j] = tr
            val ti = im[i]; im[i] = im[j]; im[j] = ti
        }
    }
    var len = 2
    while (len <= n) {
        val ang = -2.0 * Math.PI / len
        val wr = cos(ang).toFloat()
        val wi = kotlin.math.sin(ang).toFloat()
        var i = 0
        while (i < n) {
            var curR = 1f
            var curI = 0f
            val half = len / 2
            for (k in 0 until half) {
                val ur = re[i + k]
                val ui = im[i + k]
                val vr = re[i + k + half] * curR - im[i + k + half] * curI
                val vi = re[i + k + half] * curI + im[i + k + half] * curR
                re[i + k] = ur + vr
                im[i + k] = ui + vi
                re[i + k + half] = ur - vr
                im[i + k + half] = ui - vi
                val nR = curR * wr - curI * wi
                curI = curR * wi + curI * wr
                curR = nR
            }
            i += len
        }
        len = len shl 1
    }
}

/** 16 个三角 mel 滤组（80Hz~7600Hz）覆盖 FFT 正频率半轴。 */
private fun kwsMelBanks(): Array<FloatArray> {
    val half = KWS_FFT / 2 + 1
    val banks = Array(KWS_MEL_BANDS) { FloatArray(half) }
    fun hzToMel(f: Float) = 2595f * kotlin.math.log10(1f + f / 700f)
    fun melToHz(m: Float) = 700f * (10f.pow(m / 2595f) - 1f)
    val melLo = hzToMel(80f)
    val melHi = hzToMel(7600f)
    val pts = FloatArray(KWS_MEL_BANDS + 2) { melToHz(melLo + (melHi - melLo) * it / (KWS_MEL_BANDS + 1)) }
    for (b in 0 until KWS_MEL_BANDS) {
        val start = pts[b] * KWS_FFT / KWS_SAMPLE_RATE
        val center = pts[b + 1] * KWS_FFT / KWS_SAMPLE_RATE
        val end = pts[b + 2] * KWS_FFT / KWS_SAMPLE_RATE
        val bank = banks[b]
        for (k in 0 until half) {
            val w = when {
                k < start || k > end -> 0f
                k <= center -> if (center > start) (k - start) / (center - start) else 0f
                else -> if (end > center) (end - k) / (end - center) else 0f
            }
            bank[k] = w
        }
    }
    return banks
}

/**
 * 提取 16 维 log-mel 帧序列并做语句级均值方差归一化（CMVN，纯函数，可 JVM 单测）。
 * 语音过短（< 4 帧）返回 null。
 */
internal fun kwsExtractFeatures(pcm: ShortArray): Array<FloatArray>? {
    if (pcm.size < KWS_FRAME_LEN) return null
    val frameCount = 1 + (pcm.size - KWS_FRAME_LEN) / KWS_HOP
    if (frameCount < 4) return null
    val window = FloatArray(KWS_FRAME_LEN) { (0.5 - 0.5 * cos(2.0 * Math.PI * it / (KWS_FRAME_LEN - 1))).toFloat() }
    val banks = kwsMelBanks()
    val half = KWS_FFT / 2 + 1
    val re = FloatArray(KWS_FFT)
    val im = FloatArray(KWS_FFT)
    val power = FloatArray(half)
    val feats = Array(frameCount) { FloatArray(KWS_MEL_BANDS) }
    for (f in 0 until frameCount) {
        val start = f * KWS_HOP
        java.util.Arrays.fill(re, 0f)
        java.util.Arrays.fill(im, 0f)
        for (i in 0 until KWS_FRAME_LEN) re[i] = pcm[start + i] / 32768f * window[i]
        kwsFft(re, im)
        for (k in 0 until half) power[k] = re[k] * re[k] + im[k] * im[k]
        for (b in 0 until KWS_MEL_BANDS) {
            var e = 0f
            val bank = banks[b]
            for (k in 0 until half) e += power[k] * bank[k]
            feats[f][b] = ln(1e-6f + e)
        }
    }
    for (b in 0 until KWS_MEL_BANDS) {
        var sum = 0f
        for (f in 0 until frameCount) sum += feats[f][b]
        val mean = sum / frameCount
        var sq = 0f
        for (f in 0 until frameCount) {
            val d = feats[f][b] - mean
            sq += d * d
        }
        val std = sqrt(sq / frameCount).coerceAtLeast(1e-3f)
        for (f in 0 until frameCount) feats[f][b] = (feats[f][b] - mean) / std
    }
    return feats
}

private fun kwsCosDistance(x: FloatArray, y: FloatArray): Float {
    var dot = 0f
    var nx = 0f
    var ny = 0f
    for (k in x.indices) {
        dot += x[k] * y[k]
        nx += x[k] * x[k]
        ny += y[k] * y[k]
    }
    val denom = sqrt(nx * ny)
    return if (denom <= 1e-6f) 1f else (1f - dot / denom).coerceIn(0f, 2f)
}

/**
 * DTW 归一化平均帧距离（纯函数）：两条特征序列对齐后每步的平均余弦距离，
 * 与语句长短无关；带长度比例 ±35% 的 Sakoe-Chiba 带宽限制防病态对齐。
 */
internal fun kwsDtwDistance(a: Array<FloatArray>, b: Array<FloatArray>): Float {
    val n = a.size
    val m = b.size
    if (n == 0 || m == 0) return Float.MAX_VALUE
    val band = max(6f, m * 0.35f)
    var prev = FloatArray(m + 1) { Float.POSITIVE_INFINITY }
    var cur = FloatArray(m + 1) { Float.POSITIVE_INFINITY }
    prev[0] = 0f
    for (i in 1..n) {
        java.util.Arrays.fill(cur, Float.POSITIVE_INFINITY)
        val center = i.toFloat() / n * m
        val lo = max(1, (center - band).toInt())
        val hi = min(m, (center + band).toInt())
        for (j in lo..hi) {
            val cost = kwsCosDistance(a[i - 1], b[j - 1])
            cur[j] = cost + minOf(prev[j], cur[j - 1], prev[j - 1])
        }
        val t = prev
        prev = cur
        cur = t
    }
    val total = prev[m]
    if (!total.isFinite()) return Float.MAX_VALUE
    return total / (n + m)
}

/** 量化成 int8 再 Base64（每帧 16 字节，1 秒语音约 1.5KB）。 */
internal fun kwsEncode(feats: Array<FloatArray>): String {
    val frames = feats.size
    val dims = if (frames > 0) feats[0].size else KWS_MEL_BANDS
    val bytes = ByteArray(frames * dims)
    var i = 0
    for (f in feats) for (v in f) {
        bytes[i++] = (v * KWS_QUANT).toInt().coerceIn(-127, 127).toByte()
    }
    return Base64.getEncoder().encodeToString(bytes)
}

internal fun kwsDecode(b64: String, frames: Int, dims: Int = KWS_MEL_BANDS): Array<FloatArray>? {
    val bytes = runCatching { Base64.getDecoder().decode(b64) }.getOrNull() ?: return null
    if (dims <= 0 || frames <= 0 || bytes.size != frames * dims) return null
    var i = 0
    return Array(frames) { FloatArray(dims) { bytes[i++].toFloat() / KWS_QUANT } }
}

/**
 * 在已学模板里找最相近的短语（纯函数）。命中要求「足够近 + 与次优有明显间隔」；
 * 不满足返回 null，由调用方回落云端转写。
 */
internal fun kwsBestMatch(
    templates: List<Pair<String, Array<FloatArray>>>,
    feats: Array<FloatArray>,
    threshold: Float = KWS_MATCH_THRESHOLD,
    margin: Float = KWS_MATCH_MARGIN,
): String? {
    var bestPhrase: String? = null
    var best = Float.MAX_VALUE
    var second = Float.MAX_VALUE
    for ((phrase, tpl) in templates) {
        val d = kwsDtwDistance(feats, tpl)
        if (d < best) {
            second = best
            best = d
            bestPhrase = phrase
        } else if (d < second) {
            second = d
        }
    }
    if (bestPhrase == null || best > threshold) return null
    if (second.isFinite() && second - best < margin) return null
    return bestPhrase
}

/**
 * 本地语音短语库：模板存 `phone_control/voice_phrases.json`，每个模板就是一条用户自己说过的短语。
 * 不常驻监听；只有用户点语音、录完一段之后才会调用 [match] / [maybeLearn]。
 */
object LocalPhraseKws {

    private val lock = Any()
    private var file: File? = null
    private val templates = mutableListOf<Template>()

    private class Template(val phrase: String, val frames: Int, val feats: Array<FloatArray>)

    /**
     * 云端转写成功后是否值得学成模板（由手机操控层注入：只有能解析成确定性指令的短句才学，
     * 长句/多步任务不学，避免把整句存成模板）。
     */
    @Volatile
    var learnGate: ((String) -> Boolean)? = null

    /** [dir] 为 `phone_control` 目录（与技能库、经验模板同目录）。 */
    fun init(dir: File) {
        synchronized(lock) {
            runCatching { dir.mkdirs() }
            file = File(dir, "voice_phrases.json")
            loadLocked()
        }
    }

    fun phrases(): List<String> = synchronized(lock) { templates.map { it.phrase } }

    /** 用已学模板做本地匹配：命中返回短语文本（零上传、离线可用），否则 null 回落云端。 */
    internal fun match(pcm: ShortArray): String? {
        val feats = kwsExtractFeatures(pcm) ?: return null
        synchronized(lock) {
            if (templates.isEmpty()) return null
            return kwsBestMatch(templates.map { it.phrase to it.feats }, feats)
        }
    }

    /** 云端转写成功后调用：通过门禁且时长合适则把本次音频学成模板（同短语覆盖旧模板）。 */
    fun maybeLearn(text: String, pcm: ShortArray?): Boolean {
        val phrase = text.trim()
        if (phrase.isEmpty() || pcm == null) return false
        val gate = learnGate ?: return false
        if (!gate(phrase)) return false
        return learn(phrase, pcm)
    }

    fun learn(phrase: String, pcm: ShortArray): Boolean {
        val clean = phrase.trim()
        if (clean.isEmpty()) return false
        if (pcm.size < KWS_MIN_SAMPLES || pcm.size > KWS_MAX_SAMPLES) return false
        val feats = kwsExtractFeatures(pcm) ?: return false
        synchronized(lock) {
            templates.removeAll { it.phrase == clean }
            templates.add(0, Template(clean, feats.size, feats))
            while (templates.size > KWS_MAX_TEMPLATES) templates.removeAt(templates.lastIndex)
            saveLocked()
        }
        return true
    }

    fun delete(phrase: String): Boolean = synchronized(lock) {
        val removed = templates.removeAll { it.phrase == phrase.trim() }
        if (removed) saveLocked()
        removed
    }

    fun clear() = synchronized(lock) {
        templates.clear()
        saveLocked()
    }

    private fun loadLocked() {
        templates.clear()
        val f = file ?: return
        if (!f.isFile) return
        runCatching {
            val arr = JSONObject(f.readText()).optJSONArray("templates") ?: return
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val phrase = o.optString("phrase").trim()
                val frames = o.optInt("frames", 0)
                val dims = o.optInt("dims", KWS_MEL_BANDS)
                val feats = kwsDecode(o.optString("data"), frames, dims) ?: continue
                if (phrase.isNotEmpty()) templates.add(Template(phrase, frames, feats))
            }
        }
    }

    private fun saveLocked() {
        val f = file ?: return
        runCatching {
            val arr = JSONArray()
            templates.forEach { t ->
                arr.put(
                    JSONObject()
                        .put("phrase", t.phrase)
                        .put("frames", t.frames)
                        .put("dims", if (t.feats.isNotEmpty()) t.feats[0].size else KWS_MEL_BANDS)
                        .put("data", kwsEncode(t.feats)),
                )
            }
            f.writeText(JSONObject().put("version", 1).put("templates", arr).toString())
        }
    }
}
