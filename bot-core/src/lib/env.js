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
// 保留 parseInt 的既有兼容语义：既有端口 / 超时覆盖可能由外部脚本序列化成「25566.0」。
function envInt(name, defaultValue) {
  const raw = optionalEnv(name)
  if (!raw) {
    return defaultValue
  }
  const parsed = Number.parseInt(raw, 10)
  return Number.isFinite(parsed) ? parsed : defaultValue
}

// 读取严格整数环境变量：必须整串都是十进制整数。
// 用于「严格下界」类新契约，避免 30s 被静默读成 30 或 30000.5 被截断。
function envStrictInt(name, defaultValue) {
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
  envInt,
  envStrictInt
}
