package com.hxy.codeforge.ui.browser

import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONObject

/**
 * 注入到内置浏览器的 JS 调试桥，提供布局查询、元素选择与截图回调。
 * [AndroidBridge] 仅暴露受限事件通道（不暴露文件或网络能力），且仅在非 `file://` 场景挂载。
 */
object PageBridge {

    /**
     * 注入脚本。
     *
     * 约束：**不含 `$`**（Kotlin 原始字符串里 `$` 要转义，模板字符串又必须用），
     * 所以 JS 一律用字符串拼接而不是模板字符串。
     */
    const val SCRIPT: String = """
(function () {
  if (window.__cf) return;
  var P = window.__cf = {};
  var api = window.__cfAndroid;

  function post(kind, payload) {
    try { if (api && api.post) api.post(kind, payload); } catch (e) {}
  }
  function mk(tag, css) {
    var d = document.createElement(tag);
    d.style.cssText = css;
    return d;
  }
  function cssPath(el) {
    if (!el || el.nodeType !== 1) return '';
    var parts = [], node = el, guard = 0;
    while (node && node.nodeType === 1 && guard < 8) {
      guard++;
      var seg = node.tagName.toLowerCase();
      if (node.id) { parts.unshift('#' + node.id); break; }
      var parent = node.parentElement;
      if (parent) {
        var same = [], kids = parent.children;
        for (var i = 0; i < kids.length; i++) if (kids[i].tagName === node.tagName) same.push(kids[i]);
        if (same.length > 1) seg += ':nth-of-type(' + (same.indexOf(node) + 1) + ')';
      }
      parts.unshift(seg);
      node = node.parentElement;
    }
    return parts.join(' > ');
  }
  function rectOf(el) {
    var r = el.getBoundingClientRect();
    return { x: r.left, y: r.top, width: r.width, height: r.height, bottom: r.bottom, right: r.right };
  }
  function styleMap(el) {
    var cs = window.getComputedStyle(el);
    var keys = ['display','position','color','background-color','font-size',
                'font-weight','padding','margin','border-radius','opacity','z-index'];
    var out = {};
    for (var i = 0; i < keys.length; i++) {
      var v = cs.getPropertyValue(keys[i]);
      if (v) out[keys[i]] = String(v).trim();
    }
    return out;
  }
  function describe(el) {
    if (!el || el.nodeType !== 1) return null;
    var txt = (el.innerText || el.textContent || '').replace(/\s+/g, ' ').trim();
    return {
      tag: el.tagName ? el.tagName.toLowerCase() : '',
      id: el.id || '',
      cls: (typeof el.className === 'string') ? el.className : '',
      text: txt.slice(0, 200),
      selector: cssPath(el),
      rect: rectOf(el),
      styles: styleMap(el),
      html: el.outerHTML ? el.outerHTML.slice(0, 4000) : '',
      visible: !!(el.offsetWidth || el.offsetHeight || el.getClientRects().length)
    };
  }

  /** 查单个元素的布局信息。selector 为空则返回 null。 */
  P.inspect = function (selector) {
    try {
      var el = selector ? document.querySelector(selector) : null;
      return JSON.stringify(describe(el));
    } catch (e) { return 'null'; }
  };

  /** 列出页面上所有可交互元素（按钮/链接/输入/选择/可点容器）。 */
  P.list = function () {
    try {
      var sel = 'a[href],button,input,textarea,select,summary,[onclick],[role=button],[role=link],[contenteditable=true]';
      var nodes = document.querySelectorAll(sel);
      var out = [];
      for (var i = 0; i < nodes.length && i < 200; i++) {
        var d = describe(nodes[i]);
        if (d && d.visible) out.push(d);
      }
      return JSON.stringify(out);
    } catch (e) { return '[]'; }
  };

  /** 点某个选择器（等价的 element.click()）。 */
  P.click = function (selector) {
    try {
      var el = document.querySelector(selector);
      if (!el) return 'false';
      el.click();
      return 'true';
    } catch (e) { return 'false'; }
  };

  /** 任意 JS 求值（调试用）。 */
  P.evaluate = function (js) {
    try { return String((0, eval)(js)); } catch (e) { return 'ERROR: ' + e; }
  };

  /** 内容高度（宿主用来给内嵌块定高）。 */
  P.contentHeight = function () {
    try {
      var d = document.documentElement, b = document.body;
      return Math.max(d ? d.scrollHeight : 0, b ? b.scrollHeight : 0);
    } catch (e) { return 0; }
  };

  /** 视口尺寸（CSS px）。 */
  P.viewport = function () {
    try { return JSON.stringify({ w: window.innerWidth, h: window.innerHeight }); }
    catch (e) { return '{}'; }
  };

  /** 页面标题。 */
  P.title = function () {
    try { return document.title || ''; } catch (e) { return ''; }
  };

  /** 向当前对话直接发送一条消息（带 500ms 防连点保护）。 */
  var lastSendAt = 0;
  P.send = function (text) {
    var s = String(text == null ? '' : text).trim();
    if (!s) return false;
    var now = Date.now();
    if (now - lastSendAt < 500) return false;
    lastSendAt = now;
    post('send', s);
    return true;
  };

  /** 把文本回填到对话输入框，让用户确认或补充后再发。 */
  P.prefill = function (text) {
    var s = String(text == null ? '' : text).trim();
    if (!s) return false;
    post('prefill', s);
    return true;
  };

  /** 弹出宿主轻提示。 */
  P.toast = function (text) {
    var s = String(text == null ? '' : text).trim();
    if (!s) return false;
    post('toast', s);
    return true;
  };

  /** 声明式交互委托：SVG 节点或 HTML 元素带 data-cf-send / data-cf-prefill 时点击即回传。 */
  document.addEventListener('click', function (ev) {
    if (ev && ev.isTrusted === false) return;
    var t = ev && ev.target;
    while (t && t.nodeType !== 1) t = t.parentNode;
    if (!t) return;
    var el = null;
    if (t.closest) {
      el = t.closest('[data-cf-send],[data-cf-prefill]');
    } else {
      var cur = t;
      while (cur && cur.nodeType === 1) {
        if (cur.hasAttribute && (cur.hasAttribute('data-cf-send') || cur.hasAttribute('data-cf-prefill'))) {
          el = cur;
          break;
        }
        cur = cur.parentNode;
      }
    }
    if (!el) return;
    if (ev.preventDefault) ev.preventDefault();
    if (ev.stopPropagation) ev.stopPropagation();
    var sendText = el.getAttribute('data-cf-send');
    if (sendText && sendText.trim()) {
      P.send(sendText);
      return;
    }
    var prefillText = el.getAttribute('data-cf-prefill');
    if (prefillText && prefillText.trim()) {
      P.prefill(prefillText);
    }
  }, false);

  /** 当前 URL（含 hash 变化）。 */
  P.url = function () {
    try { return String(location.href); } catch (e) { return ''; }
  };

  /**
   * 观察内容高度并回报（kind = "size"）。
   *
   * 内嵌 HTML 块要用它给 WebView 定高 —— 题目页有 3 道题就 3 道题高，
   * 有 30 道就 30 道高，不能一刀切。
   */
  P.observeSize = function () {
    try {
      if (P._ro) return;
      var last = -1;
      var dirty = true;
      var timer = null;
      var hasMO = !!window.MutationObserver;
      var lastW = window.innerWidth || 0;
      var flush = function () {
        timer = null;
        if (!dirty && hasMO) return;
        dirty = false;
        var h = P.contentHeight();
        if (h > 0 && h !== last) { last = h; post('size', String(h)); }
      };
      var schedule = function () {
        if (timer) return;
        timer = setTimeout(flush, 60);
      };
      var mark = function () { dirty = true; schedule(); };
      if (hasMO) {
        try {
          new MutationObserver(mark).observe(document.documentElement, {
            childList: true, subtree: true, attributes: true, characterData: true
          });
        } catch (e) {}
      }
      // 资源（图片 / iframe 等）加载完成未必伴随 DOM 变更，用捕获阶段的 load 事件补脏标记
      document.addEventListener('load', mark, true);
      if (window.ResizeObserver) {
        P._ro = new ResizeObserver(function () {
          // 宿主按回报高度改 WebView 视口也会触发这里：只有 DOM 真变了才回报，
          // 否则含 100vh 的页面会陷入「越来越高」的反馈环
          if (dirty || !hasMO) schedule();
        });
        P._ro.observe(document.documentElement);
        if (document.body) P._ro.observe(document.body);
      }
      // resize 只在宽度变化时算脏（横竖屏 / 分屏）；纯高度变化是宿主应用回报值造成的，必须忽略
      window.addEventListener('resize', function () {
        var w = window.innerWidth || 0;
        if (w !== lastW) { lastW = w; mark(); }
      });
      window.addEventListener('load', mark);
      setTimeout(mark, 60);
      setTimeout(mark, 300);
    } catch (e) {}
  };
  var pick = null;

  function stopPick() {
    if (!pick) return;
    var p = pick;
    pick = null;
    try {
      if (p.hi && p.hi.remove) p.hi.remove();
      if (p.tip && p.tip.remove) p.tip.remove();
      if (p.bub && p.bub.remove) p.bub.remove();
      if (p.cleanup) p.cleanup();
    } catch (e) {}
    post('pick', '0');
  }

  /** 点击特效：原地画一圈扩散的环。 */
  function clickFx(x, y) {
    try {
      var ring = mk('div',
        'position:fixed;left:' + (x - 6) + 'px;top:' + (y - 6) + 'px;width:12px;height:12px;' +
        'margin:-6px 0 0 -6px;border:2px solid #8a5a3b;border-radius:50%;z-index:2147483645;' +
        'pointer-events:none;transition:transform .32s ease-out,opacity .32s ease-out;');
      document.body.appendChild(ring);
      requestAnimationFrame(function () {
        ring.style.transform = 'scale(6)';
        ring.style.opacity = '0';
      });
      setTimeout(function () {
        if (ring.parentNode) ring.parentNode.removeChild(ring);
      }, 360);
    } catch (e) {}
  }

  /** 把气泡摆到元素旁边，并保证不出视口。 */
  function placeBubble(r) {
    var b = pick.bub;
    b.style.display = 'block';
    var w = b.offsetWidth, h = b.offsetHeight;
    // rectOf 返回矩形字段名为 x/y，须与 describe 一致
    var left = r.x, top = r.y + r.height + 8;
    if (top + h > window.innerHeight - 8) top = Math.max(8, r.y - h - 8);
    if (left + w > window.innerWidth - 8) left = Math.max(8, window.innerWidth - w - 8);
    b.style.left = left + 'px';
    b.style.top = top + 'px';
  }

  function showBubble(info) {
    var b = pick.bub;
    b.innerHTML = '';
    var head = mk('div',
      'font:600 11px/1.4 -apple-system,sans-serif;color:#8a5a3b;margin-bottom:5px;');
    head.textContent = info.tag.toUpperCase() + (info.id ? ('#' + info.id) : '');
    var body = mk('div',
      'font:12px/1.5 -apple-system,sans-serif;color:#6f6a62;max-width:190px;' +
      'overflow:hidden;text-overflow:ellipsis;white-space:nowrap;margin-bottom:7px;');
    body.textContent = info.text || info.selector || '';

    // 备注输入框：用户可以一边看着元素一边说要怎么改，
    // 不用退出浏览器回去打字（文字会随元素一起回传）。
    var note = mk('input', 'all:unset;box-sizing:border-box;width:196px;' +
      'background:#f4f0e8;border:1px solid #e3ddd2;border-radius:7px;' +
      'padding:6px 8px;margin-bottom:7px;font:12px/1.4 -apple-system,sans-serif;' +
      'color:#2b2926;outline:none;');
    note.type = 'text';
    note.placeholder = '补充说明（可留空）';
    note.setAttribute('autocomplete', 'off');

    var row = mk('div', 'display:flex;gap:6px;');
    var add = mk('button',
      'all:unset;cursor:pointer;background:#8a5a3b;color:#fff;border-radius:7px;' +
      'padding:5px 11px;font:600 12px/1.4 -apple-system,sans-serif;');
    add.textContent = '添加到对话';
    add.onclick = function (ev) {
      ev.preventDefault();
      ev.stopPropagation();
      // 备注随元素一起回传：壳侧把两者一起放进输入框
      info.note = note.value || '';
      post('element', JSON.stringify(info));
      add.textContent = '已添加 ✓';
      add.style.background = '#3f6f4f';
      setTimeout(function () { stopPick(); }, 420);
    };
    var cancel = mk('button',
      'all:unset;cursor:pointer;background:#e3ddd2;color:#2b2926;border-radius:7px;' +
      'padding:5px 10px;font:600 12px/1.4 -apple-system,sans-serif;');
    cancel.textContent = '取消';
    cancel.onclick = function (ev) { ev.preventDefault(); ev.stopPropagation(); stopPick(); };
    row.appendChild(add); row.appendChild(cancel);
    b.appendChild(head); b.appendChild(body); b.appendChild(note); b.appendChild(row);
    placeBubble(info.rect);
    // 点输入框不能被当成「挑元素」——气泡本身不在选择拦截范围内
    try { note.focus({ preventScroll: true }); } catch (e) { try { note.focus(); } catch (e2) {} }
  }

  /**
   * 开/关元素选择模式。
   *
   * 不再用全屏遮罩：遮罩会把页面滚动与点击全部挡住（页面「固定死」），而且和页面内按钮抢事件。
   * 改为在 document 上挂捕获阶段监听：轻点（未滑动的触摸）或鼠标点击才选元素并拦掉这一次点击，
   * 滑动照常滚动页面，选完一个还能继续滑到别处再选。
   * 每次开启先清掉上一次遗留的监听与气泡，避免第二次开启时状态残留、点元素没反应。
   */
  P.startPick = function () {
    if (pick) stopPick();
    var hi = mk('div',
      'position:fixed;z-index:2147483641;pointer-events:none;display:none;' +
      'border:2px solid #8a5a3b;background:rgba(138,90,59,.16);border-radius:6px;' +
      'box-sizing:border-box;');
    var tip = mk('div',
      'position:fixed;z-index:2147483641;pointer-events:none;display:none;' +
      'background:#2b2926;color:#f7f5f0;border-radius:5px;padding:2px 7px;' +
      'font:11px/1.5 -apple-system,sans-serif;white-space:nowrap;');
    var bub = mk('div',
      'position:fixed;z-index:2147483647;display:none;background:#fffdf8;' +
      'border:1px solid #e3ddd2;border-radius:11px;padding:9px 11px;' +
      'box-shadow:0 8px 26px rgba(0,0,0,.20);box-sizing:border-box;');

    document.body.appendChild(hi);
    document.body.appendChild(tip);
    document.body.appendChild(bub);

    var touch = null;
    var moved = false;
    var suppressClickUntil = 0;

    /** 事件目标是否落在高亮框 / 提示 / 气泡内部（气泡里的按钮和输入框要正常可用）。 */
    function own(node) {
      while (node) {
        if (node === bub || node === hi || node === tip) return true;
        node = node.parentNode;
      }
      return false;
    }

    /**
     * 按坐标找元素 —— 触屏与鼠标共用一条路。
     * 每次都按坐标现场问一次 DOM，不依赖 hover 状态（触屏没有 hover）。
     */
    function pickAt(x, y) {
      var chain = document.elementsFromPoint ? document.elementsFromPoint(x, y) : [];
      for (var i = 0; i < chain.length; i++) {
        var el = chain[i];
        if (el === hi || el === tip || el === bub) continue;
        return el;
      }
      // 兜底：老 WebView 没有 elementsFromPoint
      var el = document.elementFromPoint(x, y);
      if (el && el !== hi && el !== tip && el !== bub) return el;
      return null;
    }

    /** 显示高亮框与尺寸提示。 */
    function highlight(el) {
      if (!el) {
        hi.style.display = 'none';
        tip.style.display = 'none';
        return;
      }
      var r = el.getBoundingClientRect();
      hi.style.display = 'block';
      hi.style.left = r.left + 'px';
      hi.style.top = r.top + 'px';
      hi.style.width = r.width + 'px';
      hi.style.height = r.height + 'px';
      tip.style.display = 'block';
      tip.textContent = el.tagName.toLowerCase() +
        (el.id ? ('#' + el.id) : '') +
        '  ' + Math.round(r.width) + '×' + Math.round(r.height);
      var tw = tip.offsetWidth, th = tip.offsetHeight;
      var tl = r.left, tt = r.top - th - 4;
      if (tt < 4) tt = r.bottom + 4;
      if (tl + tw > window.innerWidth - 4) tl = window.innerWidth - tw - 4;
      tip.style.left = tl + 'px';
      tip.style.top = tt + 'px';
    }

    /** 点选：按坐标现场取元素，不依赖 hover 状态（触屏没有 hover）。 */
    function pickAtPoint(x, y) {
      var el = pickAt(x, y);
      if (!el) return;
      clickFx(x, y);
      var info = describe(el);
      if (info) showBubble(info);
    }

    function onTouchStart(ev) {
      if (own(ev.target)) { touch = null; return; }
      var t = ev.touches && ev.touches[0];
      if (!t) return;
      touch = { x: t.clientX, y: t.clientY, at: Date.now() };
      moved = false;
    }
    function onTouchMove(ev) {
      var t = ev.touches && ev.touches[0];
      if (!t) return;
      if (touch) {
        var dx = t.clientX - touch.x, dy = t.clientY - touch.y;
        if (dx * dx + dy * dy > 100) moved = true;
      }
      if (!own(ev.target)) highlight(pickAt(t.clientX, t.clientY));
    }
    function onTouchEnd(ev) {
      if (own(ev.target)) { touch = null; return; }
      var t = ev.changedTouches && ev.changedTouches[0];
      var isTap = !!(touch && !moved && t && (Date.now() - touch.at) < 700);
      touch = null;
      if (!isTap) return;
      suppressClickUntil = Date.now() + 450;
      try { ev.preventDefault(); ev.stopPropagation(); } catch (e) {}
      pickAtPoint(t.clientX, t.clientY);
    }
    function onClickCapture(ev) {
      if (own(ev.target)) return;
      try { ev.preventDefault(); ev.stopPropagation(); } catch (e) {}
      if (Date.now() < suppressClickUntil) return;
      pickAtPoint(ev.clientX, ev.clientY);
    }
    function onMouseMove(ev) {
      if (!own(ev.target)) highlight(pickAt(ev.clientX, ev.clientY));
    }
    function onScroll() {
      hi.style.display = 'none';
      tip.style.display = 'none';
    }

    document.addEventListener('touchstart', onTouchStart, { passive: true, capture: true });
    document.addEventListener('touchmove', onTouchMove, { passive: true, capture: true });
    document.addEventListener('touchend', onTouchEnd, { passive: false, capture: true });
    document.addEventListener('mousemove', onMouseMove, true);
    document.addEventListener('click', onClickCapture, true);
    window.addEventListener('scroll', onScroll, true);

    pick = {
      hi: hi, tip: tip, bub: bub,
      cleanup: function () {
        document.removeEventListener('touchstart', onTouchStart, true);
        document.removeEventListener('touchmove', onTouchMove, true);
        document.removeEventListener('touchend', onTouchEnd, true);
        document.removeEventListener('mousemove', onMouseMove, true);
        document.removeEventListener('click', onClickCapture, true);
        window.removeEventListener('scroll', onScroll, true);
      }
    };
  };

  P.stopPick = stopPick;
  P.picking = function () { return !!pick; };
})();
"""

