'use strict'

const net = require('net')
const mineflayer = require('mineflayer')
const { envValue, envInt, envStrictInt, optionalEnv } = require('./lib/env')
const { extractMessageText } = require('./lib/messages')
const { normalizeText, formatReason } = require('./lib/normalize')

// mc-testkit E2E 机器人公共内核（共享胶水构件 共享机器人包 @wcpe/mc-testkit-bot）。
//
// 职责（通用内核，不含任何业务场景）：
// 1. 读 MC_TESTKIT_E2E_* 契约环境变量（docs/API.md §3.3）组装连接 / 超时 / 压测配置；
// 2. 裸 TCP 探测端口 → mineflayer 登录 → spawn 后按 action 从注入的 scenarios 表取场景驱动；
// 3. 连接失败按重试间隔重连直到总超时；断线重连（崩溃接管 / 受控重连）支持
//    「断线 → 按可配延迟 → 重连」：崩溃接管经代理 fallback 到存活后端，受控重连可指定
//    更大的离场窗口（如 quit 后 ≥30s 再同身份重进）；
// 4. 优雅收尾（SIGINT / SIGTERM），不残留连接。
//
// 场景驱动函数签名：async ({ bot, config, log, reconnectOnDisconnect }) => {}
// 消费方把自己的 action → 驱动函数表传进来，业务场景留在消费方项目。

// 压测 bot 比桩计时早停的秒数（留出向桩上报的窗口后再被关服）
const STRESS_BOT_EARLY_STOP_SECONDS = 10
// 压测 bot 最短施压秒数下限（避免极短时长配置把施压窗口压到 0）
const STRESS_BOT_MIN_DURATION_SECONDS = 5
// 断线重连延迟的缺省毫秒数：崩溃接管场景下，给宕机后端端口关闭 + 代理感知留时间，
// 避免重连又落回正在退出的后端。可用环境变量 MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS 覆盖（契约，
// docs/API.md §3.3），场景也可在 reconnectOnDisconnect({ delayMs }) 逐次指定更大的离场窗口
//（如「玩家 quit → 离场 ≥30s → 同身份重进」的会话状态机验收）。
const RECONNECT_DELAY_FALLBACK_MS = 3000

// Node 单个定时器的延迟上限（2^31 - 1 毫秒）：超出会被 Node 静默改按 1ms 排程，
// 负值同理——重连会提前发生，离场窗口下界就此失效。重连延迟的合法区间是 [0, 本值]，
// 两路配置入口（env / 逐次 delayMs）统一按它校验。
const NODE_TIMER_MAX_DELAY_MS = 2147483647

// 校验重连延迟取值：整数且在 [0, NODE_TIMER_MAX_DELAY_MS] 内才合法，否则返回 null 由调用方回落。
// 小数若静默取整会破坏「严格下界」语义（如 30000.4 被压成 30000），故按非法值处理。
// 纯函数，可单测。
function sanitizeReconnectDelayMs(value) {
  if (!Number.isInteger(value) || value < 0 || value > NODE_TIMER_MAX_DELAY_MS) {
    return null
  }
  return value
}

/**
 * 启动一个 mc-testkit E2E 机器人。
 *
 * @param {Object} options
 * @param {Object<string, Function>} options.scenarios action → 场景驱动函数（见文件头注释的签名）。
 * @param {Object} [options.deps] 测试注入接缝（可选，非契约）：覆盖 net/mineflayer/定时器等副作用依赖。
 */
