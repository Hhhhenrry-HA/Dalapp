package com.henry.dalapp.feature.chat.browser

import android.os.SystemClock
import android.webkit.WebView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Native-only escape hatch. Never pass a model or a page string as [script]. */
internal suspend fun pageScript(view: WebView, script: String): JsonElement = withContext(Dispatchers.Main.immediate) {
    withTimeoutOrNull(8_000L) {
        val raw = suspendCancellableCoroutine<String> { continuation ->
            view.evaluateJavascript(script) { value ->
                if (!continuation.isActive) return@evaluateJavascript
                if (value == null || value.length > 256_000) {
                    continuation.resumeWithException(IllegalStateException("Invalid browser script response"))
                } else {
                    continuation.resume(value)
                }
            }
        }
        Json.parseToJsonElement(raw)
    } ?: throw IllegalStateException("Browser script did not respond")
}

internal suspend fun readDom(view: WebView, args: JsonObject): JsonObject = withContext(Dispatchers.Main.immediate) {
    val kind = args.string("kind", 16) ?: "text"
    require(kind in setOf("text", "markdown", "elements", "links", "images", "tables", "metadata", "dom")) {
        "Unsupported page projection"
    }
    val input = args.scope().apply {
        put("kind", JsonPrimitive(kind))
        put("offset", JsonPrimitive(args.integer("offset", 0..100_000, 0)))
        put("limit", JsonPrimitive(args.integer("limit", 1..100, if (kind == "metadata") 1 else 25)))
    }
    runDom(view, "read", input)
}

internal suspend fun actDom(view: WebView, args: JsonObject, approvedUrl: String? = null): JsonObject = withContext(Dispatchers.Main.immediate) {
    val action = args.string("action", 16) ?: throw IllegalArgumentException("Missing action")
    val input = args.scope().apply {
        put("action", JsonPrimitive(action))
        if (action !in setOf("key", "scroll")) require("selector" in this) { "Missing selector" }
        when (action) {
            "click", "wait", "hover" -> Unit
            "input" -> put("text", JsonPrimitive(args.string("text", 4_096, empty = true) ?: throw IllegalArgumentException("Missing text")))
            "key" -> put("key", JsonPrimitive(args.string("key", 24) ?: throw IllegalArgumentException("Missing key")))
            "select" -> put("value", JsonPrimitive(args.string("value", 512, empty = true) ?: throw IllegalArgumentException("Missing value")))
            "scroll" -> {
                put("x", JsonPrimitive(args.integer("x", -10_000..10_000, 0)))
                put("y", JsonPrimitive(args.integer("y", -10_000..10_000, 0)))
            }
            "drag" -> put("target", JsonPrimitive(args.string("target", 512) ?: throw IllegalArgumentException("Missing target")))
            else -> throw IllegalArgumentException("Unsupported page action")
        }
    }
    if (action != "wait") return@withContext runDom(view, "act", input, approvedUrl)

    // Kotlin owns polling, so cancellation never leaves an observer or timer in the page.
    val deadline = SystemClock.elapsedRealtime() + args.integer("timeoutMs", 0..15_000, 4_000)
    while (true) {
        val result = runDom(view, "act", input)
        if ((result["matched"] as? JsonPrimitive)?.booleanOrNull == true) return@withContext result
        val remaining = deadline - SystemClock.elapsedRealtime()
        if (remaining <= 0) return@withContext result
        delay(minOf(remaining, 150L))
    }
    @Suppress("UNREACHABLE_CODE")
    error("Unreachable wait")
}

