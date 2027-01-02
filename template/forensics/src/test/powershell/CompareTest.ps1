#requires -Version 7.2
# 使用同一后端的两份实测报告，反例只操作临时副本。
param(
    [Parameter(Mandatory)][string]$Mcbot,
    [Parameter(Mandatory)][string]$Mineflayer
)

$ErrorActionPreference = 'Stop'
$compare = Join-Path $PSScriptRoot '../../../compare.ps1'
& $compare -Mcbot $Mcbot -Mineflayer $Mineflayer

function Assert-TraceRejected([string]$left, [string]$right, [string]$reason) {
    try {
        & $compare -Mcbot $left -Mineflayer $right
    } catch {
        if (!$_.Exception.Message.Contains($reason)) { throw }
        return
    }
    throw "错误报告未被拦截，预期提示包含 $reason"
}

$native = Get-Content -Raw -LiteralPath $Mcbot -Encoding utf8
$scripted = Get-Content -Raw -LiteralPath $Mineflayer -Encoding utf8
$target = ($scripted | ConvertFrom-StringData)['fixture.target']
$other = if ($target -eq 'paper') { 'folia' } else { 'paper' }
$work = Join-Path $PSScriptRoot '../../../build'
$null = New-Item -ItemType Directory -Force -Path $work
$copy = Join-Path $work ([IO.Path]::GetRandomFileName())
try {
    Assert-TraceRejected $Mineflayer $Mcbot '分别提供'
    Set-Content -LiteralPath $copy -Value $native -Encoding utf8NoBOM
    Assert-TraceRejected $Mcbot $copy '分别提供'
    Set-Content -LiteralPath $copy -Value $scripted.Replace("fixture.target=$target", "fixture.target=$other") -Encoding utf8NoBOM
    Assert-TraceRejected $Mcbot $copy '相同的后端'
    $invalid = $scripted -replace 'connection\.2\.frame\.25\.sha256=[a-f0-9]{64}', ('connection.2.frame.25.sha256=' + ('0' * 64))
    Set-Content -LiteralPath $copy -Value $invalid -Encoding utf8NoBOM
    Assert-TraceRejected $Mcbot $copy 'frame.25.sha256'
} finally {
    if (Test-Path -LiteralPath $copy) { Remove-Item -LiteralPath $copy }
}
Write-Output '已拒绝驱动对调、重复报告、跨后端对照和错误摘要。'
