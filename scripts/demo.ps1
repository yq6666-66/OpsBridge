param([switch]$Rebuild, [switch]$LocalAI, [int]$Port=18080,[switch]$V3)
$ErrorActionPreference='Stop'
$homeDir=Join-Path $env:LOCALAPPDATA 'OpsBridge'
if(Test-Path (Join-Path $homeDir 'jdk/bin/java.exe')){
    $env:JAVA_HOME=Join-Path $homeDir 'jdk'
    $env:Path="$env:JAVA_HOME\bin;$env:Path"
}
function Invoke-OpsCommand {
    param([string]$Program, [string[]]$Arguments)
    & $Program @Arguments
    if($LASTEXITCODE -ne 0){throw "$Program failed ($LASTEXITCODE)"}
}
Push-Location (Join-Path $PSScriptRoot '..')
try {
    if(!(Test-Path deploy/.env)){
        $config=Join-Path $PWD 'deploy/.env'
        [IO.File]::WriteAllLines($config,@("OPS_DB_PASSWORD=$([Guid]::NewGuid().ToString('N'))","OPS_ROOT_PASSWORD=$([Guid]::NewGuid().ToString('N'))"))
    }
    $env:OPS_DB_PASSWORD=((Get-Content deploy/.env | Where-Object {$_ -match '^OPS_DB_PASSWORD='}) -split '=',2)[1]
    if(!$env:OPS_DB_PASSWORD){throw 'Missing OPS_DB_PASSWORD'}
    Invoke-OpsCommand docker @('compose','-f','deploy/compose.yaml','up','-d','--wait')
    $jar='server/target/opsbridge-1.0.0-SNAPSHOT.jar'
    if($V3 -and !$Rebuild){
        $jar='runtime/v3rc.jar'
        if(Test-Path $jar){
            $sha=[Security.Cryptography.SHA256]::Create()
            $stream=[IO.File]::OpenRead((Join-Path $PWD $jar))
            try {$digest=[BitConverter]::ToString($sha.ComputeHash($stream)).Replace('-','')}
            finally {$stream.Dispose();$sha.Dispose()}
            if($digest -ne '631F9D832335E0B9A756CC2E5D7F8BE7DAAA13D3734F3C81822ECD0F7EE46CA4'){throw 'Candidate JAR mismatch. Run demo-v3.cmd -Rebuild from source.'}
        } else {$Rebuild=$true}
    }
    if($Rebuild -or !(Test-Path $jar)){
        $jar='server/target/opsbridge-1.0.0-SNAPSHOT.jar'
        Push-Location web
        try {
            Invoke-OpsCommand pnpm.cmd @('install','--frozen-lockfile')
            Invoke-OpsCommand pnpm.cmd @('build')
        } finally {Pop-Location}
        Push-Location server
        try {Invoke-OpsCommand .\mvnw.cmd @('-B','-ntp','-Pwith-web','clean','package')}
        finally {Pop-Location}
    }
    $database=if($V3){'opsbridge_v3_demo'}else{'opsbridge_enterprise'}
    @"
CREATE DATABASE IF NOT EXISTS $database CHARACTER SET utf8mb4;
GRANT ALL PRIVILEGES ON $database.* TO 'opsbridge'@'%';
"@ | docker compose -f deploy/compose.yaml exec -T mysql sh -c 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot'
    if($LASTEXITCODE){ throw 'Unable to prepare the isolated local demo database' }
    $env:OPS_DATABASE=$database
    $env:OPS_SEED='true'
    $env:OPS_DEMO='true'
    if($LocalAI){
        Invoke-OpsCommand docker @('compose','-f','deploy/ai.yaml','up','-d')
        Invoke-OpsCommand docker @('compose','-f','deploy/ai.yaml','exec','-T','ollama','ollama','pull','qwen2.5:0.5b')
        try {
            # Loading can exceed the interactive request deadline on a cold CPU.
            $warm=Invoke-RestMethod -Method Post -Uri 'http://127.0.0.1:11434/api/generate' -ContentType 'application/json' -Body '{"model":"qwen2.5:0.5b","stream":false,"keep_alive":"15m"}' -TimeoutSec 90
            if(!$warm.done){throw 'Model did not load'}
        } catch {
            Write-Warning 'Local model not ready. Manual lookup is still available.'
        }
        $env:OPS_AI_ENABLED='true'
    }
    $env:OPS_PORT="$Port"
    Write-Host "OpsBridge local demo: http://127.0.0.1:$Port/"
    Invoke-OpsCommand java @('-Xmx512m','-jar',$jar)
} finally {Pop-Location}
