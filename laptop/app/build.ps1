# EulerNote.exe 만들기 (build.cmd가 부른다). Windows에 들어 있는 .NET Framework의 C# 컴파일러만 쓴다.
# WebView2 구성 요소(DLL 3개)가 이 폴더에 없으면 nuget.org에서 Microsoft.Web.WebView2 패키지를 한 번 받아 꺼낸다.
$ErrorActionPreference = 'Stop'
Set-Location $PSScriptRoot

$csc = Join-Path $env:WINDIR 'Microsoft.NET\Framework64\v4.0.30319\csc.exe'
if (-not (Test-Path $csc)) {
    Write-Host "C# 컴파일러를 찾지 못했어요: $csc" -ForegroundColor Red
    Write-Host '.NET Framework 4.8이 필요해요: https://dotnet.microsoft.com/download/dotnet-framework/net48'
    exit 1
}

$dlls = 'Microsoft.Web.WebView2.Core.dll', 'Microsoft.Web.WebView2.WinForms.dll', 'WebView2Loader.dll'
if ($dlls | Where-Object { -not (Test-Path (Join-Path $PSScriptRoot $_)) }) {
    Write-Host 'WebView2 구성 요소를 nuget.org에서 받는 중...'
    [Net.ServicePointManager]::SecurityProtocol = [Net.ServicePointManager]::SecurityProtocol -bor [Net.SecurityProtocolType]::Tls12
    $pkg = Join-Path $env:TEMP ('webview2-' + [guid]::NewGuid().ToString('N') + '.zip')
    try {
        $ProgressPreference = 'SilentlyContinue'
        Invoke-WebRequest -UseBasicParsing -Uri 'https://www.nuget.org/api/v2/package/Microsoft.Web.WebView2' -OutFile $pkg
        Add-Type -AssemblyName System.IO.Compression.FileSystem
        $zip = [IO.Compression.ZipFile]::OpenRead($pkg)
        try {
            # lib\net4xx (the newest .NET Framework one) for the two managed DLLs, runtimes\win-x64\native for the loader
            $lib = $zip.Entries | Where-Object { $_.FullName -match '^lib/net4[0-9]*/Microsoft\.Web\.WebView2\.(Core|WinForms)\.dll$' } |
                Sort-Object { [int]($_.FullName -replace '^lib/net([0-9]+)/.*$', '$1').PadRight(3, '0') } -Descending
            $want = @{
                'Microsoft.Web.WebView2.Core.dll'     = $lib | Where-Object { $_.Name -eq 'Microsoft.Web.WebView2.Core.dll' } | Select-Object -First 1
                'Microsoft.Web.WebView2.WinForms.dll' = $lib | Where-Object { $_.Name -eq 'Microsoft.Web.WebView2.WinForms.dll' } | Select-Object -First 1
                'WebView2Loader.dll'                  = $zip.Entries | Where-Object { $_.FullName -eq 'runtimes/win-x64/native/WebView2Loader.dll' } | Select-Object -First 1
            }
            foreach ($name in $want.Keys) {
                if (-not $want[$name]) { throw "패키지에 $name 이(가) 없어요." }
                [IO.Compression.ZipFileExtensions]::ExtractToFile($want[$name], (Join-Path $PSScriptRoot $name), $true)
            }
        }
        finally { $zip.Dispose() }
    }
    catch {
        Write-Host ('WebView2 구성 요소를 받지 못했어요: ' + $_.Exception.Message) -ForegroundColor Red
        Write-Host '인터넷 연결을 확인하고 다시 실행해 주세요.'
        exit 1
    }
    finally { Remove-Item $pkg -ErrorAction SilentlyContinue }
}

if (Get-Process EulerNote -ErrorAction SilentlyContinue | Where-Object { $_.Path -eq (Join-Path $PSScriptRoot 'EulerNote.exe') }) {
    Write-Host '오일러 노트 창이 열려 있어요. 창을 닫고 다시 실행해 주세요.' -ForegroundColor Red
    exit 1
}
& $csc /nologo /codepage:65001 /target:winexe /platform:x64 /optimize+ /out:EulerNote.exe `
    /win32icon:..\web\shared\euler-note.ico /win32manifest:app.manifest `
    /r:Microsoft.Web.WebView2.Core.dll /r:Microsoft.Web.WebView2.WinForms.dll `
    /r:System.dll /r:System.Core.dll /r:System.Drawing.dll /r:System.Windows.Forms.dll EulerNote.cs
if ($LASTEXITCODE -ne 0) { Write-Host 'EulerNote.exe를 만들지 못했어요.' -ForegroundColor Red; exit 1 }
Write-Host 'EulerNote.exe를 만들었어요.'