function runBot({ scenarios, deps = {} }) {
  const config = {
    // 场景动作：决定分发到哪个场景驱动，须与桩侧场景 id、编排声明一致
    action: envValue('MC_TESTKIT_E2E_BOT_ACTION', 'unspecified'),
    // ── 连接参数 ──
    host: envValue('MC_TESTKIT_E2E_BOT_HOST', 'localhost'),
    port: envInt('MC_TESTKIT_E2E_BOT_PORT', 25565),
    username: envValue('MC_TESTKIT_E2E_BOT_USERNAME', 'McTestkitE2eBot'),
    auth: envValue('MC_TESTKIT_E2E_BOT_AUTH', 'offline'),
    // 协议版本：经代理时由编排固定为后端 MC 版本；直连可留空让 mineflayer 自动协商
    version: optionalEnv('MC_TESTKIT_E2E_BOT_VERSION'),
    // ── 超时 / 重试 ──
    // 连接总超时：CI 上多后端 + 代理慢启动时 bot 需更久重试到后端就绪，取 300s 兜底（本机通常几秒连上，
    // 不受影响）；可经 env 覆盖
    connectTimeoutMs: envInt('MC_TESTKIT_E2E_BOT_CONNECT_TIMEOUT_MS', 300000),
    retryDelayMs: envInt('MC_TESTKIT_E2E_BOT_RETRY_DELAY_MS', 3000),
    readyTimeoutMs: envInt('MC_TESTKIT_E2E_BOT_READY_TIMEOUT_MS', 60000),
    // 断线重连延迟（毫秒）：「end 事件 → 发起重连」的间隔。崩溃接管只需几秒（给端口关闭留时间），
    // 而「玩家离场 N 秒再同身份重进」类会话状态机验收需要几十秒——故开成契约 env，
    // 场景还可在 reconnectOnDisconnect({ delayMs }) 逐次覆盖本值。
    // envStrictInt 要求整串十进制整数（带单位的「30s」不会被误读成 30），负数 / 超 Node 定时器上限的
    // 值仍会被 Node 改按 1ms 排程（重连提前），故再经 sanitizeReconnectDelayMs 范围校验，越界一律
    // 回落缺省——「按 3000ms 慢重连」远比「按 1ms 抢重连」接近配置者的意图
    reconnectDelayMs:
      sanitizeReconnectDelayMs(envStrictInt('MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS', RECONNECT_DELAY_FALLBACK_MS)) ??
      RECONNECT_DELAY_FALLBACK_MS,
    // ── 压测维度（压测编排；仅 continuous-stress 场景用）──
    // 每 bot 序号 + 共享种子：seed ^ botIndex 播种确定性 RNG，使各 bot 可复现且互异
    botIndex: envInt('MC_TESTKIT_E2E_BOT_INDEX', 0),
    randomSeed: envInt('MC_TESTKIT_E2E_STRESS_RANDOM_SEED', 0),
    // 单 bot 施压时长（毫秒）：比桩计时早 STRESS_BOT_EARLY_STOP_SECONDS 停，留出上报窗口后再被关服
    durationMs:
      Math.max(
        STRESS_BOT_MIN_DURATION_SECONDS,
        envInt('MC_TESTKIT_E2E_STRESS_DURATION_SECONDS', 60) - STRESS_BOT_EARLY_STOP_SECONDS
      ) * 1000
  }

  // 测试注入接缝（deps，非契约）：默认取真实实现；单测注入假件钉「断线 → 延迟 → 重连」的时序，
  // 不起真服。connectMineflayer / 端口探测 / 定时器 / 时钟四处的副作用都可替换。
  const createConnection = deps.createConnection || net.createConnection
  const createBot = deps.createBot || mineflayer.createBot
  const setTimeoutImpl = deps.setTimeout || setTimeout
  const clearTimeoutImpl = deps.clearTimeout || clearTimeout
  const exitProcess = deps.exitProcess || ((code) => process.exit(code))
  const now = deps.now || Date.now

  let startedAt = now()
  let currentBot = null
  let spawned = false
  let exiting = false
  let retryTimer = null
  let scenarioStarted = false
  let portProbeInFlight = false
  // 崩溃接管 / 受控重连：场景登记期望重连后，下面三个变量驱动「断线 → 延迟 → 重连」
  let reconnectExpected = false
  let reconnectPending = null
  // 本次重连的延迟覆盖（毫秒；null 表示用 config.reconnectDelayMs）：
  // reconnectOnDisconnect({ delayMs }) 逐次指定，生效后复位——下一次登记不带参数时回到 env/缺省
  let reconnectDelayOverrideMs = null

  function log(message) {
    console.log(`[E2E-BOT][${config.action}] ${message}`)
  }

  function clearRetryTimer() {
    if (retryTimer) {
      clearTimeoutImpl(retryTimer)
      retryTimer = null
    }
  }

  // 端口未就绪 / 进服前失败时安排重试，直到累计超过连接总超时才放弃退出。
  function scheduleRetry(reason) {
    if (exiting || spawned) {
      return
    }
    clearRetryTimer()
    const elapsed = now() - startedAt
    if (elapsed >= config.connectTimeoutMs) {
      log(`连接超时，停止重试。最后原因: ${reason}`)
      exitProcess(1)
      return
    }
    log(`连接失败，${config.retryDelayMs}ms 后重试。原因: ${reason}`)
    retryTimer = setTimeoutImpl(waitForServerPort, config.retryDelayMs)
  }

  // 优雅收尾：移除监听、断开 bot、延迟退出，避免残留连接。
  function shutdown(code) {
    if (exiting) {
      return
    }
    exiting = true
    clearRetryTimer()
    if (currentBot) {
      try {
        currentBot.removeAllListeners()
        currentBot.quit('mc-testkit E2E bot shutdown')
      } catch (error) {
        // 忽略断开异常
      }
    }
    setTimeoutImpl(() => exitProcess(code), 50)
  }

  // action → 场景驱动分发表：消费方经 scenarios 注入自己的 action → 驱动函数。
  function scenarioRunner() {
    const runner = scenarios && scenarios[config.action]
    if (typeof runner === 'function') {
      return runner
    }
    return async () => {
      log('当前 action 未配置专门驱动，保持在线等待服务器关闭')
    }
  }

  // 场景登记「断线后重连」（崩溃接管 / 受控重连）：设置期望并返回一个在「重连后再次 spawn」时
  // resolve（带新 bot）的 Promise。默认后端宕机会断开本连接，经代理 fallback 重连到存活后端后，
  // 新 bot 经此 Promise 交回场景。
  //
  // options.delayMs（可选）：本次重连的「断线 → 发起重连」延迟覆盖（毫秒），自 end 事件起计——
  // 内核侧的客户端重连等待下界；服务端实际离场时长以桩侧观测为准（经代理时后端判离线
  // 可能晚于客户端断开，桩的重进 − quit 精确计时才是判定真源）。合法区间 [0, 2147483647]
  // （Node 定时器上限）且必须为整数毫秒，越界 / 非数值 / 小数视为未指定，回落 env / 缺省——超上限若不拦，
  // Node 会把定时器改按 1ms 排程，重连提前而场景对此一无所知。
  // 缺省用 MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS（再缺省 3000ms）。崩溃接管只需几秒（给宕机
  // 后端端口关闭留时间）；「玩家 quit → 离场 ≥30s → 同身份重进」类会话状态机验收在此传 30000。
  // 覆盖只生效一次：本次重连落地后复位，下一次登记不带参数即回到 env / 缺省。
  // 重复登记不累加延迟，也不会让先前的 Promise resolve；登记须发生在本次 quit/end 前，end 后登记无法改变已排程的本次等待。
  function reconnectOnDisconnect(options = {}) {
    reconnectExpected = true
    reconnectDelayOverrideMs = options ? sanitizeReconnectDelayMs(options.delayMs) : null
    return new Promise((resolve) => {
      reconnectPending = resolve
    })
  }

  async function startScenario(bot) {
    if (scenarioStarted) {
      return
    }
    scenarioStarted = true
    try {
      await scenarioRunner()({ bot, config, log, reconnectOnDisconnect })
      log('场景驱动步骤执行完成，继续等待服务器侧结果')
    } catch (error) {
      log(`场景驱动失败: ${error?.stack || error?.message || String(error)}`)
      shutdown(1)
    }
  }

  // 先用裸 TCP 探测端口是否开放，开放后再发起 mineflayer 登录；
  // 服务端尚未起 / 代理还没有可用后端时，端口探测失败走重试，避免 mineflayer 反复抛错。
  function waitForServerPort() {
    if (exiting || spawned || portProbeInFlight) {
      return
    }
    portProbeInFlight = true
    const socket = createConnection({ host: config.host, port: config.port }, () => {
      portProbeInFlight = false
      socket.end()
      connectMineflayer()
    })
    socket.once('error', (error) => {
      portProbeInFlight = false
      socket.destroy()
      scheduleRetry(`server port not ready: ${error?.message || String(error)}`)
    })
  }

  function connectMineflayer() {
    if (exiting || spawned) {
      return
    }
    const options = {
      host: config.host,
      port: config.port,
      username: config.username,
      auth: config.auth
    }
    if (config.version) {
      options.version = config.version
    }

    log(
      `端口已开放，开始 mineflayer 登录 ${config.host}:${config.port}，用户名=${config.username}，auth=${config.auth}` +
        `${config.version ? `，version=${config.version}` : ''}`
    )
    const bot = createBot(options)
    currentBot = bot
    let settledBeforeSpawn = false

    bot.once('login', () => log('登录成功，等待 spawn'))

    bot.once('spawn', () => {
      spawned = true
      settledBeforeSpawn = true
      if (reconnectPending) {
        // 重连后的再次 spawn（崩溃接管 fallback 落到存活后端）：把新 bot 交回等待的场景，不重启场景驱动
        reconnectExpected = false
        const resolveReconnect = reconnectPending
        reconnectPending = null
        log('重连后已重新进入服务器（经代理落到存活后端）')
        resolveReconnect(bot)
        return
      }
      log('已进入服务器，启动场景驱动')
      startScenario(bot)
    })

    // 维护最近消息历史，供 waitForMessage 先扫历史再监听（避免错过早到的控制消息）
    bot.__e2eMessageHistory = []
    bot.on('message', (jsonMessage) => {
      const message = extractMessageText(jsonMessage)
      if (!message) {
        return
      }
      bot.__e2eMessageHistory.push(message)
      if (bot.__e2eMessageHistory.length > 100) {
        bot.__e2eMessageHistory.shift()
      }
      log(`服务器消息: ${message}`)
    })

    bot.on('windowOpen', (window) => {
      log(`窗口打开: title=${normalizeText(window?.title) || '(unknown)'} type=${window?.type || '(unknown)'}`)
    })

    bot.once('kicked', (reason) => {
      const formatted = formatReason(reason)
      // 进服前被踢（常见于代理「无可用后端」）：清理后重试，等后端就绪
      if (!spawned) {
        settledBeforeSpawn = true
        currentBot = null
        scheduleRetry(`kick before spawn: ${formatted}`)
        return
      }
      log(`被服务器踢出: ${formatted}`)
    })

    bot.once('error', (error) => {
      const formatted = error?.stack || error?.message || String(error)
      if (!spawned) {
        settledBeforeSpawn = true
        currentBot = null
        scheduleRetry(`error before spawn: ${formatted}`)
        return
      }
      log(`运行中错误: ${formatted}`)
    })

    bot.once('end', (reason) => {
      const formatted = formatReason(reason)
      currentBot = null
      if (!spawned && !settledBeforeSpawn) {
        scheduleRetry(`end before spawn: ${formatted}`)
        return
      }
      if (!spawned) {
        return
      }
      log(`连接结束: ${formatted}`)
      if (reconnectExpected && !exiting) {
        // 场景期望重连（崩溃接管 / 受控重连）：按解析出的延迟等待后再重连。
        // 延迟自本 end 事件起计——内核侧的客户端重连等待下界（服务端实际离场时长以桩侧
        // 观测为准，见 reconnectOnDisconnect 注释）。
        spawned = false
        const delayMs = reconnectDelayOverrideMs !== null ? reconnectDelayOverrideMs : config.reconnectDelayMs
        reconnectDelayOverrideMs = null
        log(`连接结束，${delayMs}ms 后重连（离场窗口下界，可经 env 或 reconnectOnDisconnect({ delayMs }) 调整）…`)
        setTimeoutImpl(() => {
          if (!exiting) {
            // 重试预算从「真正发起重连」起算，而非从 end 事件起算——离场等待期没有任何
            // 连接尝试，把等待计入预算会让「离场 30s + 连接超时 10s」的配置在第一次探测
            // 失败时直接放弃（elapsed 已含 30s 等待、远超 10s 预算），重试一次都不发生
            startedAt = now()
            waitForServerPort()
          }
        }, delayMs)
        return
      }
      shutdown(0)
    })
  }

  process.on('SIGINT', () => shutdown(0))
  process.on('SIGTERM', () => shutdown(0))

  waitForServerPort()
}

module.exports = { runBot }
