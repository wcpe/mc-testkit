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
// 时钟与端口都是**运行期可变**探针：clock.advance(ms) 推进受控时钟（内核的 now 读它），
// port.open=false 时端口探测立即发 error 走「端口未就绪」重试路径——两者配合才能钉
// 「离场等待是否挤占重试预算」这类涉及时钟流逝的时序契约。
function startKernelWithFakes({ action = 'quit-reconnect-test', scenarioBody, env = {}, portInitiallyOpen = true }) {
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
  const probeAttempts = []
  // 受控时钟：内核所有 Date.now() 等价物都读它（deps.now 注入）
  const clock = {
    value: 1_000_000,
    now() {
      return this.value
    },
    advance(ms) {
      this.value += ms
    }
  }
  // 端口开关：true 探测即成功（缺省）；false 探测即失败（模拟后端未就绪 / 宕机端口关闭）。
  // 初始值可在启动时指定——内核启动即同步发起首次探测，测试无法赶在那之前翻转它
  const port = { open: portInitiallyOpen }

  const deps = {
    now: () => clock.now(),
    // 端口探测假件：按 port.open 成败。返回带 once/end/destroy 的最小 socket；
    // error 监听挂上就异步触发（对齐真 net.Socket 的异步错误时序）
    createConnection: (options, onConnect) => {
      probeAttempts.push(clock.now())
      const socket = {
        once: (event, handler) => {
          if (event === 'error' && !port.open) {
            setImmediate(() => handler(new Error('connect ECONNREFUSED（假件模拟端口未就绪）')))
          }
          return socket
        },
        end: () => {},
        destroy: () => {}
      }
      if (port.open) {
        setImmediate(onConnect)
      }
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

  return { bots, timers, exits, botOptionsSeen, probeAttempts, clock, port, cleanupEnv, flushTimerMatching }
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

    // 负数 / 小数 / 非数值 / 非有限值，以及超 Node 定时器上限（2^31-1）的值：
    // 小数若静默取整会破坏严格下界；超上限若不拦，Node 会把定时器改按 1ms 排程——重连提前而场景一无所知
    for (const bad of [-1, 30000.5, Number.NaN, '30000', null, 2147483648, Number.MAX_SAFE_INTEGER]) {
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

test('越界 env 重连延迟回落 3000ms 缺省（负数 / 超 Node 定时器上限）', async () => {
  // envStrictInt 只接受整串整数（带单位的「30s」已回落缺省，见 lib.test.js）——负数与超上限值仍能穿过解析，
  // 必须在内核范围校验处拦下：否则 Node 把定时器改按 1ms 排程，崩溃接管的 3s 等待会退化成 1ms 抢重连
  for (const badEnv of ['-1', '2147483648', '99999999999']) {
    let scenarioContext = null
    const probe = startKernelWithFakes({
      scenarioBody: async (context) => {
        scenarioContext = context
      },
      env: { MC_TESTKIT_E2E_BOT_RECONNECT_DELAY_MS: badEnv }
    })
    try {
      await settle()
      const reconnected = scenarioContext.reconnectOnDisconnect()
      probe.bots[0].emit('end', 'test disconnect')
      await settle(2)
      const delay = probe.flushTimerMatching((entry) => entry.ms === 3000)
      assert.equal(delay, 3000, `越界 env=${badEnv} 应回落缺省 3000ms，不得按 1ms 排程`)
      await settle()
      await reconnected
    } finally {
      probe.cleanupEnv()
    }
  }
})

test('边界值合法：delayMs=0 立即重连，delayMs=2147483647 按原值排程', async () => {
  let scenarioContext = null
  const probe = startKernelWithFakes({
    scenarioBody: async (context) => {
      scenarioContext = context
    }
  })
  try {
    await settle()

    // 下界 0：合法（登记即重连，常用于「尽速重连」场景）
    probe.timers.length = 0
    const zeroReconnect = scenarioContext.reconnectOnDisconnect({ delayMs: 0 })
    probe.bots.at(-1).emit('end', 'test disconnect')
    await settle(2)
    const zeroDelay = probe.flushTimerMatching((entry) => entry.ms === 0)
    assert.equal(zeroDelay, 0, 'delayMs=0 是合法下界，应按 0ms 排程')
    await settle()
    await zeroReconnect

    // 上界 2^31-1：Node 定时器能表达的最大值，不得被误判越界
    probe.timers.length = 0
    const maxReconnect = scenarioContext.reconnectOnDisconnect({ delayMs: 2147483647 })
    probe.bots.at(-1).emit('end', 'test disconnect')
    await settle(2)
    const maxDelay = probe.flushTimerMatching((entry) => entry.ms === 2147483647)
    assert.equal(maxDelay, 2147483647, 'delayMs=2^31-1 是合法上界，应按原值排程')
    await settle()
    await maxReconnect
  } finally {
    probe.cleanupEnv()
  }
})

test('离场等待不占重试预算：等待耗尽后首次探测失败仍按完整预算重试', async () => {
  // 回归钉（Devin Review #52 BUG1）：重连分支曾把 startedAt 刷新放在 end 事件——
  // 30s 离场等待全部被计入连接重试预算，等待耗尽后第一次探测失败时
  // elapsed 已含 30s 等待，预算（此例 10s）直接判超时退出，一次重试都不发生。
  // 修复后预算自「真正发起重连」起算：探测失败应按 retryDelayMs 安排重试。
  let scenarioContext = null
  const probe = startKernelWithFakes({
    scenarioBody: async (context) => {
      scenarioContext = context
    },
    env: {
      MC_TESTKIT_E2E_BOT_CONNECT_TIMEOUT_MS: '10000',
      MC_TESTKIT_E2E_BOT_RETRY_DELAY_MS: '2000'
    }
  })
  try {
    // 初始连接成功进服，场景启动
    await settle()
    assert.ok(probe.bots[0], '首个 bot 应已进服')

    // 登记 30s 离场窗口后 quit 离场；离场期间后端还不可连（端口关闭）
    const reconnected = scenarioContext.reconnectOnDisconnect({ delayMs: 30000 })
    probe.bots[0].emit('end', 'quit')
    await settle(2)
    probe.port.open = false
    // 时钟先推进 30s（模拟离场等待真实流逝），再触发重连定时器——若预算仍以 end 事件
    // 起算，此刻 elapsed=30000 已超 10s 预算，修复后预算自定时器触发时刻起算、elapsed=0
    probe.clock.advance(30000)
    const reconnectDelay = probe.flushTimerMatching((entry) => entry.ms === 30000)
    assert.equal(reconnectDelay, 30000, '应先按 30s 离场窗口排程重连定时器')

    // 重连探测失败（后端尚未就绪）——修复后预算自此刻起算，
    // 必须安排 2000ms 重试，而不是判超时退出
    await settle(4)
    assert.equal(probe.bots.length, 1, '探测失败时不应创建新 bot')
    assert.deepEqual(probe.exits, [], '离场等待不得挤占重试预算：探测失败时不应退出')
    // 重试时端口已恢复：按正常链路重连成功，场景拿回新 bot
    probe.port.open = true
    const retryDelay = probe.flushTimerMatching((entry) => entry.ms === 2000)
    assert.equal(retryDelay, 2000, '重连探测失败应按 retryDelayMs 安排重试（预算自发起重连起算）')
    await settle(6)
    const rejoinedBot = await reconnected
    assert.ok(rejoinedBot, '重试应最终重连成功')
    assert.equal(probe.bots.length, 2, '重连应创建第二个 bot')
  } finally {
    probe.cleanupEnv()
  }
})

test('初始连接预算不受影响：进服前探测失败仍按 connectTimeoutMs 判超时', async () => {
  // 与上一条对称的负控：把预算刷新从 end 事件移入重连回调，不得顺手改掉
  // 「初次登录】的预算语义——初始阶段持续探测失败超过 connectTimeoutMs 仍应退出
  let scenarioContext = null
  const probe = startKernelWithFakes({
    scenarioBody: async (context) => {
      scenarioContext = context
    },
    env: {
      MC_TESTKIT_E2E_BOT_CONNECT_TIMEOUT_MS: '10000',
      MC_TESTKIT_E2E_BOT_RETRY_DELAY_MS: '2000'
    },
    portInitiallyOpen: false
  })
  try {
    // 首次探测失败 → 排程 2000ms 重试（此刻 elapsed=0）
    await settle(4)
    assert.equal(probe.flushTimerMatching((entry) => entry.ms === 2000), 2000, '首次探测失败应排程重试')
    // 时钟推进越过 10s 预算后再失败一次 → 判超时退出，不再重试
    probe.clock.advance(11000)
    await settle(4)
    assert.deepEqual(probe.exits, [1], '初始连接超过 connectTimeoutMs 应退出（预算语义不变）')
    assert.equal(scenarioContext, null, '初始连接失败时场景不应启动')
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
