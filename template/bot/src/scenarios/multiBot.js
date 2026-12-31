'use strict'

const { waitForMessage } = require('@wcpe/mc-testkit-bot/lib/messages')

// 每个连接只接受本场景和本人完整标记，服务端读取实际槽位并控制离场。
module.exports = async function runMultiBot({ bot, config }) {
  const slot = Number(process.env.MULTI_BOT_SLOT || '1')
  if (!Number.isInteger(slot) || slot < 1 || slot > 8) throw new Error('多角色槽位须为 1 到 8')
  const wait = (marker) => waitForMessage(bot, (text) => text === marker, config.readyTimeoutMs, marker)
  await wait(`E2E_READY:${config.action}`)
  await wait(`MULTI_READY:${config.username}`)
  bot.setQuickBarSlot(slot)
  bot.chat('/kitcheckin')
  await wait(`MULTI_CHECKED:${config.username}`)
  await wait(`MULTI_EXIT:${config.username}`)
  bot.quit()
}
