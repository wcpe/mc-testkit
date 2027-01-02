'use strict'

const { sleep } = require('@wcpe/mc-testkit-bot/lib/random')
const { waitForMessage } = require('@wcpe/mc-testkit-bot/lib/messages')

const CHANNEL = 'serverprobe:test'
const BURST_COUNT = 24
const BURST_PAYLOAD_BYTES = 1024
const LARGE_PAYLOAD_BYTES = 24 * 1024
const PROXY_PIPELINE_READY_MS = 20_000

/**
 * 发送处于协议单包上限内的 Plugin Message；大载荷用于验证服务端前缀截断和完整 SHA-256。
 */
function sendNetworkForensicsPluginMessages(client, fault = 'none') {
  for (let index = 0; index < BURST_COUNT; index += 1) {
    if (fault === 'drop' && index === 12) continue
    client.write('custom_payload', {
      channel: CHANNEL,
      data: Buffer.alloc(BURST_PAYLOAD_BYTES, index)
    })
  }
  const large = Buffer.alloc(LARGE_PAYLOAD_BYTES, 0x5a)
  if (fault === 'digest') large[large.length - 1] = 0
  client.write('custom_payload', {
    channel: fault === 'channel' ? 'serverprobe:other' : CHANNEL,
    data: large
  })
}

// 独立观察插件提供每轮就绪和结束信号。原有外部取证端仍按自身的管线附着时间运行。
async function runNetworkForensics({ bot, log, reconnectOnDisconnect }, fault = process.env.TRACE_OBSERVER_MODE) {
  const observed = fault !== undefined
  if (observed && !['none', 'drop', 'channel', 'digest', 'missing'].includes(fault)) {
    throw new Error('未知网络取证模式')
  }

  async function connected(player) {
    const client = player._client
    if (!client || typeof client.write !== 'function') {
      throw new Error('Mineflayer 未暴露协议客户端，无法发送取证样本')
    }
    if (observed) {
      await waitForMessage(player, (line) => line === 'E2E_READY:network-forensics', 30000, '观察端就绪')
    } else {
      await sleep(PROXY_PIPELINE_READY_MS)
    }
    return client
  }

  async function seal(player, round) {
    const ended = waitForMessage(player, (line) => line === 'TRACE_ENDED:' + round, 10000, '结束本轮采集')
    player.chat('/traceend')
    await ended
  }

  const client = await connected(bot)
  client.write('custom_payload', { channel: CHANNEL, data: Buffer.from([0x01]) })
  if (observed) await seal(bot, 1)
  log('已发送首轮取证样本，准备重连')
  const reconnected = reconnectOnDisconnect()
  bot.quit('网络取证重连验证')
  const secondBot = await reconnected
  const secondClient = await connected(secondBot)
  sendNetworkForensicsPluginMessages(secondClient, fault)
  if (observed) {
    await seal(secondBot, 2)
    secondBot.quit('结束第二轮取证')
  }
  log('第二轮取证样本已发送，等待观察端判定')
}

module.exports = runNetworkForensics
module.exports.sendNetworkForensicsPluginMessages = sendNetworkForensicsPluginMessages
