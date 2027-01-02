#requires -Version 7.2
# 只核对两份独立的观察端结果。该脚本不写入或修改业务结论。
param(
    [Parameter(Mandatory)][string]$Mcbot,
    [Parameter(Mandatory)][string]$Mineflayer
)

$ErrorActionPreference = 'Stop'

function Read-TraceReceipt([string]$path) {
    $values = Get-Content -Raw -Encoding utf8 -LiteralPath $path | ConvertFrom-StringData
    if ($values.status -cne 'PASS' -or $values.completedConnections -ne '2' -or
        $values['connection.1.count'] -ne '1' -or $values['connection.2.count'] -ne '25') {
        throw '需要两轮采集完整且由观察端判定通过的结果'
    }
    if (@($values.Keys | Where-Object { $_ -like 'connection.*' }).Count -ne 80) {
        throw '缺少采集字段或存在额外帧'
    }
    return $values
}

if ((Resolve-Path -LiteralPath $Mcbot).Path -eq (Resolve-Path -LiteralPath $Mineflayer).Path) {
    throw '两次运行必须保留各自的结果文件'
}
$left = Read-TraceReceipt $Mcbot
$right = Read-TraceReceipt $Mineflayer
if ($left['fixture.runtime'] -cne 'mcbot' -or $right['fixture.runtime'] -cne 'mineflayer') {
    throw '请分别提供 mcbot 和 Mineflayer 运行生成的结果'
}
if ($left['fixture.target'] -cnotin @('paper', 'folia') -or $left['fixture.target'] -cne $right['fixture.target']) {
    throw '两份结果必须来自相同的后端配置'
}
$sha = [System.Security.Cryptography.SHA256]::Create()
try {
    foreach ($round in 1, 2) {
        $count = if ($round -eq 1) { 1 } else { 25 }
        foreach ($number in 1..$count) {
            $prefix = "connection.$round.frame.$number"
            if ($round -eq 1) {
                $sample = [byte[]]@(1)
            } elseif ($number -eq 25) {
                $sample = [byte[]](@(0x5a) * 24576)
            } else {
                $sample = [byte[]](@($number - 1) * 1024)
            }
            $digest = [Convert]::ToHexString($sha.ComputeHash($sample)).ToLowerInvariant()
            $expected = @{ channel = 'serverprobe:test'; bytes = [string]$sample.Length; sha256 = $digest }
            foreach ($field in $expected.Keys) {
                $key = "$prefix.$field"
                if ($left[$key] -cne $expected[$field] -or $right[$key] -cne $expected[$field]) {
                    throw "两份采集结果中至少一份的 $key 与测试样本不符"
                }
            }
        }
    }
} finally {
    $sha.Dispose()
}
Write-Output '两份服务端结果一致，已独立核对两条连接上共 26 帧的频道、长度、顺序和完整 SHA-256。'
