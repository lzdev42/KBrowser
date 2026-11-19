package xyz.kbrowser.webview

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonPrimitive

enum class PageReadFormat { MARKDOWN, TEXT }

/** Readable content and metadata from the current document. */
@Serializable
data class PageReadResult(
    val url: String,
    val title: String,
    val content: String,
    val truncated: Boolean
)

internal fun pageReadScript(format: PageReadFormat, selector: String?, maxCharacters: Int): String {
    val markdown = format == PageReadFormat.MARKDOWN
    val scope = selector?.let(::JsonPrimitive) ?: "null"
    return "($PAGE_READ_SCRIPT)($markdown, $scope, $maxCharacters)"
}

private val PAGE_READ_SCRIPT = """
    (markdown, selector, limit) => {
        const excluded = 'script,style,template,noscript,svg,canvas,iframe,button,input,select,textarea';
        const chrome = 'nav,aside,footer,[role=navigation],[role=complementary],[role=contentinfo]';
        function hidden(node) {
            const style = getComputedStyle(node);
            return node.matches('[hidden],[aria-hidden="true"],[inert]') ||
                style.display === 'none' || style.visibility === 'hidden' || style.visibility === 'collapse';
        }
        function hasVisibleAncestors(node) {
            for (let current = node; current; current = current.parentElement) {
                if (hidden(current)) return false;
            }
            return true;
        }
        let root = document.body;
        if (selector !== null) {
            try { root = document.querySelector(selector); }
            catch (_) { return JSON.stringify({ error: 'Invalid CSS selector: ' + selector }); }
            if (!root) return JSON.stringify({ error: 'No element matches selector: ' + selector });
        }

        const spaces = value => value.replace(/[\t\n\f\r ]+/g, ' ');
        const escape = value => markdown ? value.replace(/[\\`*_[\]<>#~]/g, '\\$&') : value;
        const block = value => value.trim() ? '\n\n' + value.trim() + '\n\n' : '';
        const children = node => Array.from(node.childNodes, render).join('');
        function ticks(value, minimum) {
            let length = minimum;
            for (const run of value.matchAll(/`+/g)) length = Math.max(length, run[0].length + 1);
            return '`'.repeat(length);
        }

        function renderList(node) {
            const entries = Array.from(node.children).filter(item => item.localName === 'li' && !hidden(item));
            const reversed = node.hasAttribute('reversed');
            let number = node.hasAttribute('start') ? node.start : reversed ? entries.length : 1;
            const lines = [];
            for (const item of entries) {
                if (item.hasAttribute('value')) number = item.value;
                const content = children(item).trim();
                const marker = node.localName === 'ol' ? number + '. ' : '- ';
                number += reversed ? -1 : 1;
                if (content) {
                    lines.push(markdown
                        ? marker + content.replace(/\n(?=.)/g, '\n' + ' '.repeat(marker.length))
                        : content);
                }
            }
            return block(lines.join('\n'));
        }

        function render(node) {
            if (node.nodeType === Node.TEXT_NODE) return escape(spaces(node.data));
            if (node.nodeType !== Node.ELEMENT_NODE || node.matches(excluded) ||
                (selector === null && node.matches(chrome)) || hidden(node)) return '';
            const tag = node.localName;
            if (tag === 'br') return '\n';
            if (tag === 'pre') {
                const code = node.innerText.replace(/\n$/, '');
                const fence = ticks(code, 3);
                return markdown && code ? '\n\n' + fence + '\n' + code + '\n' + fence + '\n\n' : block(code);
            }
            if (tag === 'code') {
                const code = spaces(node.innerText);
                const fence = ticks(code, 1);
                return markdown && code.trim() ? fence + ' ' + code + ' ' + fence : code;
            }
            if (tag === 'ul' || tag === 'ol') return renderList(node);
            if (tag === 'img') return escape(node.alt || '');
            const value = children(node);
            if (/^h[1-6]$/.test(tag)) {
                return value.trim() ? block((markdown ? '#'.repeat(Number(tag[1])) + ' ' : '') + value.trim()) : '';
            }
            if (tag === 'a' && markdown && value.trim() && /^(https?:|mailto:)/i.test(node.href)) {
                const url = node.href.replace(/[<> ]/g, encodeURIComponent);
                return '[' + value.trim() + '](<' + url + '>)';
            }
            if (tag === 'blockquote' && markdown) return block(value.trim().replace(/^/gm, '> '));
            if (tag === 'td' || tag === 'th') return value.trim() + '\t';
            if (tag === 'tr') return value.trimEnd() + '\n';
            if (/^(p|div|section|article|main|header|footer|nav|aside|blockquote|figure|figcaption|table|dl|dt|dd|li)$/.test(tag)) {
                return block(value);
            }
            return value;
        }

        function normalize(value) {
            const lines = [];
            let fence = '';
            for (const line of value.trim().split('\n')) {
                const marker = markdown ? line.trim().match(/^`{3,}$/)?.[0] : null;
                if (marker && (!fence || marker === fence)) {
                    fence = fence ? '' : marker;
                    lines.push(line);
                } else if (fence || line.trim()) {
                    lines.push(fence ? line : line.trimEnd());
                } else if (lines.length && lines[lines.length - 1] !== '') {
                    lines.push('');
                }
            }
            return lines.join('\n').trim();
        }

        let content = '';
        if (selector === null) {
            for (const query of ['main,[role=main]', 'article']) {
                const candidate = Array.from(document.querySelectorAll(query)).find(hasVisibleAncestors);
                if (candidate) content = normalize(render(candidate));
                if (content) break;
            }
        }
        if (!content && root && hasVisibleAncestors(root)) content = normalize(render(root));
        const truncated = content.length > limit;
        if (truncated) {
            const last = content.charCodeAt(limit - 1);
            content = content.slice(0, last >= 0xd800 && last <= 0xdbff ? limit - 1 : limit).trimEnd();
        }
        return JSON.stringify({ url: location.href, title: document.title, content, truncated });
    }
""".trimIndent()
