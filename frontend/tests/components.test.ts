import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import ApprovalCard from '@/components/ApprovalCard.vue'
import ToolCard from '@/components/ToolCard.vue'
import { renderMarkdown } from '@/api/markdown'
import type { ApprovalPayload } from '@/api/protocol'

const approval: ApprovalPayload = {
  approvalId: 'a1', sessionKey: 's', runId: 'r', callId: 'c', tool: 'exec', command: 'rm -rf build',
  summary: 'rm -rf build', reason: '递归删除', rule: 'rm_recursive', options: ['allow_once', 'allow_session', 'deny'],
}

describe('ApprovalCard', () => {
  it('shows the command and emits the chosen option', async () => {
    const w = mount(ApprovalCard, { props: { approval } })
    expect(w.text()).toContain('rm -rf build')
    expect(w.text()).toContain('递归删除')
    expect(w.findAll('button').map((b) => b.text())).toEqual(['允许本次', '本会话允许同类', '拒绝'])
    await w.find('[data-choice="deny"]').trigger('click')
    await w.find('[data-choice="allow_once"]').trigger('click')
    expect(w.emitted('respond')).toEqual([['deny'], ['allow_once']])
  })

  it('disables buttons while a response is in flight', () => {
    const w = mount(ApprovalCard, { props: { approval, busy: true } })
    expect(w.findAll('button').every((b) => b.attributes('disabled') !== undefined)).toBe(true)
  })
})

describe('ToolCard', () => {
  it('summarises args and expands to show the result', async () => {
    const w = mount(ToolCard, { props: { name: 'exec', args: '{"command":"ls -la"}', ok: true, preview: 'a.txt', durationMs: 5 } })
    expect(w.text()).toContain('ls -la')
    expect(w.text()).not.toContain('a.txt')
    await w.find('button').trigger('click')
    expect(w.text()).toContain('a.txt')
  })
})

describe('renderMarkdown', () => {
  it('escapes HTML and renders a safe subset', () => {
    const html = renderMarkdown('# T\n**b** `<x>` <script>alert(1)</script>\n- one\n- two\n```\n<b>\n```\n[l](javascript:alert(1)) [ok](https://e.com)')
    expect(html).not.toContain('<script>')
    expect(html).toContain('&lt;script&gt;')
    expect(html).toContain('<strong>b</strong>')
    expect(html).toContain('<code>&lt;x&gt;</code>')
    expect(html).toContain('<ul><li>one</li><li>two</li></ul>')
    expect(html).toContain('<pre class="code"><code>&lt;b&gt;</code></pre>')
    expect(html).not.toContain('href="javascript')
    expect(html).toContain('href="https://e.com"')
  })
})
