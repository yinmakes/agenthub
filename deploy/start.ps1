$ErrorActionPreference = 'Stop'
$maven = 'D:\dev\apache-maven-3.9.16\bin\mvn.cmd'
$settings = 'D:\dev\apache-maven-3.9.16\conf\settings.xml'
$repository = 'D:\dev\maven-repository'
$env:JAVA_HOME = 'D:\dev\jdk21\jdk-21.0.12.1'
Push-Location -LiteralPath (Split-Path -Parent $PSScriptRoot)
try {
    & $maven -B -ntp -s $settings "-Dmaven.repo.local=$repository" package
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    $local = Join-Path $PSScriptRoot 'application-local.yml'
    $config = if (Test-Path -LiteralPath $local) { @("--spring.config.additional-location=file:$local") } else { @() }
    & "$env:JAVA_HOME\bin\java.exe" -jar 'agenthub-server\target\agenthub-server-0.1.0-SNAPSHOT.jar' @config
    exit $LASTEXITCODE
} finally {
    Pop-Location
}
