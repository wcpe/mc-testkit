'use strict'

// quit-reconnect 场景驱动的单元测试（node:test，不打网络）。
//
// 钉住受控重连样例的消费方范式三要点：
//   ① reconnectOnDisconnect 必须带 { delayMs: 30000 }——离场窗口下界靠它撑出，
//      缺省 3000ms 撑不出「离场 ≥30s」的会话验收；
//   ② 先登记重连期望、再 quit——反过来登记会错过 end 事件；
//   ③ 重进后在**新 bot** 上发重进确认标记（E2E_QUIT_RECONNECT_REJOINED），
//      且等待的是重进后的第二个 READY。
//
// waitForMessage 用真实现：它先扫 bot.__e2eMessageHistory 再听新消息，
// 测试把 READY 预置进历史 / 经事件注入，即可不打网络走完全流程。

const assert = require('node:assert/strict')
const test = require('node:test')
const { EventEmitter } = require('node:events')

const runQuitReconnect = require('../src/scenarios/quitReconnect')

// 造一个最小 bot 替身：消息历史 + 事件发射 + quit/chat 记录。
function makeBot({ history = [] } = {}) {
  const emitter = new EventEmitter()
  emitter.__e2eMessageHistory = history.slice()
  emitter.chatCalls = []
  emitter.quitCalls = []
  emitter.chat = (text) => emitter.chatCalls.push(text)
  emitter.quit = (reason) => emitter.quitCalls.push(reason)
  return emitter
}

const CONFIG = { action: 'quit-reconnect', readyTimeoutMs: 2000 }

test('受控重连驱动：登记 delayMs=30000 → quit → 重进后在同身份新 bot 发确认标记', async () => {
  const firstBot = makeBot({ history: ['E2E_READY:quit-reconnect'] })
  const rejoinedBot = makeBot()
  const registrations = []
  // 顺序钉（Devin Review #52 ANALYSIS3）：分别在 quit 替身里断言「登记已发生」——
  // 驱动若把两个调用调换成先 quit 后登记，quit 替身会看到 registrations 为空而失败。
  // 只比较调用次数锁不住顺序（两者各一次照样通过），必须在后者发生时检查前者已完成。
  const quitOrderEvidence = []
  firstBot.quit = (reason) => {
    quitOrderEvidence.push({
      registrationsAtQuit: registrations.length,
      reason
    })
    firstBot.quitCalls.push(reason)
  }
  // 场景登记的 reconnectOnDisconnect：记录参数并返回一个可控 promise
  let resolveReconnect
  const reconnectOnDisconnect = (options) => {
    registrations.push(options)
    return new Promise((resolve) => {
      resolveReconnect = resolve
    })
  }

  const done = runQuitReconnect({
    bot: firstBot,
    config: CONFIG,
    log: () => {},
    reconnectOnDisconnect
  })

  // 等场景推进到「已登记 + 已 quit」
  await new Promise((resolve) => setImmediate(resolve))
  await new Promise((resolve) => setImmediate(resolve))

  // ① 登记必须带 30000ms 离场窗口下界
  assert.equal(registrations.length, 1, '应恰好登记一次重连期望')
  assert.equal(registrations[0]?.delayMs, 30_000, '离场窗口下界必须是 30000ms（对齐验收口径）')

  // ② 先登记后 quit：quit 发生的当下重连期望必须已登记（顺序钉，次数比较锁不住）
  assert.equal(quitOrderEvidence.length, 1, 'quit 应已调用一次')
  assert.equal(
    quitOrderEvidence[0].registrationsAtQuit,
    1,
    'quit 发生时必须已登记重连期望（先登记后 quit，反序会错过 end 事件）'
  )
  assert.ok(quitOrderEvidence[0].reason.includes('离场'), 'quit 原因应说明是场景化离场')

  // ③ 重连落地：内核以新 bot resolve；场景等第二个 READY——经事件注入（模拟桩在重进后再发）
  resolveReconnect(rejoinedBot)
  await new Promise((resolve) => setImmediate(resolve))
  await new Promise((resolve) => setImmediate(resolve))
  assert.deepEqual(rejoinedBot.chatCalls, [], '收到第二个 READY 前不应发确认标记')
  rejoinedBot.emit('message', {
    toString: () => 'E2E_READY:quit-reconnect'
  })

  await done
  assert.deepEqual(rejoinedBot.chatCalls, ['E2E_QUIT_RECONNECT_REJOINED'], '重进后应在新 bot 上发确认标记')
  assert.deepEqual(firstBot.chatCalls, [], '确认标记不应发在已离场的旧 bot 上')
})
