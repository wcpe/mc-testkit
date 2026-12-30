$ErrorActionPreference = 'Stop'
$repo = (Resolve-Path "$PSScriptRoot\..\..\..\..").Path
$java17 = $env:MC_TESTKIT_JAVA_HOME_17
$java21 = $env:MC_TESTKIT_JAVA_HOME_21
$foliaJar = $env:MC_TESTKIT_E2E_FOLIA_JAR
$paperJar = $env:MC_TESTKIT_E2E_PAPER_JAR
$foliaApi = $env:MC_TESTKIT_ACTION_API_DIR_FOLIA
$paperApi = $env:MC_TESTKIT_ACTION_API_DIR_PAPER
$mcbot = $env:MCBOT_ACTION_BIN

foreach ($entry in @(
    @('MC_TESTKIT_JAVA_HOME_17', $java17),
    @('MC_TESTKIT_JAVA_HOME_21', $java21),
    @('MC_TESTKIT_E2E_FOLIA_JAR', $foliaJar),
    @('MC_TESTKIT_E2E_PAPER_JAR', $paperJar),
    @('MC_TESTKIT_ACTION_API_DIR_FOLIA', $foliaApi),
    @('MC_TESTKIT_ACTION_API_DIR_PAPER', $paperApi),
    @('MCBOT_ACTION_BIN', $mcbot)
)) {
    if ([string]::IsNullOrWhiteSpace($entry[1]) -or !(Test-Path -LiteralPath $entry[1])) {
        throw "$($entry[0]) 未配置或路径不存在"
    }
}

$work = Join-Path $repo ".tmp\mcbot-actions-$([DateTime]::UtcNow.ToString('yyyyMMddHHmmss'))"
$classes = Join-Path $work 'classes'
New-Item -ItemType Directory -Path $classes -Force | Out-Null

function Build-Probe([string]$target, [string]$apiDir, [string]$javaHome) {
    $output = Join-Path $work "classes-$target"
    New-Item -ItemType Directory -Path $output -Force | Out-Null
    $jars = [IO.Path]::GetFullPath($apiDir) + '\*'
    $sources = @(
        Get-ChildItem -LiteralPath (Join-Path $repo 'harness-core\src\main\java') -Recurse -File -Filter '*.java' |
            ForEach-Object FullName
        (Join-Path $PSScriptRoot 'ActionProbe.java')
    )
    $release = if ($target -eq 'paper') { '21' } else { '17' }
    & (Join-Path $javaHome 'bin\javac.exe') -proc:none --release $release -encoding UTF-8 -cp $jars -d $output @sources
    if ($LASTEXITCODE) { throw "$target Harness 编译失败" }
    Copy-Item -LiteralPath (Join-Path $PSScriptRoot 'plugin.yml') -Destination (Join-Path $output 'plugin.yml')
    $jar = Join-Path $work "action-probe-$target.jar"
    & (Join-Path $javaHome 'bin\jar.exe') cf $jar -C $output .
    if ($LASTEXITCODE) { throw "$target Harness 打包失败" }
    return $jar
}

$foliaProbe = Build-Probe 'folia' $foliaApi $java17
$paperProbe = Build-Probe 'paper' $paperApi $java21

$env:ACTION_E2E_ROOT = $work
$env:ACTION_E2E_FOLIA_JAR = $foliaJar
$env:ACTION_E2E_PAPER_JAR = $paperJar
$env:ACTION_E2E_FOLIA_API = $foliaApi
$env:ACTION_E2E_PAPER_API = $paperApi
$env:ACTION_E2E_FOLIA_PROBE = $foliaProbe
$env:ACTION_E2E_PAPER_PROBE = $paperProbe
$env:ACTION_E2E_MCBOT = $mcbot
$python = (Get-Command python.exe -ErrorAction SilentlyContinue).Source
if (!$python) { $python = (Get-Command py.exe -ErrorAction Stop).Source }
if ((Split-Path $python -Leaf) -eq 'py.exe') {
    & $python -3 -I (Join-Path $PSScriptRoot 'verify-actions.py')
} else {
    & $python -I (Join-Path $PSScriptRoot 'verify-actions.py')
}
if ($LASTEXITCODE) { throw 'chat、look、moveTo 真服验收失败' }
