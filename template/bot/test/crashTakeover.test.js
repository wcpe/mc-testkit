'use strict'

const assert = require('node:assert/strict')
const test = require('node:test')
const { EventEmitter } = require('node:events')
const takeover = require('../src/scenarios/crashTakeover')

function makeBot(history) {
  const bot = new EventEmitter()
  bot.__e2eMessageHistory = history
  bot.commands = []
  bot.setQuickBarSlot = (index) => (bot.slot = index)
  bot.waitForTicks = async () => {}
  bot.chat = (text) => {
    bot.commands.push(text)
    if (text === '/kitrecover') bot.__e2eMessageHistory.push('KIT_CHECKED:game')
  }
  return bot
}

for (const reconnect of [false, true]) {
  test(reconnect ? '断线后仅重连一次，在新连接操作' : '同连接回退，不重复拨号', async () => {
    const bot = makeBot(['KIT_READY:hub'])
    const survivor = reconnect ? makeBot(['KIT_READY:game']) : bot
    let attempts = 0
    const command = bot.chat
    bot.chat = (text) => {
      command(text)
      if (text !== '/kitfailover') return
      assert.equal(bot.slot, 2)
      if (reconnect) bot.emit('end')
      else bot.emit('message', 'KIT_READY:game')
    }
    bot.once('end', () => assert.equal(attempts, 1))
    await takeover({
      bot,
      config: { readyTimeoutMs: 1000 },
      reconnectOnDisconnect() {
        attempts++
        return Promise.resolve(survivor)
      }
    })
    assert.equal(attempts, reconnect ? 1 : 0)
    assert.equal(survivor.slot, 6)
    assert.deepEqual(bot.commands, reconnect ? ['/kitfailover'] : ['/kitfailover', '/kitrecover'])
    if (reconnect) assert.deepEqual(survivor.commands, ['/kitrecover'])
    assert.equal(bot.listenerCount('message'), 0)
  })
}

test('旧消息与同前缀通知不能证明已经到达，超时后注销监听', async () => {
  const bot = makeBot(['KIT_READY:hub', 'KIT_READY:game'])
  bot.chat = () => bot.emit('message', 'KIT_READY:game-other')
  await assert.rejects(takeover({ bot, config: { readyTimeoutMs: 25 } }), /接管超时/)
  assert.equal(bot.listenerCount('message'), 0)
  assert.equal(bot.listenerCount('end'), 0)
  assert.equal(bot.slot, 2)
})
