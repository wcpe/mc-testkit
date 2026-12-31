'use strict'

const { waitForMessage } = require('@wcpe/mc-testkit-bot/lib/messages')

module.exports = async function runPluginPayload({ bot, config }) {
  const channel = 'mc-testkit:payload'
  const client = bot._client
  if (!client || typeof client.registerChannel !== 'function') {
    throw new Error('Mineflayer 协议客户端缺少 registerChannel')
  }
  client.registerChannel(channel, null, true)
  await waitForMessage(
    bot,
    (text) => text === `E2E_READY:${config.action}`,
    config.readyTimeoutMs,
    `E2E_READY:${config.action}`
  )
  await new Promise((resolve, reject) => {
    const timer = setTimeout(() => {
      client.removeListener('custom_payload', onPayload)
      reject(new Error('插件消息响应超时'))
    }, config.readyTimeoutMs)
    function onPayload(packet) {
      if (!packet || packet.channel !== channel) return
      const data = Buffer.from(packet.data || [])
      if (!data.equals(Buffer.from([3, 4, 5]))) return
      clearTimeout(timer)
      client.removeListener('custom_payload', onPayload)
      resolve()
    }
    client.on('custom_payload', onPayload)
    client.write('custom_payload', { channel, data: Buffer.from([0, 1, 2]) })
  })
  bot.quit()
}
