'use strict'

const { waitForMessage } = require('@wcpe/mc-testkit-bot/lib/messages')

// 每次访问都使用新轮次，等待目标桩确认动作。聊天回显不能代替服务端结果。
module.exports = async function runCrossServer({ bot, config }) {
  const nodes = (process.env.MC_TESTKIT_E2E_CLUSTER_BACKENDS || '').split(',')
  if (nodes.length !== 2 || nodes[0] !== 'hub' || nodes[1] !== 'game') {
    throw new Error('跨服示例需要按顺序配置 hub 和 game')
  }
  const wait = (mark) => waitForMessage(bot, (line) => line === mark, config.readyTimeoutMs, mark)
  for (let visit = 1; visit <= 5; visit++) {
    const node = nodes[(visit - 1) % 2]
    const ready = wait(`KIT_VISIT:${node}:${visit}`)
    if (visit > 1) {
      // 新后端可以先发业务消息。必须等本次切服的位置同步结束，避免跨配置阶段发送上个世界的包。
      const positioned = new Promise((resolve, reject) => {
        const timer = setTimeout(() => {
          bot.removeListener('forcedMove', arrived)
          reject(new Error('切服后没有收到新位置'))
        }, config.readyTimeoutMs)
        function arrived() {
          clearTimeout(timer)
          resolve()
        }
        bot.once('forcedMove', arrived)
      })
      bot.chat(`/kitroute ${node}`)
      await Promise.all([ready, positioned])
    } else {
      await ready
    }
    await bot.waitForTicks(3)
    bot.setQuickBarSlot(visit)
    const checked = wait(`KIT_CHECKED:${node}:${visit}`)
    bot.chat(`/kitvisit ${visit}`)
    await checked
  }
  bot.quit()
}
