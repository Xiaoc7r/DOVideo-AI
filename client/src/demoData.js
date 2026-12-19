// The cues correspond to the slides in public/tree-lesson.webm.
const lessons = [
  ['树与节点', '根节点是 8，左右子树也各是一棵树。'],
  ['前序遍历', '先访问根，再走左右子树，适合复制目录结构。'],
  ['中序遍历', '按左、根、右的顺序访问，本例得到递增序列。'],
  ['后序遍历', '最后访问根，适合自底向上释放节点。'],
  ['递归与迭代', '分别用调用栈和显式栈，耗时均为 O(n)。'],
]
const time = (i) => '00:' + String(i * 12).padStart(2, '0')
export const DEMO_ITEM = {
  id: 1001,
  filename: '数据结构课 · 二叉树遍历.webm',
  status: 'COMPLETED',
  transcriptText: lessons
    .map(([name, body], i) => '[' + time(i) + '] ' + name + '\n' + body)
    .join('\n\n'),
}
export const DEMO_PLAN = {
  understoodGoal: '对比前序、中序和后序遍历的区别',
  tasks: ['定位每种遍历的起点', '对比根节点的访问时机', '用同一棵树验证输出序列'],
}
export const DEMO_TRACE = {
  stageDurationMs: {
    VIDEO_CONTEXT: 12840,
    RETRIEVAL: 1150,
    PLANNER: 980,
    EXECUTOR: 3420,
    CRITIC: 1260,
  },
}
export const DEMO_EVALUATION = { structuredValid: true, criticPassed: true, citationMatchRate: 1 }
export const DEMO_RESULT = [
  '## 一棵树，三种访问顺序',
  '区分三种遍历方式，关键看**什么时候访问根节点**。',
  '### 关键片段',
  ...lessons.map(([name, body], i) => '- [' + time(i) + '] **' + name + '** ' + body),
  '### 动手验证',
  '把 8 作为根，试着写出三种序列。哪一种能得到有序的数字？为什么这需要二叉搜索树的性质？',
].join('\n\n')
export function demoMatches(q) {
  return lessons.flatMap(([name, text], i) =>
    (name + text).toLowerCase().includes(q.toLowerCase())
      ? [
          {
            startMs: i * 12000,
            endMs: (i + 1) * 12000,
            source: '示例讲解',
            snippet: name,
            transcript: text,
          },
        ]
      : [],
  )
}
export function demoAnswer(q) {
  const hits = demoMatches(q.replace(/[？?。]/g, ''))
  const i = hits.length
    ? hits[0].startMs / 12000
    : /迭代|栈|递归/.test(q)
      ? 4
      : /后序/.test(q)
        ? 3
        : /中序|排序/.test(q)
          ? 2
          : /前序/.test(q)
            ? 1
            : 0
  return '示例回答 · [' + time(i) + '] ' + lessons[i][1]
}
