'use strict'

// 内核断线重连单元测试（node:test，注入假件，不打网络、不起真服）。
//
// 钉住「断线 → 按解析出的延迟 → 重连」的时序契约：
// - 缺省 3000ms（向后兼容崩溃接管既有行为）；
// - MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS 契约 env 覆盖缺省；
// - reconnectOnDisconnect({ delayMs }) 逐次覆盖 env/缺省，且只生效一次；
// - 同身份重进：两次 createBot 收到的用户名完全一致（离线模式同用户名即同 UUID）。

const test = require('node:test')
const assert = require('node:assert/strict')
const { EventEmitter } = require('node:events')

const { runBot } = require('../src/kernel')

// 假 mineflayer bot：EventEmitter + quit/removeAllListeners 之外不模拟任何协议行为。
// quit() 只是记录——是否触发 end 由测试驱动（与真服断开方向一致：end 由服务端/对端关闭引起）。
function makeFakeBot() {
  const emitter = new EventEmitter()
  emitter.quitCalls = []
  emitter.quit = (reason) => emitter.quitCalls.push(reason)
  return emitter
}

// 组装一组注入假件并启动内核；返回测试探针（bots 序列、定时器捕获表、手动推进函数）。
// envOverrides 在启动前写入 process.env、结束后由调用方清理（见 withEnv 包装）。
function startKernelWithFakes({ action = 'quit-reconnect-test', scenarioBody, env = {} }) {
  const savedEnv = {}
  for (const [key, value] of Object.entries(env)) {
    savedEnv[key] = process.env[key]
    process.env[key] = value
  }
  process.env.MC_TESTKIT_E2E_BOT_ACTION = action

  const bots = []
  const timers = []
  const exits = []
  const botOptionsSeen = []

  const deps = {
    // 端口探测假件：立即回调成功（端口开放），返回一个带 once/end/destroy 的最小 socket
    createConnection: (options, onConnect) => {
      const socket = {
        once: () => socket,
        end: () => {},
        destroy: () => {}
      }
      setImmediate(onConnect)
      return socket
    },
    createBot: (options) => {
      botOptionsSeen.push({ ...options })
      const bot = makeFakeBot()
      bots.push(bot)
      // 真 mineflayer 的 login/spawn 异步到来；假件同样异步，避免内核还没挂完监听就发事件
      setImmediate(() => {
        bot.emit('login')
        bot.emit('spawn')
      })
      return bot
    },
    // 定时器捕获：不真等，由测试手动 flush（钉延迟数值而非测墙钟，杜绝 CI 抖动）
    setTimeout: (fn, ms) => {
      const entry = { fn, ms }
      timers.push(entry)
      return entry
    },
    clearTimeout: (entry) => {
      const index = timers.indexOf(entry)
      if (index >= 0) {
        timers.splice(index, 1)
      }
    },
    exitProcess: (code) => exits.push(code)
  }

  runBot({
    scenarios: {
      [action]: scenarioBody
    },
    deps
  })

  function cleanupEnv() {
    for (const [key, value] of Object.entries(savedEnv)) {
      if (value === undefined) {
        delete process.env[key]
      } else {
        process.env[key] = value
      }
    }
    delete process.env.MC_TESTKIT_E2E_BOT_ACTION
  }

  // 推进 type 类型的首个待决定时器（按捕获顺序），返回其延迟；没有则返回 null
  function flushTimerMatching(predicate) {
    const index = timers.findIndex(predicate)
    if (index < 0) {
      return null
    }
    const [entry] = timers.splice(index, 1)
    entry.fn()
    return entry.ms
  }

  return { bots, timers, exits, botOptionsSeen, cleanupEnv, flushTimerMatching }
}

// 等内核异步完成「端口探测 → createBot → spawn → 场景启动」链路（各步都是 setImmediate）
async function settle(turns = 8) {
  for (let i = 0; i < turns; i += 1) {
    await new Promise((resolve) => setImmediate(resolve))
  }
}

test('缺省重连延迟为 3000ms（向后兼容崩溃接管）', async () => {
  let scenarioContext = null
  const probe = startKernelWithFakes({
    scenarioBody: async (context) => {
      scenarioContext = context
    }
  })
  try {
    await settle()
    assert.ok(scenarioContext, '场景应已启动')
    const firstBot = probe.bots[0]
    assert.ok(firstBot, '首个 bot 应已创建')

    // 场景登记重连（不带参数）→ 模拟服务端断开
    const reconnected = scenarioContext.reconnectOnDisconnect()
    firstBot.emit('end', 'test disconnect')
    await settle(2)

    // 钉：应捕获到一个 3000ms 的重连定时器（缺省值）
    const delay = probe.flushTimerMatching((entry) => entry.ms === 3000)
    assert.equal(delay, 3000, '缺省重连延迟应为 3000ms')
    await settle()

    // 重连后 spawn 已发出（假件创建时自动 emit）：promise 应以新 bot resolve
    const secondBot = await Promise.race([
      reconnected,
      new Promise((_, reject) => setImmediate(() => reject(new Error('重连 promise 未及时 resolve'))))
    ])
    assert.ok(secondBot, '重连后应拿到新 bot')
    assert.notEqual(secondBot, firstBot, '重连应是新 bot 实例')
    assert.equal(probe.bots.length, 2, '应恰好创建两个 bot')
  } finally {
    probe.cleanupEnv()
  }
})

