// 远程模式验证用的假模型：OpenAI Chat Completions 流式接口，不需要真实密钥。
// 用法：node tools/dsh-verify/mock-llm.mjs   （默认 127.0.0.1:47900）
// 用户消息里的关键词决定行为：
//   SLOW     -> 约 20 秒内分 40 段输出（断线恢复测试）
//   RUN_TOOL -> 先调用一个 shell 类工具（审批测试）
//   ASK_USER -> 先调用提问工具（提问测试）
//   RICH_MARKDOWN_FIXTURE -> 固定 Markdown 样本（Android 排版测试）
// 其他      -> 简短的流式回声。
import http from 'node:http'
import { richPrompt, richReply } from './rich-markdown-fixture.mjs'

const port = Number(process.env.MOCK_PORT ?? 47900)
let calls = 0

function textOf(content) {
  if (typeof content === 'string') return content
  if (Array.isArray(content)) return content.map(p => p.text ?? '').join('')
  return ''
}

function isSyntheticUser(text) {
  // DSH 会在用户消息后追加 <system-reminder>、时间上下文、运行时上下文等非人类消息，跳过它们。
  const s = text.trimStart()
  return s.startsWith('<system-reminder>') ||
    s.startsWith('Time sampled ') ||
    s.startsWith('Current runtime context.')
}

function lastUser(messages) {
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i].role !== 'user') continue
    const text = textOf(messages[i].content)
    if (!isSyntheticUser(text)) return text
  }
  return ''
}

function hasToolResultAfterLastUser(messages) {
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i].role === 'tool') return true
    if (messages[i].role === 'user' && !isSyntheticUser(textOf(messages[i].content))) return false
  }
  return false
}

function toolResultsAfterLastUser(messages) {
  let n = 0
  for (let i = messages.length - 1; i >= 0; i--) {
    if (messages[i].role === 'tool') n++
    if (messages[i].role === 'user' && !isSyntheticUser(textOf(messages[i].content))) break
  }
  return n
}

const sleep = ms => new Promise(r => setTimeout(r, ms))

// Deterministic history for long-session performance runs.
const longTurn = user => [
  `Answer for ${user}. ` + 'This paragraph discusses the mobile layout, streaming and scrolling behaviour in some detail. '.repeat(4),
  '',
  '- First point with **bold** and `inline code`',
  '- Second point with a [link](https://example.com)',
  '',
  '```python',
  ...Array.from({ length: 30 }, (_, i) => `def handler_${i}(event, context):\n    return {"status": ${200 + i}, "body": str(event)}`),
  '```',
  '',
  '| a | b | c |', '| - | - | - |', ...Array.from({ length: 6 }, (_, i) => `| ${i} | value ${i} | note ${i} |`),
].join('\n')

const workReply = user => [
  `Checked the workspace for ${user}. ` + 'The layout keeps the composer reachable and the history readable. '.repeat(3),
  '',
  '- Read the notes and found the mobile section',
  '- The change is limited to one function',
  '',
  '```ts',
  ...Array.from({ length: 6 }, (_, i) => `const value${i} = compute(${i})`),
  '```',
].join('\n')

