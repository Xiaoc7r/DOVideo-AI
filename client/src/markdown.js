import { marked } from 'marked'
import { linkTimestampTokens } from './videoTimestamps.js'

const ALLOWED_TAGS = new Set([
  'H1',
  'H2',
  'H3',
  'H4',
  'H5',
  'H6',
  'P',
  'BR',
  'HR',
  'BLOCKQUOTE',
  'UL',
  'OL',
  'LI',
  'STRONG',
  'EM',
  'DEL',
  'CODE',
  'PRE',
  'A',
  'TABLE',
  'THEAD',
  'TBODY',
  'TR',
  'TH',
  'TD',
])

export function renderMarkdown(markdown) {
  if (!markdown) return document.createDocumentFragment()

  let cleanText = markdown.replace(/<think>[\s\S]*?<\/think>/gi, '')
  if (cleanText.includes('</think>')) cleanText = cleanText.split('</think>').pop()
  cleanText = cleanText.replace(/<think>[\s\S]*$/i, '')
  if (!cleanText.trim()) return textFragment('未生成可显示的正文')

  const parsed = new DOMParser().parseFromString(
    marked.parser(linkTimestampTokens(marked.lexer(cleanText))),
    'text/html',
  )
  parsed.body.querySelectorAll('*').forEach(sanitizeNode)
  const fragment = document.createDocumentFragment()
  for (const node of [...parsed.body.childNodes]) {
    fragment.appendChild(document.importNode(node, true))
  }
  return fragment
}

function textFragment(text) {
  const fragment = document.createDocumentFragment()
  if (text) fragment.appendChild(document.createTextNode(text))
  return fragment
}

function sanitizeNode(node) {
  if (!ALLOWED_TAGS.has(node.tagName)) {
    node.replaceWith(node.ownerDocument.createTextNode(node.textContent || ''))
    return
  }

  for (const attribute of [...node.attributes]) {
    const allowed =
      node.tagName === 'A' && (attribute.name === 'href' || attribute.name === 'title')
    if (!allowed) node.removeAttribute(attribute.name)
  }
  if (node.tagName !== 'A') return

  const href = node.getAttribute('href') || ''
  if (!/^(https?:|mailto:|\/|#)/i.test(href)) node.removeAttribute('href')
  node.setAttribute('rel', 'noopener noreferrer')
  if (!href.startsWith('#video-t=')) node.setAttribute('target', '_blank')
}