    /**
     * 页面 → 壳侧的回调接口。
     *
     * 只暴露 [post]，仅用于向宿主回传非特权元素描述数据，
     * 不向页面开放原生能力边界之外的执行权限。
     */
    class AndroidBridge(private val onEvent: (BridgeEvent) -> Unit) {

        @JavascriptInterface
        fun post(kind: String, payload: String) {
            onEvent(BridgeEvent(kind, payload))
        }
    }

    /**
     * 把桥挂到 WebView 上。
     *
     * [allowBridge] 为 false 时不挂 —— `file://` 页面一律走这条路，
     * 免得本地文件里的脚本拿到壳侧回调。
     */
    fun attach(webView: WebView, allowBridge: Boolean, onEvent: (BridgeEvent) -> Unit) {
        if (allowBridge) {
            webView.addJavascriptInterface(AndroidBridge(onEvent), "__cfAndroid")
        }
        webView.evaluateJavascript(SCRIPT, null)
    }

    /** 从 JSON 文本解析出元素信息；解析失败返回 null。 */
    fun parseElement(payload: String): PickedElement? = runCatching {
        val o = JSONObject(payload)
        val r = o.optJSONObject("rect") ?: JSONObject()
        val styles = mutableMapOf<String, String>()
        o.optJSONObject("styles")?.let { s ->
            s.keys().forEach { k -> styles[k] = s.optString(k) }
        }
        PickedElement(
            index = 0,
            tag = o.optString("tag"),
            id = o.optString("id"),
            cls = o.optString("cls"),
            text = o.optString("text"),
            selector = o.optString("selector"),
            rect = ElementRect(
                x = r.optDouble("x", 0.0).toFloat(),
                y = r.optDouble("y", 0.0).toFloat(),
                width = r.optDouble("width", 0.0).toFloat(),
                height = r.optDouble("height", 0.0).toFloat(),
            ),
            styles = styles,
            pageUrl = o.optString("pageUrl"),
            html = o.optString("html"),
            userNote = o.optString("note"),
        )
    }.getOrNull()
}