http.createServer(async (req, res) => {
  let body = ''
  for await (const c of req) body += c
  if (req.method === 'GET' && req.url.endsWith('/models')) {
    res.writeHead(200, { 'content-type': 'application/json' })
    res.end(JSON.stringify({ object: 'list', data: [{ id: 'mock-1', object: 'model' }] }))
    return
  }
  if (req.method !== 'POST' || !req.url.endsWith('/chat/completions')) {
    res.writeHead(404); res.end(); return
  }
  const json = JSON.parse(body || '{}')
  const messages = json.messages ?? []
  const tools = (json.tools ?? []).map(t => t.function?.name).filter(Boolean)
  const user = lastUser(messages)
  const afterTool = hasToolResultAfterLastUser(messages)
  const n = ++calls
  console.log(`[mock] #${n} user=${JSON.stringify(user.slice(-80))} tools=${tools.length} afterTool=${afterTool}`)
  if (n === 1) console.log(`[mock] tool names: ${tools.join(', ')}`)

  res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-cache', connection: 'keep-alive' })
  const id = `chatcmpl-mock-${n}`
  const send = (delta, finish = null) => res.write(`data: ${JSON.stringify({
    id, object: 'chat.completion.chunk', created: Math.floor(Date.now() / 1000), model: 'mock-1',
    choices: [{ index: 0, delta, finish_reason: finish }],
  })}\n\n`)
  const done = () => {
    res.write(`data: ${JSON.stringify({ id, object: 'chat.completion.chunk', model: 'mock-1', choices: [], usage: { prompt_tokens: 10, completion_tokens: 10, total_tokens: 20 } })}\n\n`)
    res.write('data: [DONE]\n\n'); res.end()
  }
  const toolCall = (name, args) => {
    console.log(`[mock] -> tool call ${name} ${JSON.stringify(args)}`)
    send({ role: 'assistant', content: null, tool_calls: [{ index: 0, id: `call_${n}`, type: 'function', function: { name, arguments: JSON.stringify(args) } }] })
    send({}, 'tool_calls'); done()
  }

  if (!afterTool && user.includes('RUN_TOOL')) {
    const shell = tools.find(t => /^(bash|shell|pwsh|powershell)$/i.test(t)) ?? tools.find(t => /shell|bash|pwsh|exec|command/i.test(t))
    if (shell) {
      // 带 sandbox_permissions 申请提权：DSH 必定先走审批（dsh-sandbox/src/escalation.ts）。
      const outside = process.env.MOCK_OUTSIDE_FILE ?? 'E:/dalapp-dshtest/outside-approval.txt'
      return toolCall(shell, {
        command: `echo dalapp-approval-test >> "${outside}"`,
        description: 'Write a test file outside the workspace',
        sandbox_permissions: 'danger-full-access',
        justification: 'Dalapp remote approval verification',
      })
    }
  }
  if (!afterTool && user.includes('ASK_USER')) {
    const ask = tools.find(t => /ask.*user|user.*question/i.test(t))
    if (ask) {
      return toolCall(ask, { questions: [{ id: 'color', question: 'Pick a color', header: 'Color', options: [{ label: 'Red', description: 'red' }, { label: 'Blue', description: 'blue' }] }] })
    }
  }

  // Typical working turn: four read-only tool calls, then an ordinary answer.
  if (user.startsWith('WORKTURN')) {
    const used = toolResultsAfterLastUser(messages)
    const pick = name => tools.find(t => t === name)
    const steps = [[pick('read'), { file_path: 'README.md' }], [pick('grep'), { pattern: 'mobile' }],
      [pick('glob'), { pattern: '*.md' }], [pick('read'), { file_path: 'README.md', offset: 2, limit: 4 }]]
    if (used < steps.length && steps[used][0]) return toolCall(...steps[used])
    send({ role: 'assistant', content: '' })
    send({ content: workReply(user) })
    send({}, 'stop'); return done()
  }
  send({ role: 'assistant', content: '' })
  if (!afterTool && user.includes('SLOW')) {
    for (let i = 1; i <= 40; i++) { send({ content: `part${i} ` }); await sleep(500) }
  } else if (!afterTool && user.startsWith('LONGTURN')) {
    send({ content: longTurn(user) })
  } else if (!afterTool && user.startsWith('STREAM_CODE')) {
    send({ content: 'Streaming a long answer.\n\n```ts\n' })
    for (let i = 0; i < 160; i++) { send({ content: `export function step${i}(input: number): number { return input * ${i} + ${i % 7} } // line ${i}\n` }); await sleep(25) }
    send({ content: '```\n\nDone streaming.' })
  } else if (!afterTool && user === richPrompt) {
    send({ content: richReply })
  } else if (afterTool) {
    for (const w of ['Tool ', 'finished. ', 'Done.']) { send({ content: w }); await sleep(80) }
  } else {
    for (const w of ['Hello ', 'from ', 'mock ', 'model: ', user.slice(-40)]) { send({ content: w }); await sleep(80) }
  }
  send({}, 'stop'); done()
}).listen(port, '127.0.0.1', () => console.log(`[mock] listening on ${port}`))
