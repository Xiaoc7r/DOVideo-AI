import { API_BASE } from './api.js'

export const DEFAULT_GOAL = '理解视频核心内容，提炼关键结论，并给出带时间戳的证据和可执行建议'

// 分析模式选项。GENERAL/LEARNING/REVIEW/CREATION 与后端 AnalysisMode 枚举一一对应,value 直接作为 mode 参数;
// AUTO 是纯前端选项:提交前先调 /analysis/route 让 AI 判定出具体模式,再据此发起分析——
// AUTO 本身绝不会作为 mode 发到任何带 key 的后端接口,从根上避免读写端 key 不对称。
export const ANALYSIS_MODES = [
  { value: 'AUTO', title: '自动', description: 'AI 按目标智能选择模式' },
  { value: 'GENERAL', title: '通用', description: '结论 · 时间戳证据 · 建议' },
  { value: 'LEARNING', title: '学习', description: '知识点大纲 · 重点难点 · 自测题' },
  { value: 'REVIEW', title: '审查', description: '逻辑漏洞 · 夸大表述 · 遗漏点' },
  { value: 'CREATION', title: '创作', description: '爆点片段 · 标题 · 口播脚本' },
]
export const GOAL_PRESETS = [
  {
    title: '学习笔记',
    description: '章节、知识点与复习建议',
    prompt: '生成结构化学习笔记，按章节提炼知识点，引用关键时间戳，并给出复习建议',
  },
  {
    title: '会议纪要',
    description: '结论、分歧与待办事项',
    prompt: '生成会议纪要，整理核心议题、明确结论、分歧点和待办事项，并引用对应时间戳',
  },
  {
    title: '操作手册',
    description: '步骤、条件与异常处理',
    prompt: '生成可执行操作手册，提取前置条件、操作步骤、注意事项和异常处理，并引用对应时间戳',
  },
]
export function modeTitle(value) {
  return ANALYSIS_MODES.find((m) => m.value === value)?.title || value
}

export function analysisScope(goal, mode) {
  return `${mode || 'GENERAL'}:${goal}`
}

function draftOwner() {
  try {
    return (
      encodeURIComponent(API_BASE) +
      ':' +
      (JSON.parse(localStorage.getItem('user') || '{}')?.id || 'guest')
    )
  } catch {
    return 'guest'
  }
}
function goalDraftKey(mediaId) {
  return `dovideo:goal:${draftOwner()}:${mediaId}`
}

export function loadGoalDraft(mediaId) {
  try {
    return localStorage.getItem(goalDraftKey(mediaId)) || DEFAULT_GOAL
  } catch {
    return DEFAULT_GOAL
  }
}

export function saveGoalDraft(mediaId, goal) {
  if (!mediaId || !goal?.trim()) return
  try {
    localStorage.setItem(goalDraftKey(mediaId), goal.trim())
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
}

function modeDraftKey(mediaId) {
  return `dovideo:mode:${draftOwner()}:${mediaId}`
}

export function loadModeDraft(mediaId) {
  try {
    return localStorage.getItem(modeDraftKey(mediaId)) || 'GENERAL'
  } catch {
    return 'GENERAL'
  }
}

// 只持久化“具体模式”。AUTO 是临时选择,落定后才是真实模式;绝不把 AUTO 写进草稿,
// 否则重开时会用 AUTO 去查状态(后端按 GENERAL 解析),反而查不回真正的结果。
export function saveModeDraft(mediaId, mode) {
  if (!mediaId || !mode || mode === 'AUTO') return
  try {
    localStorage.setItem(modeDraftKey(mediaId), mode)
  } catch {
    // Private browsing can disable storage; the current session still works.
  }
}

export function clearDraft(mediaId) {
  try {
    localStorage.removeItem(goalDraftKey(mediaId))
    localStorage.removeItem(modeDraftKey(mediaId))
  } catch {
    // Browser storage may be disabled.
  }
}
