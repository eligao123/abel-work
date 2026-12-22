# Abel Work 电脑端一键安装脚本（Windows PowerShell 5.1 / PowerShell 7+）
#
# 参数（也可用同名环境变量覆写：ABEL_VERSION / ABEL_INSTALL_DIR / ABEL_REPO / ABEL_BASE_URL）：
#   -Version      版本标签或 latest（默认 latest）
#   -InstallDir   安装目录（默认 %LOCALAPPDATA%\Abel\bin）
#   -Repo         GitHub 仓库（默认 eligao123/abel-work）
#   -BaseUrl      可选，设置后直接从 <BaseUrl>/<filename> 下载并跳过 GitHub 地址拼接

[CmdletBinding()]
param(
    [string]$Version = "",
    [string]$InstallDir = "",
    [string]$Repo = "",
    [string]$BaseUrl = ""
)

Set-StrictMode -Version 2.0
$ErrorActionPreference = 'Stop'

try {
    [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
} catch {
}

function Get-EnvValue {
    param([string]$Name)
    return [Environment]::GetEnvironmentVariable($Name, 'Process')
}

$tmpDir = $null
try {
    if ([string]::IsNullOrWhiteSpace($Version)) {
        $envVersion = Get-EnvValue -Name 'ABEL_VERSION'
        if (-not [string]::IsNullOrWhiteSpace($envVersion)) { $Version = $envVersion } else { $Version = 'latest' }
    }
    $Version = $Version.Trim()

    if ([string]::IsNullOrWhiteSpace($InstallDir)) {
        $envInstallDir = Get-EnvValue -Name 'ABEL_INSTALL_DIR'
        if (-not [string]::IsNullOrWhiteSpace($envInstallDir)) {
            $InstallDir = $envInstallDir
        } else {
            $localAppData = Get-EnvValue -Name 'LOCALAPPDATA'
            if ([string]::IsNullOrWhiteSpace($localAppData)) {
                $localAppData = [Environment]::GetFolderPath('LocalApplicationData')
            }
            if ([string]::IsNullOrWhiteSpace($localAppData)) {
                throw '安装失败：未找到 LOCALAPPDATA，无法确定默认安装目录。'
            }
            $InstallDir = Join-Path $localAppData 'Abel\bin'
        }
    }
    $InstallDir = $InstallDir.Trim()
    if (-not [System.IO.Path]::IsPathRooted($InstallDir)) {
        throw "安装失败：安装目录必须是绝对路径：$InstallDir"
    }

    if ([string]::IsNullOrWhiteSpace($Repo)) {
        $envRepo = Get-EnvValue -Name 'ABEL_REPO'
        if (-not [string]::IsNullOrWhiteSpace($envRepo)) { $Repo = $envRepo } else { $Repo = 'eligao123/abel-work' }
    }
    $Repo = $Repo.Trim()

    if ([string]::IsNullOrWhiteSpace($BaseUrl)) {
        $envBaseUrl = Get-EnvValue -Name 'ABEL_BASE_URL'
        if (-not [string]::IsNullOrWhiteSpace($envBaseUrl)) { $BaseUrl = $envBaseUrl } else { $BaseUrl = '' }
    }
    $BaseUrl = $BaseUrl.Trim()

    $arch = $null
    try {
        $arch = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString()
    } catch {
        $arch = $null
    }
    if ([string]::IsNullOrWhiteSpace($arch)) {
        $arch = Get-EnvValue -Name 'PROCESSOR_ARCHITEW6432'
        if ([string]::IsNullOrWhiteSpace($arch)) {
            $arch = Get-EnvValue -Name 'PROCESSOR_ARCHITECTURE'
        }
    }
    if ($arch -notmatch '^(AMD64|x64|X64)$') {
        throw "安装失败：不支持的 Windows 架构（$arch），当前仅支持 64 位 AMD64。"
    }
    $target = 'x86_64-pc-windows-msvc'

    if (-not [string]::IsNullOrWhiteSpace($BaseUrl)) {
        if ($Version -eq 'latest') {
            throw '安装失败：使用 -BaseUrl 时请同时指定 -Version（例如 v0.1.0）。'
        }
        $base = $BaseUrl.TrimEnd('/')
        $artifactVersion = $Version
        if ($artifactVersion -match '^abel-hostd-(v.+)$') {
            $artifactVersion = $Matches[1]
        }
        $assetName = "abel-hostd-$artifactVersion-$target.zip"
        $zipUrl = "$base/$assetName"
        $sumsUrl = "$base/SHA256SUMS.txt"
    } else {
        if ($Version -eq 'latest') {
            try {
                $latest = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repo/releases/latest" -Headers @{ 'User-Agent' = 'abel-hostd-installer' } -UseBasicParsing
                $releaseTag = [string]$latest.tag_name
            } catch {
                throw "安装失败：无法解析最新版本，请检查网络或显式指定 -Version。若仓库为私有或尚未发布 Release，请从 GitHub Releases 页面手动下载 Windows 压缩包与 SHA256SUMS.txt 校验后运行。$($_.Exception.Message)"
            }
            if ([string]::IsNullOrWhiteSpace($releaseTag)) {
                throw '安装失败：无法解析最新版本，请检查网络或显式指定 -Version。'
            }
        } elseif ($Version -match '^abel-hostd-v.+$') {
            $releaseTag = $Version
        } elseif ($Version.StartsWith('v')) {
            $releaseTag = "abel-hostd-$Version"
        } else {
            $releaseTag = "abel-hostd-v$Version"
        }
        if ($releaseTag -notmatch '^abel-hostd-v') {
            throw "安装失败：无效的版本标签：$releaseTag"
        }
        $artifactVersion = $releaseTag.Substring('abel-hostd-'.Length)
        $assetName = "abel-hostd-$artifactVersion-$target.zip"
        $downloadBase = "https://github.com/$Repo/releases/download/$releaseTag"
        $zipUrl = "$downloadBase/$assetName"
        $sumsUrl = "$downloadBase/SHA256SUMS.txt"
    }

    $tmpDir = Join-Path ([System.IO.Path]::GetTempPath()) ("abel-hostd-install-" + [Guid]::NewGuid().ToString('N'))
    New-Item -ItemType Directory -Path $tmpDir -Force | Out-Null
    $zipPath = Join-Path $tmpDir $assetName
    $sumsPath = Join-Path $tmpDir 'SHA256SUMS.txt'

    try {
        Invoke-WebRequest -Uri $zipUrl -OutFile $zipPath -UseBasicParsing
        Invoke-WebRequest -Uri $sumsUrl -OutFile $sumsPath -UseBasicParsing
    } catch {
        throw "下载失败：请确认该版本已发布 Windows 安装包与 SHA256SUMS.txt；若仓库为私有或页面安装地址不可用，请从 GitHub Releases 页面手动下载校验后运行。$($_.Exception.Message)"
    }

    if (-not (Test-Path -LiteralPath $zipPath -PathType Leaf)) {
        throw '校验失败：安装包不存在。'
    }
    if ((Get-Item -LiteralPath $zipPath).Length -le 0) {
        throw '校验失败：安装包为空。'
    }
    if (-not (Test-Path -LiteralPath $sumsPath -PathType Leaf)) {
        throw '校验失败：SHA256SUMS.txt 不存在。'
    }

    $actualHash = (Get-FileHash -LiteralPath $zipPath -Algorithm SHA256).Hash.ToLowerInvariant()
    $expectedHash = $null
    foreach ($line in (Get-Content -LiteralPath $sumsPath -Encoding UTF8)) {
        if ($line -match '^([0-9a-fA-F]{64})[ \t]+\*?(.+?)\s*$') {
            $hash = $Matches[1].ToLowerInvariant()
            $name = $Matches[2].Trim()
            if ($name -eq $assetName) {
                $expectedHash = $hash
                break
            }
        }
    }
    if ([string]::IsNullOrEmpty($expectedHash)) {
        throw "校验失败：SHA256SUMS.txt 中未找到 $assetName"
    }
    if ($actualHash -ne $expectedHash) {
        throw "校验失败：SHA256 哈希不匹配（$assetName）"
    }

    $extractDir = Join-Path $tmpDir 'extract'
    New-Item -ItemType Directory -Path $extractDir -Force | Out-Null
    try {
        Expand-Archive -LiteralPath $zipPath -DestinationPath $extractDir -Force
    } catch {
        throw "解压失败：$($_.Exception.Message)"
    }
    $exeSource = Join-Path $extractDir 'abel-hostd.exe'
    if (-not (Test-Path -LiteralPath $exeSource -PathType Leaf)) {
        throw '解压失败：安装包根目录未找到 abel-hostd.exe。'
    }

    New-Item -ItemType Directory -Path $InstallDir -Force | Out-Null
    $targetExe = Join-Path $InstallDir 'abel-hostd.exe'
    $stagingExe = Join-Path $InstallDir ('.abel-hostd.tmp.' + [Guid]::NewGuid().ToString('N') + '.exe')
    try {
        Copy-Item -LiteralPath $exeSource -Destination $stagingExe -Force
        Move-Item -LiteralPath $stagingExe -Destination $targetExe -Force
    } finally {
        if (Test-Path -LiteralPath $stagingExe) {
            Remove-Item -LiteralPath $stagingExe -Force -ErrorAction SilentlyContinue
        }
    }

    $normalizedInstall = $InstallDir.TrimEnd('\')
    if ([string]::IsNullOrWhiteSpace($normalizedInstall)) {
        $normalizedInstall = $InstallDir
    }
    $userPath = [Environment]::GetEnvironmentVariable('Path', 'User')
    if ($null -eq $userPath) {
        $userPath = ''
    }
    $alreadyPresent = $false
    foreach ($entry in @($userPath -split ';')) {
        if (-not [string]::IsNullOrWhiteSpace($entry)) {
            $normalizedEntry = $entry.Trim().TrimEnd('\')
            if ($normalizedEntry -ieq $normalizedInstall) {
                $alreadyPresent = $true
                break
            }
        }
    }
    if (-not $alreadyPresent) {
        $trimmedUserPath = $userPath.TrimEnd(';')
        if ([string]::IsNullOrWhiteSpace($trimmedUserPath)) {
            $newUserPath = $InstallDir
        } else {
            $newUserPath = $trimmedUserPath + ';' + $InstallDir
        }
        [Environment]::SetEnvironmentVariable('Path', $newUserPath, 'User')
        Write-Host "已将 $InstallDir 添加到用户 PATH。"
    } else {
        Write-Host "$InstallDir 已在用户 PATH 中。"
    }

    Write-Host "已安装 abel-hostd 到 $targetExe"
    Write-Host '下一步：请重新打开终端，运行 abel-hostd up，然后用手机扫描二维码或复制配对链接完成连接。'
} catch {
    [Console]::Error.WriteLine($_.Exception.Message)
    throw
} finally {
    if ($null -ne $tmpDir -and (Test-Path -LiteralPath $tmpDir)) {
        Remove-Item -LiteralPath $tmpDir -Recurse -Force -ErrorAction SilentlyContinue
    }
}
