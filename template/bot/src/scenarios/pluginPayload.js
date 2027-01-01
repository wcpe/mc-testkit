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
  const round = (request, expected) =>
    new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        client.removeListener('custom_payload', onPayload)
        reject(new Error('插件消息响应超时'))
      }, config.readyTimeoutMs)
      function onPayload(packet) {
        if (!packet || packet.channel !== channel) return
        const data = Buffer.from(packet.data || [])
        if (!data.equals(Buffer.from(expected))) return
        clearTimeout(timer)
        client.removeListener('custom_payload', onPayload)
        resolve()
      }
      client.on('custom_payload', onPayload)
      client.write('custom_payload', { channel, data: Buffer.from(request) })
    })
  await round([0, 1, 2], [3, 4, 5])
  await round([5, 0, 255], [128, 0, 7])
  const removed = waitForMessage(
    bot,
    (text) => text === 'PAYLOAD_UNREGISTERED',
    config.readyTimeoutMs,
    '服务端频道注销'
  )
  client.unregisterChannel(channel, true)
  await removed
  bot.quit()
}
