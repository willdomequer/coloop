// Minimal, XSS-safe Markdown: everything is HTML-escaped first, then a small whitelist of
// constructs (code fences, inline code, bold, italics, headings, lists, links) is re-introduced.

const esc = (s: string) =>
  s.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;').replace(/"/g, '&quot;').replace(/'/g, '&#39;')

function inline(s: string): string {
  const codes: string[] = []
  s = s.replace(/`([^`\n]+)`/g, (_, c: string) => `\u0000${codes.push(c) - 1}\u0000`)
  s = esc(s)
    .replace(/\*\*([^*\n]+)\*\*/g, '<strong>$1</strong>')
    .replace(/(^|[^*])\*([^*\n]+)\*/g, '$1<em>$2</em>')
    .replace(/\[([^\]\n]+)\]\((https?:\/\/[^\s)]+)\)/g, '<a href="$2" target="_blank" rel="noopener noreferrer">$1</a>')
  return s.replace(/\u0000(\d+)\u0000/g, (_, i: string) => `<code>${esc(codes[Number(i)] ?? '')}</code>`)
}

export function renderMarkdown(src: string): string {
  const out: string[] = []
  const lines = src.replace(/\r\n/g, '\n').split('\n')
  let i = 0
  let list: 'ul' | 'ol' | null = null
  const closeList = () => {
    if (list) out.push(`</${list}>`)
    list = null
  }
  while (i < lines.length) {
    const line = lines[i] ?? ''
    const fence = /^```(\w*)\s*$/.exec(line)
    if (fence) {
      closeList()
      const buf: string[] = []
      i++
      while (i < lines.length && !/^```\s*$/.test(lines[i] ?? '')) buf.push(lines[i++] ?? '')
      i++
      out.push(`<pre class="code"><code>${esc(buf.join('\n'))}</code></pre>`)
      continue
    }
    const h = /^(#{1,4})\s+(.*)$/.exec(line)
    const ul = /^\s*[-*·]\s+(.*)$/.exec(line)
    const ol = /^\s*\d+[.)]\s+(.*)$/.exec(line)
    if (h) {
      closeList()
      const level = Math.min(6, (h[1]?.length ?? 1) + 2)
      out.push(`<h${level}>${inline(h[2] ?? '')}</h${level}>`)
    } else if (ul || ol) {
      const kind = ul ? 'ul' : 'ol'
      if (list !== kind) {
        closeList()
        out.push(`<${kind}>`)
        list = kind
      }
      out.push(`<li>${inline((ul ?? ol)?.[1] ?? '')}</li>`)
    } else if (!line.trim()) {
      closeList()
    } else {
      closeList()
      const para = [line]
      while (i + 1 < lines.length && (lines[i + 1] ?? '').trim() && !/^(```|#{1,4}\s|\s*[-*·]\s|\s*\d+[.)]\s)/.test(lines[i + 1] ?? '')) {
        para.push(lines[++i] ?? '')
      }
      out.push(`<p>${para.map(inline).join('<br>')}</p>`)
    }
    i++
  }
  closeList()
  return out.join('')
}
