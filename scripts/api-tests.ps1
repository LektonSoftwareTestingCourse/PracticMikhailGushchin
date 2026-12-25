#Requires -Version 7.4
param([switch]$Keep, [switch]$Defects, [switch]$VerifyKnownDefects, [string]$Test = '*Test')
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
Set-Location "$PSScriptRoot/.."
if ($VerifyKnownDefects -and (!$Defects -or $Test -ne '*Test')) {
    throw 'VerifyKnownDefects requires the complete defect suite.'
}

function Assert-KnownDefects([datetime]$started) {
    $path = 'services/api-tests/target/surefire-reports/TEST-api.DefectTest.xml'
    if (!(Test-Path -LiteralPath $path)) {
        throw 'Expected a completed, failing defect run and its Surefire report.'
    }
    if ((Get-Item -LiteralPath $path).LastWriteTimeUtc -lt $started) {
        throw 'The defect report is stale.'
    }
    [xml] $report = Get-Content -Raw -LiteralPath $path
    $cases = @($report.testsuite.testcase)
    $expected = @(
        'dateMessage', 'limitOrder', 'amountRequired', 'defaultCurrency',
        'terminalWithoutTps', 'priority', 'holderLength', 'simulatorStatus',
        'start', 'patchStatus', 'expiryFormat', 'cardPageSize', 'merchants',
        'rollbackReleasesLimit', 'cmsFailure', 'responseMti', 'validationMessage',
        'rollbackAmount', 'fractionalAmount'
    )
    $expected += 1..4 | ForEach-Object { "cardParameter(String, String)[$_]" }
    $expected += 1..10 | ForEach-Object { "gatewayField(String, String)[$_]" }
    if ($cases.Count -ne $expected.Count -or
        @(Compare-Object $expected @($cases | ForEach-Object { $_.name })).Count -ne 0) {
        throw 'The known-defect cases are missing or have changed.'
    }
    foreach ($case in $cases) {
        if ($case.failure.type -ne 'java.lang.AssertionError' -or
            $case.failure.InnerText -match 'api\.support\.Data\.(card|store)\(' -or
            $null -ne $case.error -or $null -ne $case.skipped) {
            throw "Unexpected result for $($case.name); inspect the Surefire report."
        }
        $message = $case.failure.message -replace '\s+', ' '
        if ($case.name -eq 'responseMti' -and
            $message.Trim() -ne "1 expectation failed. JSON path mti doesn't match. Expected: 0110 Actual: 0100") {
            throw 'Expected an approved authorization with MTI 0100 instead of 0110.'
        }
        if ($case.name -eq 'rollbackReleasesLimit' -and
            $message.Trim() -ne 'Authorization after rollback Expected: <200> but: was <400>') {
            throw 'Expected a limit decline (61) on the payment after rollback.'
        }
    }
    Write-Host "Confirmed $($cases.Count) known contract assertion failures."
}

$apps = 'gateway','card-management','switch','authorization','merchant-acquirer','terminal-simulator','transaction-logger','bin-lookup'
mvn -B -ntp -f services/pom.xml "-P$($apps -join ',')" package -DskipTests

# Reuse service URLs, health checks and dependencies without sharing names, volumes or host ports.
$project = "lr5-$(Get-Random -Minimum 100000 -Maximum 999999)"
$config = docker compose --env-file .env.example -p $project config --format json | ConvertFrom-Json -AsHashtable
$stack = "services/api-tests/target/$project.json"
New-Item -ItemType Directory -Force services/api-tests/target | Out-Null
foreach ($name in @($config.services.Keys)) {
    $service = $config.services[$name]
    $service.Remove('container_name')
    $service.Remove('restart')
    if ($name -in 'postgres','rabbitmq') {
        $service.Remove('ports')
    } elseif ($name -in $apps) {
        $service.Remove('build')
        $service.image = 'eclipse-temurin:21-jre-alpine'
        $jar = Get-Item "services/$name/target/$name-*.jar"
        $service.volumes = @("$($jar.FullName):/app.jar:ro")
        $service.command = @('java','-XX:ActiveProcessorCount=2','-Xmx320m','-jar','/app.jar')
        $service.ports = @("127.0.0.1:1$($service.ports[0].published):8080")
        $service.healthcheck.interval = '3s'
        $service.healthcheck.retries = 60
    } else {
        $config.services.Remove($name)
    }
}
$config.networks.'smp-network'.Remove('ipam')
# A second real Gateway isolates rate limiting and unavailable downstreams.
$offline = $config.services.gateway | ConvertTo-Json -Depth 12 | ConvertFrom-Json -AsHashtable
$offline.ports = @('127.0.0.1:18090:8080')
$offline.environment.TRANSACTIONS_RATE_LIMIT_CAPACITY = '1'
$offline.environment.TRANSACTIONS_RATE_LIMIT_REFILL_PER_SECOND = '1'
foreach ($key in @($offline.environment.Keys)) {
    if ($key.EndsWith('_URL')) { $offline.environment[$key] = 'http://localhost:9999' }
}
$offline.healthcheck.test = @('CMD','wget','-qO-','http://localhost:8080/actuator/health')
$config.services['offline'] = $offline
# A refused CMS connection exercises Authorization without interrupting other services.
$auth = $config.services.authorization | ConvertTo-Json -Depth 12 | ConvertFrom-Json -AsHashtable
$auth.environment.CARD_MGMT_URL = 'http://localhost:9999'
$auth.ports = @('127.0.0.1:18183:8080')
$auth.depends_on = @{ authorization = @{ condition = 'service_healthy' } }
$auth.healthcheck.test = $offline.healthcheck.test
$config.services['auth-offline'] = $auth
$config | ConvertTo-Json -Depth 20 | Set-Content $stack
try {
    Write-Host "Compose file: $stack"
    docker compose -f $stack up -d --wait --wait-timeout 360
    $options = @("-Dtest=$Test", "-Dstack=$((Resolve-Path $stack).Path)")
    if ($Defects) { $options += '-Dgroups=defect','-DexcludedGroups=none' }
    if ($VerifyKnownDefects) {
        $started = [DateTime]::UtcNow
        $PSNativeCommandUseErrorActionPreference = $false
        try {
            mvn -B -ntp -f services/pom.xml -Papi-tests test @options
            if ($LASTEXITCODE -eq 0) {
                throw 'Expected failures disappeared. Update the defect classification.'
            }
        } finally {
            $PSNativeCommandUseErrorActionPreference = $true
        }
        Assert-KnownDefects $started
    } else {
        mvn -B -ntp -f services/pom.xml -Papi-tests test @options
    }
} finally {
    if (!$Keep) {
        docker compose -f $stack down -v --timeout 3
        Remove-Item -LiteralPath $stack
    }
}
