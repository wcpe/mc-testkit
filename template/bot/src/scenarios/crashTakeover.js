'use strict'

const { waitForMessage, extractMessageText } = require('@wcpe/mc-testkit-bot/lib/messages')

// 同一连接可直接落到存活服。只有在收到断线事件时才登记重连，避免正常结束后再拨号。
function awaitTakeover(bot, reconnectOnDisconnect, timeoutMs) {
  return new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      cleanup()
      reject(new Error('等待存活服接管超时'))
    }, timeoutMs)
    function cleanup() {
      clearTimeout(timer)
      bot.off('message', onMessage)
      bot.off('end', onEnd)
    }
    function onMessage(message) {
      if (extractMessageText(message) !== 'KIT_READY:game') return
      cleanup()
      resolve(bot)
    }
    function onEnd() {
      bot.off('message', onMessage)
      reconnectOnDisconnect().then(
        (next) => {
          cleanup()
          resolve(next)
        },
        (error) => {
          cleanup()
          reject(error)
        }
      )
    }
    bot.on('message', onMessage)
    // 在内核的 end 处理器判断是否退出之前登记，只处理这一次断线。
    bot.prependOnceListener('end', onEnd)
  })
}

module.exports = async function runCrashTakeover({ bot, config, reconnectOnDisconnect }) {
  const timeoutMs = Math.min(config.readyTimeoutMs, 15000)
  await waitForMessage(bot, (line) => line === 'KIT_READY:hub', timeoutMs, '默认服就绪')
  bot.setQuickBarSlot(2)
  const recovered = awaitTakeover(bot, reconnectOnDisconnect, timeoutMs)
  bot.chat('/kitfailover')
  const survivor = await recovered
  if (survivor !== bot) {
    await waitForMessage(survivor, (line) => line === 'KIT_READY:game', timeoutMs, '存活服就绪')
  }
  await survivor.waitForTicks(3)
  survivor.setQuickBarSlot(6)
  survivor.chat('/kitrecover')
  await waitForMessage(survivor, (line) => line === 'KIT_CHECKED:game', timeoutMs, '存活服动作回执')
}
