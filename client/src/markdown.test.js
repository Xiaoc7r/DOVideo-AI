import assert from 'node:assert/strict'
import test from 'node:test'
import { JSDOM } from 'jsdom'
import { renderMarkdown } from './markdown.js'

const dom = new JSDOM('<!doctype html><html><body></body></html>')
globalThis.document = dom.window.document
globalThis.DOMParser = dom.window.DOMParser

function render(markdown) {
  const container = document.createElement('div')
  container.append(renderMarkdown(markdown))
  return container
}

test('markdown renders formatting and timestamp links into DOM nodes', () => {
  const view = render('**证据** [01:02] [链接](https://example.com)')
  assert.equal(view.querySelector('strong')?.textContent, '证据')
  assert.equal(view.querySelector('a[href="#video-t=62"]')?.textContent, '01:02')

  const external = view.querySelector('a[href="https://example.com"]')
  assert.equal(external?.getAttribute('target'), '_blank')
  assert.equal(external?.getAttribute('rel'), 'noopener noreferrer')
})

test('markdown strips dangerous tags, attributes and URLs', () => {
  const view = render(
    [
      '<script>alert(1)</script>',
      '<img src="x" onerror="alert(1)">',
      '<svg onload="alert(1)"></svg>',
      '<iframe src="https://example.com"></iframe>',
      '<a href="javascript:alert(1)" onclick="alert(1)" title="safe">x</a>',
      '[坏链接](javascript:alert(1))',
      '<p style="color:red" onmouseover="alert(1)">正文</p>',
    ].join(''),
  )

  assert.equal(view.querySelector('script, img, svg, iframe'), null)
  assert.equal(view.querySelector('[onclick], [onerror], [onload], [onmouseover], [style]'), null)
  assert.ok(
    [...view.querySelectorAll('a')].every(
      (link) => !/^(javascript|data):/i.test(link.getAttribute('href') || ''),
    ),
  )
  assert.equal(view.querySelector('p')?.textContent, '正文')
})

test('markdown normalizes safe link attributes and preserves title', () => {
  const view = render(
    '<a href="https://example.com" title="说明" target="_self" rel="opener" download>x</a>',
  )
  const link = view.querySelector('a')
  assert.equal(link?.getAttribute('href'), 'https://example.com')
  assert.equal(link?.getAttribute('title'), '说明')
  assert.equal(link?.getAttribute('target'), '_blank')
  assert.equal(link?.getAttribute('rel'), 'noopener noreferrer')
  assert.equal(link?.hasAttribute('download'), false)
})

test('empty content and think-only content keep their fallback behavior', () => {
  assert.equal(render('').childNodes.length, 0)
  assert.equal(render('<think>内部推理</think>').textContent, '未生成可显示的正文')
})
