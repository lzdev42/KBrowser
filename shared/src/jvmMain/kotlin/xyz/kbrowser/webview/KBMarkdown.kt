package xyz.kbrowser.webview

import org.commonmark.ext.gfm.tables.TablesExtension
import org.commonmark.parser.Parser
import org.commonmark.renderer.html.HtmlRenderer

object KBMarkdown {
    private val extensions = listOf(TablesExtension.create())
    private val parser = Parser.builder().extensions(extensions).build()
    private val renderer = HtmlRenderer.builder()
        .extensions(extensions)
        .escapeHtml(true)
        .sanitizeUrls(true)
        .build()

    /** Converts CommonMark with GitHub-style tables to a complete HTML document without starting JCEF. */
    fun toHtml(markdown: String, css: String = ""): String =
        renderDocument(renderer.render(parser.parse(markdown)), css)

    private fun renderDocument(content: String, css: String): String = """
        <!doctype html>
        <html>
        <head>
        <meta charset="utf-8">
        <title>Markdown</title>
        <meta name="viewport" content="width=device-width, initial-scale=1">
        <meta http-equiv="Content-Security-Policy" content="default-src 'none'; img-src https: http:; style-src 'unsafe-inline'">
        <style>
          @page { size: A4; margin: 18mm; background: #fff; }
          html { background: #fff; color-scheme: light; }
          body {
            margin: 0;
            color: #1b1b1b;
            font: 16px/1.55 system-ui, "PingFang SC", "Microsoft YaHei", "Noto Sans CJK SC", "Songti SC", sans-serif;
            overflow-wrap: anywhere;
          }
          main { max-width: 76ch; margin: 0 auto; padding: 24px; }
          h1, h2, h3, h4, h5, h6 { line-height: 1.25; break-after: avoid; }
          pre, code {
            font-family: ui-monospace, "PingFang SC", "Microsoft YaHei", "Noto Sans CJK SC", "Songti SC", monospace;
            background: #f4f4f4;
          }
          code { padding: 0.1em 0.25em; }
          pre { padding: 0.8em; white-space: pre-wrap; }
          pre code { padding: 0; }
          blockquote { margin-inline: 0; padding-inline-start: 1em; border-inline-start: 3px solid #bbb; }
          table { border-collapse: collapse; max-width: 100%; }
          th, td { border: 1px solid #ccc; padding: 0.4em 0.7em; }
          th { background: #f4f4f4; }
          tr, img { break-inside: avoid; }
          img { max-width: 100%; height: auto; }
          @media print { main { max-width: none; padding: 0; } }
          $css
        </style>
        </head>
        <body><main>
        $content
        </main></body>
        </html>
    """.trimIndent()
}
