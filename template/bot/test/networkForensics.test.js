'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { sendNetworkForensicsPluginMessages } = require('../src/scenarios/networkForensics')

test('机器人发送合法 Plugin Message 突发及截断载荷（网络取证）', () => {
  const writes = []
  sendNetworkForensicsPluginMessages({
    write: (packetType, payload) => writes.push({ packetType, payload })
  })

  assert.equal(writes.length, 25)
  assert.ok(writes.every(({ packetType }) => packetType === 'custom_payload'))
  assert.ok(writes.every(({ payload }) => payload.channel === 'serverprobe:test'))
  assert.equal(writes.filter(({ payload }) => payload.data.length === 1024).length, 24)
  assert.equal(writes.at(-1).payload.data.length, 24 * 1024)
  assert.ok(writes.every(({ payload }) => payload.data.length <= 32767))
})

const { EventEmitter } = require('node:events')
const runForensics = require('../src/scenarios/networkForensics')

function player(round, sent) {
  const bot = new EventEmitter()
  bot.__e2eMessageHistory = ['E2E_READY:network-forensics']
  bot._client = { write: (type, frame) => sent.push({ round, type, ...frame }) }
  bot.chat = (text) => {
    assert.equal(text, '/traceend')
    bot.emit('message', 'TRACE_ENDED:' + round)
  }
  bot.quit = () => {
    bot.closed = true
  }
  return bot
}

test('独立观察端模式只在第二条连接发送完整突发，重连先于首轮退出登记', async () => {
  const sent = []
  const first = player(1, sent)
  const second = player(2, sent)
  let calls = 0
  await runForensics(
    {
      bot: first,
      log: () => {},
      reconnectOnDisconnect: () => {
        calls++
        assert.equal(first.closed, undefined)
        assert.equal(sent.length, 1)
        return Promise.resolve(second)
      }
    },
    'none'
  )
  assert.equal(calls, 1)
  assert.ok(first.closed && second.closed)
  assert.equal(sent.length, 26)
  assert.equal(sent[0].round, 1)
  assert.deepEqual(sent[0].data, Buffer.from([1]))
  for (const [index, frame] of sent.slice(1).entries()) {
    assert.equal(frame.round, 2)
    assert.deepEqual(frame.data, index < 24 ? Buffer.alloc(1024, index) : Buffer.alloc(24576, 0x5a))
  }
})

test('丢包、错频道和大载荷末字节错分别注入，缺采集不改变真实发送', () => {
  function samples(mode) {
    const frames = []
    sendNetworkForensicsPluginMessages({ write: (_, frame) => frames.push(frame) }, mode)
    return frames
  }
  const expected = samples('none')
  assert.deepEqual(
    samples('drop'),
    expected.filter((_, index) => index !== 12)
  )
  assert.deepEqual(samples('missing'), expected)
  assert.equal(samples('channel').at(-1).channel, 'serverprobe:other')
  const data = samples('digest').at(-1).data
  assert.equal(data.length, 24576)
  assert.equal(data.at(-1), 0)
  assert.deepEqual(data.subarray(0, -1), expected.at(-1).data.subarray(0, -1))
})
