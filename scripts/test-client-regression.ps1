param(
    [string]$RedisServer = 'redis-server.exe',
    [string]$RedisCli = 'redis-cli.exe'
)
$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent $PSScriptRoot
$serverPath = (Get-Command $RedisServer -ErrorAction Stop).Source
$cliPath = (Get-Command $RedisCli -ErrorAction Stop).Source
# Bind first: never reuse an existing Redis, even when it answers PING.
foreach ($port in @(16379, 16380)) {
    $probe = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, $port)
    try { $probe.Start() } finally { $probe.Stop() }
}
$runDir = Join-Path $repo ('target\client-regression-' + [Guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $runDir -Force | Out-Null
$redisProcess = $null
$databaseMarker = 'isolated-' + [Guid]::NewGuid().ToString('N') + '.rdb'
$javaTmp = Join-Path $repo 'target\jt'
New-Item -ItemType Directory -Path $javaTmp -Force | Out-Null
$savedJavaOptions = $env:JAVA_TOOL_OPTIONS
Push-Location $repo
try {
    $argsText = '--bind 127.0.0.1 --port 16379 --save "" --appendonly no --dbfilename ' + $databaseMarker + ' --dir "' + $runDir + '"'
    $redisProcess = Start-Process -FilePath $serverPath -ArgumentList $argsText -WindowStyle Hidden -PassThru `
        -RedirectStandardOutput (Join-Path $runDir 'redis.stdout.log') `
        -RedirectStandardError (Join-Path $runDir 'redis.stderr.log')
    $ready = $false
    for ($i = 0; $i -lt 40; $i++) {
        if ($redisProcess.HasExited) { throw 'Isolated Redis exited before readiness; inspect run logs.' }
        # Windows Redis ports may expose a POSIX PID different from the Windows PID.
        $marker = & $cliPath --raw -h 127.0.0.1 -p 16379 CONFIG GET dbfilename 2>$null
        if ($LASTEXITCODE -eq 0 -and $marker -contains $databaseMarker -and -not $redisProcess.HasExited) {
            $ready = $true
            break
        }
        Start-Sleep -Milliseconds 250
    }
    if (-not $ready) { throw 'Could not verify ownership of isolated Redis on loopback port 16379.' }
    # Short writable paths avoid Java 21/Netty Windows Unix-domain socket path failures.
    $env:JAVA_TOOL_OPTIONS = ($savedJavaOptions + ' -Djdk.net.unixdomain.tmpdir="' + $javaTmp + '" -Djava.io.tmpdir="' + $javaTmp + '"').Trim()
    & mvn -B -ntp -pl ruoyi-admin -am '-Dtest=TincClient*Test' '-Dsurefire.failIfNoSpecifiedTests=false' `
        '-Dtinclink.test.redis.lettuce=true' "-Dtinclink.test.redis.cli=$cliPath" test
    if ($LASTEXITCODE -ne 0) { throw 'Client regression failed; inspect Maven Surefire reports.' }
    foreach ($suite in @('TincClientSessionStoreLettuceIntegrationTest', 'TincClientSessionStoreRedisIntegrationTest')) {
        $reportPath = Join-Path $repo ('ruoyi-admin\target\surefire-reports\TEST-com.ruoyi.web.controller.system.' + $suite + '.xml')
        [xml]$report = Get-Content -LiteralPath $reportPath -Raw
        if ([int]$report.testsuite.tests -lt 1 -or [int]$report.testsuite.skipped -ne 0 `
                -or [int]$report.testsuite.failures -ne 0 -or [int]$report.testsuite.errors -ne 0) {
            throw ('Real Redis integration did not pass without skips: ' + $suite)
        }
    }
} finally {
    $env:JAVA_TOOL_OPTIONS = $savedJavaOptions
    if ($null -ne $redisProcess -and -not $redisProcess.HasExited) {
        Stop-Process -Id $redisProcess.Id -ErrorAction SilentlyContinue
        $redisProcess.WaitForExit(5000) | Out-Null
    }
    Pop-Location
    Write-Output ('Isolated run logs: ' + $runDir)
}
