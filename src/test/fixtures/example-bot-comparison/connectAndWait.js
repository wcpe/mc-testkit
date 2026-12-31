'use strict'

const { runBot } = require('@wcpe/mc-testkit-bot')
const { waitForMessage } = require('@wcpe/mc-testkit-bot/lib/messages')
const example = require('./scenarios/exampleBot')

async function compare(context) {
  const { bot, config } = context
  const mode = process.env.EXAMPLE_MODE
  if (mode === 'missing-action' || mode === 'wrong-action') {
    await waitForMessage(bot, (text) => text === 'E2E_READY:example-bot', config.readyTimeoutMs, 'READY')
    if (mode === 'wrong-action') bot.chat('unexpected')
  } else {
    // 正例与错误场景的就绪消息都交给模板自身处理。
    await example(context)
  }
  if (mode !== 'missing-action') {
    await waitForMessage(bot, (text) => text === 'EXAMPLE_CHAT_RECEIVED', 10000, '示例聊天回执')
  }
  bot.quit()
}

runBot({ scenarios: { 'example-bot': compare } })