/** A small read-only expression vocabulary, not arbitrary JavaScript in the page realm. */
internal suspend fun evaluateDom(view: WebView, args: JsonObject): JsonObject = withContext(Dispatchers.Main.immediate) {
    val expression = args.string("expression", 80)?.trim() ?: throw IllegalArgumentException("Missing expression")
    val input = args.scope()
    val attribute = domAttribute.matchEntire(expression)?.groupValues?.get(1)
    if (attribute != null) {
        input["query"] = JsonPrimitive("attribute")
        input["name"] = JsonPrimitive(attribute)
    } else {
        require(expression in setOf("text()", "tagName()", "count()", "bounds()")) { "Unsupported page expression" }
        input["query"] = JsonPrimitive(expression.dropLast(2))
    }
    runDom(view, "query", input)
}

private val domAttribute = Regex("""attribute\("(role|id|class|name|aria-label|alt|title|type|href|src)"\)""")

private fun JsonObject.scope(): MutableMap<String, JsonElement> = mutableMapOf<String, JsonElement>().apply {
    this@scope.string("selector", 512)?.let { put("selector", JsonPrimitive(it)) }
    this@scope["frame"]?.let { value ->
        val frame = value as? JsonArray ?: throw IllegalArgumentException("Frame must be an array of selectors")
        require(frame.size <= 4 && frame.all { it is JsonPrimitive && it.isString && it.content.isNotBlank() && it.content.length <= 512 }) {
            "Invalid frame selector path"
        }
        put("frame", frame)
    }
}

private fun JsonObject.string(key: String, max: Int, empty: Boolean = false): String? {
    val value = this[key] ?: return null
    require(value is JsonPrimitive && value.isString && value.content.length <= max && (empty || value.content.isNotBlank())) {
        "Invalid $key"
    }
    return value.content
}