test('契约 env MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS 覆盖缺省延迟', async () => {
  let scenarioContext = null
  const probe = startKernelWithFakes({
    scenarioBody: async (context) => {
      scenarioContext = context
    },
    env: { MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS: '7000' }
  })
  try {
    await settle()
    const reconnected = scenarioContext.reconnectOnDisconnect()
    probe.bots[0].emit('end', 'test disconnect')
    await settle(2)

    const delay = probe.flushTimerMatching((entry) => entry.ms === 7000)
    assert.equal(delay, 7000, 'env 覆盖后重连延迟应为 7000ms')
    assert.ok(!probe.timers.some((entry) => entry.ms === 3000), '不应再使用缺省 3000ms')
    await settle()
    await reconnected
  } finally {
    probe.cleanupEnv()
  }
})

test('reconnectOnDisconnect({ delayMs }) 逐次覆盖 env，支撑「离场 ≥30s」会话验收', async () => {
  let scenarioContext = null
  const probe = startKernelWithFakes({
    scenarioBody: async (context) => {
      scenarioContext = context
    },
    env: { MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS: '7000' }
  })
  try {
    await settle()

    // 会话状态机验收的写法：quit 后等满 30s 再重连（离场窗口下界自 end 事件起计）
    const reconnected = scenarioContext.reconnectOnDisconnect({ delayMs: 30000 })
    probe.bots[0].quit('quit-reconnect 场景：玩家离场')
    probe.bots[0].emit('end', 'quit')
    await settle(2)

    // 钉：逐次覆盖压过 env 的 7000ms
    const delay = probe.flushTimerMatching((entry) => entry.ms === 30000)
    assert.equal(delay, 30000, '逐次 delayMs 应压过 env 覆盖')
    assert.ok(!probe.timers.some((entry) => entry.ms === 7000), '不应回落到 env 值')
    await settle()
    const secondBot = await reconnected
    assert.ok(secondBot, '重连后应拿到新 bot')

    // 同身份钉：两次 createBot 用户名一致（离线模式 UUID 按用户名派生，同名即同 UUID）
    assert.equal(probe.botOptionsSeen.length, 2)
    assert.equal(probe.botOptionsSeen[0].username, probe.botOptionsSeen[1].username, '重连须同用户名（同身份）')

    // 覆盖只生效一次：第二次登记不带参数，应回到 env 的 7000ms
    const secondReconnect = scenarioContext.reconnectOnDisconnect()
    secondBot.emit('end', 'second disconnect')
    await settle(2)
    const secondDelay = probe.flushTimerMatching((entry) => entry.ms === 7000)
    assert.equal(secondDelay, 7000, '一次性覆盖用尽后应回到 env 值')
    await settle()
    await secondReconnect
  } finally {
    probe.cleanupEnv()
  }
})

test('非法 delayMs 视为未指定，回落 env/缺省', async () => {
  let scenarioContext = null
  const probe = startKernelWithFakes({
    scenarioBody: async (context) => {
      scenarioContext = context
    }
  })
  try {
    await settle()

    for (const bad of [-1, Number.NaN, '30000', null]) {
      probe.timers.length = 0
      const reconnected = scenarioContext.reconnectOnDisconnect({ delayMs: bad })
      const bot = probe.bots.at(-1)
      bot.emit('end', 'test disconnect')
      await settle(2)
      const delay = probe.flushTimerMatching((entry) => entry.ms === 3000)
      assert.equal(delay, 3000, `非法 delayMs=${String(bad)} 应回落缺省 3000ms`)
      await settle()
      await reconnected
    }
  } finally {
    probe.cleanupEnv()
  }
})

test('未登记 reconnectOnDisconnect 时断线直接收尾，不重连', async () => {
  let scenarioContext = null
  const probe = startKernelWithFakes({
    scenarioBody: async (context) => {
      scenarioContext = context
    }
  })
  try {
    await settle()
    probe.bots[0].emit('end', 'server closing')
    await settle(2)
    assert.equal(probe.bots.length, 1, '未登记重连时不应创建新 bot')
    // 收尾走 50ms 延迟退出定时器
    const shutdownDelay = probe.flushTimerMatching((entry) => entry.ms === 50)
    assert.equal(shutdownDelay, 50, '未登记重连的断线应走收尾路径')
    assert.deepEqual(probe.exits, [0], '正常收尾退出码应为 0')
  } finally {
    probe.cleanupEnv()
  }
})
