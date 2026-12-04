'use strict'

const { waitForMessage } = require('@wcpe/mc-testkit-bot/lib/messages')

// 受控重连（quit → 离场 ≥N 秒 → 同身份重进）示例驱动（照抄物，刻意最薄）。
//
// 验**框架层**的受控重连原语：bot 主动 quit 后，内核按 reconnectOnDisconnect({ delayMs })
// 逐次指定的延迟等待后再重连，再以同一用户名重进——离线模式 UUID 按
// MD5("OfflinePlayer:<name>") 派生，同用户名即同身份。
//
// **语义边界**：delayMs 保证的是内核侧「客户端重连等待」（自客户端 end 事件起计）；
// 经代理时后端判该玩家离线可能晚于客户端 end，故「服务端实际离场时长」不由它保证——
// 判定真源在桩侧按 PlayerQuitEvent → 重进的精确计时（本样例即此口径，见桩的 QUIT_RECONNECT 分支）。
//
//   ① 等桩就绪 E2E_READY → 登记重连期望（delayMs = 本场景的离场窗口下界）
//   ② bot.quit 主动离场 → 内核在 end 事件后等满 delayMs 才发起重连
//   ③ 重进后等桩再次就绪 → 发「重进确认」标记，桩据此做三态观测收尾判定
//
// 三态观测（quit 瞬间 / 离场期 / 重进后）的采样与判定全在桩侧——只有服务端内部才看得见
// 会话状态，bot 只负责「像玩家一样离场再回来」。真实业务（离场期间租约 TTL 过期清场、
// 重进后会话恢复 / 重建）由消费方在桩的三态采样点替换为业务断言，并删掉这段薄示例。
//
// 离场窗口取值：模板演示用 30s（对齐「离场间隔 ≥30s」的验收口径）；消费方按业务改，
// 注意同时改桩侧 QUIT_RECONNECT_ABSENCE_MS 下界断言——两处是同一个场景约定（template 约定，
// 非冻结契约），与 crash-takeover 的 E2E_TRIGGER_CRASH 同类。
const ABSENCE_WINDOW_MS = 30_000
const REJOINED_MARKER = 'E2E_QUIT_RECONNECT_REJOINED'

module.exports = async function runQuitReconnect(context) {
  const { bot, config, log, reconnectOnDisconnect } = context

  // ① 等桩就绪（首个 join 后桩发 READY）
  await waitForMessage(
    bot,
    (text) => text.includes(`E2E_READY:${config.action}`),
    config.readyTimeoutMs,
    `E2E_READY:${config.action}`
  )
  log(`已就绪，登记受控重连（离场窗口下界 ${ABSENCE_WINDOW_MS}ms）并主动离场`)

  // ② 先登记「断线后延迟重连」，再 quit——内核自 end 事件起等满 delayMs 才重连；
  //    服务端可见离场窗口受代理传导影响，是否达标由桩侧精确计时判定
  const reconnected = reconnectOnDisconnect({ delayMs: ABSENCE_WINDOW_MS })
  bot.quit('quit-reconnect 场景：玩家离场')
  log('已离场，等待离场窗口耗尽后自动重连…')

  // ③ 重连后拿到新 bot（同用户名 = 同身份），等桩再次就绪后发重进确认标记
  const rejoinedBot = await reconnected
  log('已重连（同身份重进），等待桩侧重进就绪信号')
  await waitForMessage(
    rejoinedBot,
    (text) => text.includes(`E2E_READY:${config.action}`),
    config.readyTimeoutMs,
    `E2E_READY:${config.action}（重进后）`
  )
  rejoinedBot.chat(REJOINED_MARKER)
  log('已发送重进确认标记，等待桩侧三态观测判定 / 关服')
}
