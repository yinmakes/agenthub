$ErrorActionPreference = 'Stop'

$maven = if ($env:AGENTHUB_MAVEN) {
    $env:AGENTHUB_MAVEN
} elseif ($env:MAVEN_HOME) {
    Join-Path $env:MAVEN_HOME 'bin\mvn.cmd'
} else {
    $cmd = Get-Command mvn.cmd, mvn -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $cmd) { throw '未找到 Maven（请安装 Maven 3.9+ 或设置 MAVEN_HOME / AGENTHUB_MAVEN）' }
    $cmd.Source
}

$java = if ($env:JAVA_HOME) {
    Join-Path $env:JAVA_HOME 'bin\java.exe'
} else {
    $cmd = Get-Command java.exe, java -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $cmd) { throw '未找到 Java（请安装 JDK 21 或设置 JAVA_HOME）' }
    $cmd.Source
}

$mavenArgs = @('-B', '-ntp')
if ($env:AGENTHUB_MAVEN_ARGS) {
    $mavenArgs += ($env:AGENTHUB_MAVEN_ARGS -split '\s+' | Where-Object { $_ })
}
$mavenArgs += 'package'

Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    & $maven @mavenArgs
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $local = Join-Path $PSScriptRoot 'application-local.yml'
    $config = if (Test-Path -LiteralPath $local) { @("--spring.config.additional-location=file:$local") } else { @() }
    $jar = Get-ChildItem -LiteralPath 'agenthub-server\target' -Filter 'agenthub-server-*.jar' |
        Where-Object { $_.Name -notlike '*.original' } |
        Sort-Object LastWriteTime -Descending |
        Select-Object -First 1
    if (-not $jar) { throw '未找到可运行 JAR（agenthub-server\target\agenthub-server-*.jar）' }
    & $java -jar $jar.FullName @config
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
