# 오일러 노트(노트북) 설치: Python 패키지, 창 프로그램(EulerNote.exe), 바탕화면·시작 메뉴 바로 가기.
# 설치.cmd를 두 번 클릭하면 이것이 돌아간다. 다시 실행해도 괜찮다(새 버전으로 바꿀 때도 같은 방법).
$ErrorActionPreference = 'Continue'      # (what the programs it runs say on stderr is not an error by itself: their exit codes are looked at)
$root = $PSScriptRoot
function Bad($t) { Write-Host $t -ForegroundColor Red }

Write-Host '오일러 노트 설치를 시작해요.'
Write-Host ''

# ---- 1. Python 3.10 이상 (가장 새 것) ----
function Get-PyVersion($exe) {
    try {
        $out = & $exe -c "import sys; print('%d.%d' % sys.version_info[:2]); print(sys.executable)" 2>$null
        if ($LASTEXITCODE -eq 0 -and $out.Count -ge 2) { return [pscustomobject]@{ V = [version]$out[0].Trim(); Exe = $out[1].Trim() } }
    } catch { }
    return $null
}
$cands = @()
$cands += Get-Command python.exe -All -ErrorAction SilentlyContinue | Where-Object { $_.Source -notmatch 'WindowsApps' } | ForEach-Object { $_.Source }
foreach ($base in (Join-Path $env:LOCALAPPDATA 'Programs\Python'), $env:ProgramFiles) {
    if ($base -and (Test-Path $base)) { $cands += Get-ChildItem $base -Directory -Filter 'Python3*' | ForEach-Object { Join-Path $_.FullName 'python.exe' } | Where-Object { Test-Path $_ } }
}
if (Get-Command py.exe -ErrorAction SilentlyContinue) {
    $cands += (& py.exe -0p 2>$null) | ForEach-Object { if ($_ -match '([A-Za-z]:\\.*python\.exe)\s*$') { $Matches[1] } }
}
$py = $cands | Where-Object { $_ } | Select-Object -Unique | ForEach-Object { Get-PyVersion $_ } | Where-Object { $_ -and $_.V -ge [version]'3.10' } |
    Sort-Object V -Descending | Select-Object -First 1
if (-not $py) {
    Bad 'Python 3.10 이상이 필요해요.'
    Write-Host 'https://www.python.org/downloads/ 에서 Python을 설치한 뒤(설치 첫 화면에서 "Add python.exe to PATH"를 켜 주세요) 다시 실행해 주세요.'
    exit 1
}
Write-Host "Python $($py.V): $($py.Exe)"

# ---- 2. 패키지 ----
Write-Host ''
Write-Host '필요한 패키지를 설치하는 중... (몇 분 걸릴 수 있어요)'
& $py.Exe -m pip --version *> $null
if ($LASTEXITCODE -ne 0) { & $py.Exe -m ensurepip --upgrade }
& $py.Exe -m pip install --disable-pip-version-check -r (Join-Path $root 'requirements.txt')
if ($LASTEXITCODE -ne 0) { Bad '패키지를 설치하지 못했어요. 인터넷 연결을 확인하고 다시 실행해 주세요.'; exit 1 }

# ---- 3. 창 프로그램 ----
$app = Join-Path $root 'app'
$exe = Join-Path $app 'EulerNote.exe'
if (-not (Test-Path $exe) -or (Get-Item (Join-Path $app 'EulerNote.cs')).LastWriteTime -gt (Get-Item $exe).LastWriteTime) {
    Write-Host ''
    Write-Host '창 프로그램(EulerNote.exe)을 만드는 중...'
    Push-Location $app
    try { & (Join-Path $app 'build.ps1') } finally { Pop-Location }
    if (-not (Test-Path $exe)) { Bad '창 프로그램을 만들지 못했어요.'; exit 1 }
}
# 창이 호스트를 띄울 Python: 패키지를 설치한 그 Python
$pyw = Join-Path (Split-Path $py.Exe) 'pythonw.exe'
if (-not (Test-Path $pyw)) { $pyw = $py.Exe }
[IO.File]::WriteAllText((Join-Path $app 'python.txt'), $pyw, (New-Object Text.UTF8Encoding $false))

# ---- 4. WebView2 런타임 (Windows 11에는 들어 있어요) ----
$wv = 'SOFTWARE\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}'
$has = foreach ($k in "HKLM:\SOFTWARE\WOW6432Node\Microsoft\EdgeUpdate\Clients\{F3017226-FE2A-4295-8BDF-00C3A9A7E4C5}", "HKLM:\$wv", "HKCU:\$wv") {
    $p = (Get-ItemProperty $k -ErrorAction SilentlyContinue).pv; if ($p -and $p -ne '0.0.0.0') { $p }
}
if (-not $has) {
    Write-Host ''
    Bad 'Microsoft Edge WebView2 런타임이 없어요. 아래에서 "Evergreen Bootstrapper"를 받아 설치해 주세요.'
    Write-Host 'https://developer.microsoft.com/microsoft-edge/webview2/'
}

# ---- 5. 바로 가기 ----
Write-Host ''
Write-Host '바탕화면과 시작 메뉴에 바로 가기를 만드는 중...'
& (Join-Path $app 'shortcut.ps1') | Out-Null

Write-Host ''
Write-Host '설치를 마쳤어요.' -ForegroundColor Green
Write-Host '바탕화면의 "오일러 노트"를 열고, 서재 왼쪽 아래 톱니바퀴(설정) → 태블릿 연결에서 태블릿에 적을 주소와 연결 키를 확인하세요.'
$adb = (Get-Command adb.exe -ErrorAction SilentlyContinue) -or (Test-Path (Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe')) -or (Test-Path (Join-Path $root 'host\platform-tools\adb.exe'))
if (-not $adb) {
    Write-Host '(USB 케이블로 연결하려면 Android SDK Platform-Tools가 필요해요. 같은 Wi-Fi로 연결할 때는 없어도 돼요.)'
}
