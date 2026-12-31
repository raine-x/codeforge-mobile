package com.hxy.codeforge.phone

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 手机操控运行中的悬浮转向输入卡（纯 View，不引入 Compose）。
 *
 * 打开即暂停当前任务（避免打字/语音期间屏幕被继续点击），发送后把文本交给
 * [PhoneRuntime.onSteerFromOverlay]（ChatViewModel 的 steer 通道）并恢复任务；
 * 取消只恢复任务不发转向。输入框走系统输入法，因此可以直接用输入法自带的语音输入。
 */
internal class PhoneSteerInput(private val context: Context) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var root: LinearLayout? = null
    private var editText: EditText? = null
    private var hintView: TextView? = null
    private var voiceBtn: Button? = null
    private var pausedByInput = false
    private var listening = false

    private val density = context.resources.displayMetrics.density

    private fun dp(v: Int): Int = (v * density).toInt()

    val isShowing: Boolean get() = root != null

    fun show() {
        if (root != null) return
        // 打开输入前先暂停：否则模型会在用户打字期间继续点击屏幕
        pausedByInput = PhoneTaskController.state.value.status == PhoneTaskStatus.RUNNING
        if (pausedByInput) PhoneTaskController.pause("等待转向指令")

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.argb(242, 30, 29, 27))
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1).coerceAtLeast(1), Color.rgb(217, 119, 87))
            }
        }
        val hintText = TextView(context).apply {
            text = "转向指令（当前已暂停，发送后继续）"
            setTextColor(Color.rgb(245, 224, 206))
            textSize = 12f
        }
        hintView = hintText
        val row = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val edit = EditText(context).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setSingleLine(false)
            maxLines = 3
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            imeOptions = EditorInfo.IME_ACTION_SEND
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEND) {
                    submit()
                    true
                } else {
                    false
                }
            }
        }
        val voice = makeButton("语音", Color.rgb(74, 70, 64))
        voiceBtn = voice
        val cancelBtn = makeButton("取消", Color.rgb(74, 70, 64))
        val sendBtn = makeButton("发送", Color.rgb(217, 119, 87))
        row.addView(
            edit,
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(8)
            },
        )
        row.addView(
            voice,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) },
        )
        row.addView(
            cancelBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginEnd = dp(6) },
        )
        row.addView(
            sendBtn,
            LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ),
        )
        container.addView(hintText)
        container.addView(row)

        voice.setOnClickListener { toggleVoice() }
        sendBtn.setOnClickListener { submit() }
        cancelBtn.setOnClickListener { dismiss(restorePause = true) }

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        val added = runCatching { windowManager?.addView(container, lp) }.isSuccess
        if (!added) {
            if (pausedByInput) {
                pausedByInput = false
                PhoneTaskController.resume()
            }
            return
        }
        root = container
        editText = edit
        edit.requestFocus()
        container.post {
            val imm = context.getSystemService(InputMethodManager::class.java)
            imm?.showSoftInput(edit, InputMethodManager.SHOW_IMPLICIT)
        }
    }

    private fun makeButton(label: String, bg: Int): Button = Button(context).apply {
        text = label
        textSize = 13f
        setTextColor(Color.WHITE)
        isAllCaps = false
        minWidth = 0
        minimumWidth = 0
        minHeight = 0
        minimumHeight = 0
        setPadding(dp(10), dp(6), dp(10), dp(6))
        background = GradientDrawable().apply {
            setColor(bg)
            cornerRadius = dp(18).toFloat()
        }
    }

    private fun toggleVoice() {
        if (listening) {
            PhoneRuntime.stopCloudVoice?.invoke()
            setVoiceState(false, "已停止录音，正在转写…")
            return
        }
        val start = PhoneRuntime.startCloudVoice
        if (start == null) {
            setVoiceState(false, "当前无法使用语音输入")
            return
        }
        setVoiceState(true, "正在听… 说完后点「停止」自动转写")
        start(
            { text ->
                if (root != null) {
                    setVoiceState(false, "已转写，可编辑后发送")
                    if (text.isNotBlank()) {
                        val cur = editText?.text?.toString().orEmpty()
                        editText?.setText(cur + text)
                        editText?.setSelection(editText?.text?.length ?: 0)
                    }
                }
            },
            { msg -> if (root != null) setVoiceState(false, msg) },
        )
    }

    private fun setVoiceState(active: Boolean, hint: String) {
        listening = active
        voiceBtn?.text = if (active) "停止" else "语音"
        hintView?.text = hint
    }

    private fun submit() {
        val text = editText?.text?.toString()?.trim().orEmpty()
        if (text.isEmpty()) return
        if (listening) {
            listening = false
            PhoneRuntime.cancelCloudVoice?.invoke()
        }
        // 记住「本次暂停是打开输入卡造成的」：dismiss(false) 会清掉标志，尾部必须按这个快照恢复，
        // 否则普通转向发出后任务会永远停在 PAUSED，下一个工具调用被 awaitRunnableOrReason 卡到超时。
        val shouldResume = pausedByInput
        // 先收起输入卡但不恢复任务：等 steer 发出后本函数尾部统一 resume，避免并发工具调用抢跑
        dismiss(restorePause = false)
        val handler = PhoneRuntime.onSteerFromOverlay
        if (handler != null) {
            handler(text)
        } else {
            PhoneObservationService.active?.showOverlayBadge("无法发送转向指令", isError = true)
        }
        if (shouldResume) {
            pausedByInput = false
            // 只有仍处于暂停态才恢复：期间用户点了急停/任务结束时不能把 STOPPED 翻回 RUNNING
            if (PhoneTaskController.state.value.status == PhoneTaskStatus.PAUSED) {
                PhoneTaskController.resume()
            }
        }
    }

    /** 收起输入卡；[restorePause] 为 true 时把「打开输入而暂停」的任务恢复到运行态。 */
    fun dismiss(restorePause: Boolean = true) {
        val view = root ?: return
        if (listening) {
            listening = false
            PhoneRuntime.cancelCloudVoice?.invoke()
        }
        root = null
        editText = null
        hintView = null
        voiceBtn = null
        hideIme(view)
        runCatching { windowManager?.removeViewImmediate(view) }
        if (restorePause) {
            if (pausedByInput) {
                pausedByInput = false
                if (PhoneTaskController.state.value.status == PhoneTaskStatus.PAUSED) {
                    PhoneTaskController.resume()
                }
            }
        } else {
            pausedByInput = false
        }
    }

    /** 截图前临时隐藏：可聚焦小窗必须同步置 NOT_TOUCHABLE，避免吞掉底部触摸。 */
    fun setHiddenState(hidden: Boolean) {
        val v = root ?: return
        v.visibility = if (hidden) View.INVISIBLE else View.VISIBLE
        val lp = v.layoutParams as? WindowManager.LayoutParams ?: return
        val newFlags = if (hidden) {
            lp.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            lp.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        }
        if (lp.flags != newFlags) {
            lp.flags = newFlags
            runCatching { windowManager?.updateViewLayout(v, lp) }
        }
    }

    private fun hideIme(view: View) {
        runCatching {
            val imm = context.getSystemService(InputMethodManager::class.java)
            imm?.hideSoftInputFromWindow(view.windowToken, 0)
        }
    }
}
