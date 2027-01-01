'use strict'

const { waitForMessage } = require('@wcpe/mc-testkit-bot/lib/messages')
const { execCommand, execCommands } = require('@wcpe/mc-testkit-bot/lib/exec')

// 先执行一条，再顺序执行一批。回执只决定驱动能否继续，最终余额由服务端独立核对。
module.exports = async function runExecCommandDemo({ bot, config }) {
  const wait = (mark) => waitForMessage(bot, (text) => text === mark, config.readyTimeoutMs, mark)
  await wait(`E2E_READY:${config.action}`)
  const control = `kitcontrol ${config.username}`
  const start = await execCommand(bot, `${control} open`)
  if (!start.ok) throw new Error('初始化账本失败')
  const batch = await execCommands(bot, [`${control} grant`, `${control} spend`])
  if (!batch.ok || batch.results.length !== 2) throw new Error('账本批量命令失败')
  if (config.action === 'bot-command') {
    const response = wait(`KIT_ALLOWED:${config.username === 'KitAdmin'}`)
    bot.chat('/kitpermission')
    await response
  }
  bot.quit()
}
