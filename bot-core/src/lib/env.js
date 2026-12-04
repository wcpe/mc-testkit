'use strict'

// 环境变量读取小工具（纯函数，可单测）。
// mc-testkit 约定所有机器人环境变量以 MC_TESTKIT_E2E_ 为前缀（docs/API.md §3.3）。

// 读取去空白后的环境变量；空串 / 未设置返回 null。
function optionalEnv(name) {
  const value = process.env[name]
  return value && value.trim() ? value.trim() : null
}

// 读取字符串环境变量，未设置时回落到默认值。
function envValue(name, defaultValue) {
  return optionalEnv(name) || defaultValue
}

// 读取整数环境变量；未设置或非法整数时回落到默认值。
// 必须整串都是十进制整数：Number.parseInt 会把「30s」静默读成 30，
// 配置者写错单位时系统会按另一个数量级运行而不报错。
function envInt(name, defaultValue) {
  const raw = optionalEnv(name)
  if (!raw) {
    return defaultValue
  }
  const parsed = /^[+-]?\d+$/.test(raw) ? Number.parseInt(raw, 10) : Number.NaN
  return Number.isFinite(parsed) ? parsed : defaultValue
}

module.exports = {
  optionalEnv,
  envValue,
  envInt
}