private fun JsonObject.integer(key: String, range: IntRange, default: Int): Int {
    val value = this[key] ?: return default
    val number = (value as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
    require(number != null && number in range) { "Invalid $key" }
    return number
}

private suspend fun runDom(view: WebView, op: String, input: Map<String, JsonElement>, approvedUrl: String? = null): JsonObject {
    currentCoroutineContext().ensureActive()
    // Use JSON literals, never append raw selectors, attributes, input text or URLs to source code.
    fun JsonElement.literal() = toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
    val result = pageScript(view, "($DOM_SCRIPT)('$op',${JsonObject(input).literal()},${JsonPrimitive(approvedUrl).literal()})") as? JsonObject
        ?: throw IllegalStateException("Page is unavailable")
    (result["error"] as? JsonPrimitive)?.content?.let { throw IllegalArgumentException(it) }
    return result
}

private val DOM_SCRIPT = """
    function (op, a, approvedUrl) {
      const MAX_VISITS = 20000;
      let visits = 0, scanLimited = false;
      class DomError extends Error {}
      const fail = code => { throw new DomError(code); };
      const cut = (s, n) => {
        s = String(s ?? '');
        if (s.length <= n) return s;
        const last = s.charCodeAt(n - 1);
        return s.slice(0, last >= 0xD800 && last <= 0xDBFF ? n - 1 : n);
      };
      const clean = (s, n = 384) => cut(cut(s, n * 4).replace(/\s+/g, ' ').replace(/[\x00-\x1f\x7f-\x9f]/g, '').trim(), n);
      const tag = node => node.localName;
      const attr = (el, name, n = 256) => clean(el.getAttribute(name), n);
      const selector = s => {
        // Allow a safe CSS subset: no form-value matching, escapes, or sensitive state pseudos.
        if (typeof s !== 'string' || !s || s.includes('\\')) fail('invalid_selector');
        const rest = s.replace(/\[\s*(role|id|class|name|type|aria-label|alt|title|data-testid)(?:\s*[~|^*§=]?=\s*(?:"[^"\r\n]*"|'[^'\r\n]*'|[\w-]+))?\s*\]/gi, '')
          .replace(/:(?:nth-child|nth-of-type)\(\s*\d+\s*\)|:(?:first-child|last-child|scope)(?![\w-])/gi, '');
        if (!/^[\w\s.#,>+~*-]*§/.test(rest)) fail('invalid_selector');
        return s;
      };
      const query = (root, s, all = false) => {
        selector(s);
        try { return all ? root.querySelectorAll(s) : root.querySelector(s); }
        catch (_) { fail('invalid_selector'); }
      };
      const protectedField = el => {
        const name = tag(el);
        if (!['input', 'textarea', 'select'].includes(name) && !el.isContentEditable) return false;
        if (name === 'input' && ['password', 'hidden', 'file'].includes(el.type)) return true;
        const hints = ['autocomplete', 'name', 'id', 'aria-label'].map(k => attr(el, k)).join(' ');
        return /password|passcode|one[-_\s]time[-_\s]code|\botp\b|cc-csc|cc-number|\bcvv\b|\bcvc\b/i.test(hints);
      };
      const invisible = el => {
        if (el.hidden || el.getAttribute('aria-hidden') === 'true') return true;
        const style = el.ownerDocument.defaultView.getComputedStyle(el);
        return style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse' || style.contentVisibility === 'hidden';
      };
      const ignored = new Set(['script', 'style', 'template', 'noscript', 'iframe', 'frame', 'object', 'embed']);
      const skip = el => ignored.has(tag(el)) || protectedField(el) || invisible(el);
      const omitChildren = el => ['input', 'textarea', 'select', 'option'].includes(tag(el)) || el.isContentEditable;
      function observable(el) {
        if (!el || el.closest('head') || protectedField(el)) return false;
        for (let part = el; part; part = part.parentElement) {
          if (skip(part) || (part !== el && omitChildren(part))) return false;
        }
        return true;
      }
      function address(value, d) {
        if (!value || value.length > 4096) return null;
        try {
          const url = new URL(value, d.baseURI);
          if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password) return null;
          return url.href.length <= 2048 ? url.href : null;
        } catch (_) { return null; }
      }
      const ordinal = new WeakMap();
      function path(el) {
        const names = [];
        for (let n = el; n && names.length < 28; n = n.parentElement) {
          const unknown = [];
          let p = n;
          while (p && !ordinal.has(p) && unknown.length < 20000) {
            unknown.push(p);
            p = p.previousElementSibling;
          }
          if (p && !ordinal.has(p)) return null;
          let idx = p ? ordinal.get(p) : 0;
          for (let i = unknown.length - 1; i >= 0; i--) ordinal.set(unknown[i], ++idx);
          names.push('*:nth-child(' + idx + ')');
          if (!n.parentElement) {
            const result = names.reverse().join(' > ');
            return result.length <= 512 ? result : null;
          }
        }
        return null;
      }
      function* nodes(root) {
        // Iterative bounded traversal; never materialize a full subtree or read raw markup.
        for (let node = root, depth = 0; node; ) {
          if (++visits > MAX_VISITS) { scanLimited = true; return; }
          const el = node.nodeType === 1;
          const excluded = el && skip(node);
          if (!excluded && (el || node.nodeType === 3)) yield { node, depth };
          if (!excluded && el && !omitChildren(node) && node.firstChild) {
            node = node.firstChild;
            depth++;
            continue;
          }
          while (node !== root && !node.nextSibling) { node = node.parentNode; depth--; }
          if (node === root) return;
          node = node.nextSibling;
        }
      }
      function text(el, max = 512) {
        if (omitChildren(el) || !observable(el)) return '';
        let result = '';
        for (const { node } of nodes(el)) {
          if (node.nodeType !== 3) continue;
          const s = clean(node.nodeValue, max - result.length);
          if (s) result += (result ? ' ' : '') + s;
          if (result.length >= max) break;
        }
        return cut(result, max);
      }
      function describe(el) {
        const out = { tag: tag(el), selector: path(el) };
        for (const name of ['role', 'id', 'class', 'aria-label', 'alt', 'title', 'type', 'name']) {
          const value = attr(el, name);
          if (value) out[name] = value;
        }
        if (tag(el) === 'a') out.href = address(el.getAttribute('href'), el.ownerDocument);
        if (tag(el) === 'img') out.src = address(el.currentSrc || el.getAttribute('src'), el.ownerDocument);
        return out;
      }
      const interactive = 'a[href],button,input,textarea,select,summary,[role],[tabindex],[contenteditable]';
      function markdown(s) {
        return s.replace(/[\\`*_{}\[\]<>#|~]/g, '\\§&');
      }
      function line(raw, node, root, kind) {
        const value = clean(raw, 1000);
        if (!value || kind !== 'markdown') return value;
        const p = node.parentElement;
        const block = p.closest('h1,h2,h3,h4,h5,h6,li,blockquote,a');
        const escaped = markdown(value);
        if (!block || !(block === root || root.contains(block))) return escaped;
        const name = tag(block);
        if (/^h[1-6]§/.test(name)) return '#'.repeat(Number(name[1])) + ' ' + escaped;
        if (name === 'li') return '- ' + escaped;
        if (name === 'blockquote') return '> ' + escaped;
        const href = address(block.getAttribute('href'), block.ownerDocument);
        return href ? '[' + escaped + '](<' + href.replace(/[<>]/g, encodeURIComponent) + '>)' : escaped;
      }
      function* projection(kind, d, root) {
        if (kind === 'metadata') {
          const meta = name => attr(d.querySelector('meta[name="' + name + '"]') || d.createElement('meta'), 'content', 512);
          yield { title: clean(d.title, 384), url: address(d.URL, d), lang: attr(d.documentElement, 'lang'),
            description: meta('description'), author: meta('author'),
            canonical: address(d.querySelector('link[rel="canonical"]')?.getAttribute('href'), d) };
          return;
        }
        if (!observable(root)) return;
        for (const { node, depth } of nodes(root)) {
          if (node.nodeType === 3) {
            if (kind === 'text' || kind === 'markdown' || kind === 'dom') {
              const raw = node.nodeValue || '';
              for (let start = 0; start < raw.length; ) {
                if (++visits > MAX_VISITS) { scanLimited = true; return; }
                let end = Math.min(start + 1000, raw.length);
                const last = raw.charCodeAt(end - 1);
                if (end < raw.length && last >= 0xD800 && last <= 0xDBFF) end--;
                const value = line(raw.slice(start, end), node, root, kind);
                if (value) yield kind === 'dom' ? { depth, text: value } : value;
                start = end;
              }
            }
            continue;
          }
          const name = tag(node);
          switch (kind) {
            case 'dom': yield { depth, ...describe(node) }; break;
            case 'elements': if (node.matches(interactive)) {
              const item = { ...describe(node), text: text(node), disabled: !!node.disabled || node.getAttribute('aria-disabled') === 'true' };
              if (name === 'select') {
                item.options = [];
                for (let i = 0; i < Math.min(node.options.length, 20); i++) {
                  const option = node.options[i];
                  const value = option.value;
                  if (value.length <= 512 && !/[\x00-\x1f\x7f-\x9f]/.test(value)) item.options.push({ value, label: clean(option.label),
                    disabled: option.disabled || !!option.closest('optgroup[disabled]') });
                }
                item.moreOptions = node.options.length > item.options.length;
              }
              yield item;
            } break;
            case 'links': if (name === 'a' && node.hasAttribute('href')) {
              const href = address(node.getAttribute('href'), d);
              if (href) yield { href, text: text(node), selector: path(node) };
            } break;
            case 'images': if (name === 'img') yield { src: address(node.currentSrc || node.getAttribute('src'), d),
              alt: attr(node, 'alt'), width: node.naturalWidth, height: node.naturalHeight, selector: path(node) }; break;
            case 'tables': if (name === 'tr' && node.closest('table')) {
              const cells = [];
              for (let i = 0; i < Math.min(node.cells.length, 24); i++) {
                const cell = node.cells[i];
                cells.push({ text: text(cell, 256), header: tag(cell) === 'th', rowSpan: cell.rowSpan, colSpan: cell.colSpan });
              }
              yield { table: path(node.closest('table')), row: node.rowIndex, cells, moreCells: node.cells.length > cells.length };
            } break;
          }
        }
      }
      function project(d, root) {
        const items = [];
        let size = 0, index = 0, nextOffset = null;
        for (const item of projection(a.kind, d, root)) {
          if (index < a.offset) { index++; continue; }
          const length = JSON.stringify(item).length + 1;
          if (items.length >= a.limit || (items.length > 0 && size + length > 24000)) { nextOffset = index; break; }
          items.push(item);
          size += length;
          index++;
        }
        return { kind: a.kind, items, nextOffset, scanLimited };
      }
      function find(d, s, required = true) {
        const el = query(d, s);
        if (!el && required) fail('element_not_found');
        return el;
      }
      function target(d, s) {
        const el = find(d, s);
        if (!observable(el) || el.closest('[inert]') || el.matches(':disabled') || el.closest('[aria-disabled="true"]')) fail('element_unavailable');
        return el;
      }
      function eventTarget(d) {
        if (a.selector) return target(d, a.selector);
        const el = d.activeElement;
        if (!observable(el) || el.closest('[inert]') || el.matches(':disabled')) fail('element_unavailable');
        return el;
      }
      function replaceText(el, value, w) {
        if (el.readOnly) fail('element_unavailable');
        const name = tag(el);
        if (name === 'input' && !['text', 'search', 'email', 'tel', 'url', 'number'].includes(el.type)) fail('unsupported_input');
        if (name !== 'input' && name !== 'textarea' && !el.isContentEditable) fail('unsupported_input');
        el.focus({ preventScroll: true });
        if (name === 'input' || name === 'textarea') {
          const prototype = name === 'input' ? w.HTMLInputElement.prototype : w.HTMLTextAreaElement.prototype;
          Object.getOwnPropertyDescriptor(prototype, 'value').set.call(el, value);
        } else {
          el.textContent = value;
        }
        el.dispatchEvent(new w.InputEvent('input', { bubbles: true, composed: true, inputType: 'insertReplacementText' }));
        if (name === 'input' || name === 'textarea') el.dispatchEvent(new w.Event('change', { bubbles: true }));
      }
      const center = el => { const r = el.getBoundingClientRect(); return { clientX: r.x + r.width / 2, clientY: r.y + r.height / 2 }; };
      function interact(d) {
        const w = d.defaultView;
        if (a.action === 'wait') return { action: 'wait', matched: observable(find(d, a.selector, false)) };
        if (a.action === 'scroll') {
          (a.selector ? target(d, a.selector) : w).scrollBy({ left: a.x, top: a.y, behavior: 'instant' });
          return { action: 'scroll' };
        }
        const el = eventTarget(d);
        switch (a.action) {
          case 'click': {
            if (typeof el.click !== 'function') fail('unsupported_element');
            if (tag(el) === 'input' && el.type === 'file' || tag(el) === 'label' && el.control && protectedField(el.control)) fail('protected_control');
            el.click();
            break;
          }
          case 'input': replaceText(el, a.text, w); break;
          case 'key': {
            const special = /^(Enter|Escape|Tab|Backspace|Delete|Arrow(Left|Right|Up|Down)|Home|End|PageUp|PageDown)§/;
            if (!special.test(a.key) && !/^\P{C}§/u.test(a.key)) fail('unsupported_key');
            const key = a.key;
            el.focus({ preventScroll: true });
            const accepted = el.dispatchEvent(new w.KeyboardEvent('keydown', { key, bubbles: true, cancelable: true, composed: true }));
            if (accepted && (key === 'Enter' || key === ' ') && el.matches('button,input[type=button],input[type=submit],input[type=checkbox],input[type=radio],summary,a[href]')) el.click();
            el.dispatchEvent(new w.KeyboardEvent('keyup', { key, bubbles: true, cancelable: true, composed: true }));
            break;
          }
          case 'select': {
            if (tag(el) !== 'select' || el.multiple) fail('unsupported_select');
            let option = null;
            for (let i = 0; i < Math.min(el.options.length, 20000); i++) {
              if (el.options[i].value === a.value) { option = el.options[i]; break; }
            }
            if (!option || option.disabled || option.closest('optgroup[disabled]')) fail('option_unavailable');
            Object.getOwnPropertyDescriptor(w.HTMLSelectElement.prototype, 'value').set.call(el, a.value);
            el.dispatchEvent(new w.Event('input', { bubbles: true, composed: true }));
            el.dispatchEvent(new w.Event('change', { bubbles: true }));
            break;
          }
          case 'hover': {
            const point = center(el);
            for (const type of ['pointerover', 'pointerenter', 'pointermove']) el.dispatchEvent(new w.PointerEvent(type,
              { ...point, pointerType: 'mouse', bubbles: type !== 'pointerenter', composed: type !== 'pointerenter' }));
            for (const type of ['mouseover', 'mouseenter', 'mousemove']) el.dispatchEvent(new w.MouseEvent(type,
              { ...point, bubbles: type !== 'mouseenter', composed: type !== 'mouseenter', view: w }));
            break;
          }
          case 'drag': {
            const to = target(d, a.target), dataTransfer = new w.DataTransfer();
            const send = (node, type) => node.dispatchEvent(new w.DragEvent(type,
              { ...center(node), dataTransfer, bubbles: true, cancelable: true, composed: true }));
            if (!send(el, 'dragstart')) fail('drag_rejected');
            let dropped = false;
            try {
              send(el, 'drag');
              send(to, 'dragenter');
              if (!send(to, 'dragover')) { send(to, 'drop'); dropped = true; }
            } finally { send(el, 'dragend'); }
            return { action: 'drag', dropped };
          }
        }
        return { action: a.action };
      }
      function inspect(d, root) {
        if (a.query === 'count') {
          if (!a.selector) return { value: observable(root) ? 1 : 0 };
          const matches = query(d, a.selector, true);
          let number = 0;
          for (let i = 0; i < Math.min(matches.length, MAX_VISITS); i++) if (observable(matches[i])) number++;
          return { value: number, scanLimited: matches.length > MAX_VISITS };
        }
        if (!observable(root)) fail('element_unavailable');
        switch (a.query) {
          case 'text': return { value: text(root, 4096), scanLimited };
          case 'tagName': return { value: tag(root) };
          case 'bounds': {
            const r = root.getBoundingClientRect();
            return { value: { x: r.x, y: r.y, width: r.width, height: r.height } };
          }
          case 'attribute': return { value: ['href', 'src'].includes(a.name) ? address(root.getAttribute(a.name), d) : attr(root, a.name) || null };
        }
      }
      try {
        if (approvedUrl !== null && window.location.href !== approvedUrl) fail(${JsonPrimitive(BrowserCopy.staleApproval)});
        let d = document;
        for (const s of a.frame || []) {
          const frame = find(d, s, false);
          if (!frame && op === 'act' && a.action === 'wait') return { action: 'wait', matched: false };
          if (!frame) fail('frame_not_found');
          if (tag(frame) !== 'iframe') fail('not_an_iframe');
          d = frame.contentDocument;
          if (!d || !d.defaultView) fail('frame_unavailable');
        }
        if (op === 'act') return interact(d);
        const root = a.selector && a.query !== 'count' ? find(d, a.selector) : d.body || d.documentElement;
        return op === 'read' ? project(d, root) : inspect(d, root);
      } catch (e) {
        return { error: e instanceof DomError ? e.message : 'page_operation_failed' };
      }
    }
""".replace('§', '$').trimIndent()
