param(
    [Parameter(Mandatory = $true, Position = 0)]
    [string]$TargetPath
)

$ErrorActionPreference = 'Stop'
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$Repository = 'ViaVersion/ViaProxy'
$MinimumReleaseVersion = [version]'3.5.1'
$TargetPath = [System.IO.Path]::GetFullPath($TargetPath)
$TargetDirectory = Split-Path -Parent $TargetPath
$StatePath = "$TargetPath.update-state.json"
$TempRoot = Join-Path ([System.IO.Path]::GetTempPath()) ("nekoproxy-viaproxy-" + [guid]::NewGuid().ToString('N'))
$Headers = @{
    'User-Agent' = 'NekoProxy-AutoUpdater'
    'Accept' = 'application/vnd.github+json'
}


function Invoke-ParallelDownload {
    param([string]$Url, [string]$Destination, [long]$ExpectedSize)

    $probe = [System.Net.HttpWebRequest]::Create([Uri]$Url)
    $probe.Method = 'GET'
    $probe.UserAgent = $Headers['User-Agent']
    $probe.AddRange(0, 0)
    $probe.Timeout = 30000
    $probeResponse = $null
    try {
        $probeResponse = $probe.GetResponse()
        if ([int]$probeResponse.StatusCode -ne 206 -or -not $probeResponse.Headers['Content-Range']) {
            # Range is unsupported: use the original single-stream download.
            $stream = $probeResponse.GetResponseStream()
            $output = [System.IO.File]::Create($Destination)
            try { $stream.CopyTo($output) } finally { $output.Dispose(); $stream.Dispose() }
            return
        }
        if ($probeResponse.Headers['Content-Range'] -notmatch '^bytes 0-0/(\d+)
try {
    if ((Test-Path $TargetPath -PathType Leaf) -and (Test-Path $StatePath -PathType Leaf)) {
        try {
            $state = Get-Content -Raw -Path $StatePath | ConvertFrom-Json
            $lastCheck = [DateTimeOffset]::Parse($state.last_checked_utc)
            $stateVersion = $null
            if ($state.release_tag -match '^v?(\d+\.\d+\.\d+)') {
                $stateVersion = [version]$Matches[1]
            }
            # Migrate older 3.4.x / CI-commit state files immediately to 3.5.1+.
            $recentCheck = (([DateTimeOffset]::UtcNow - $lastCheck).TotalHours -lt 24)
            if (($null -ne $stateVersion) -and ($stateVersion -ge $MinimumReleaseVersion) -and $recentCheck) {
                Write-Host '[ViaProxy] 最近 24 小时已检查过官方更新。'
                exit 0
            }
        } catch {
            # Invalid or old state is harmless; perform a fresh check.
        }
    }

    Write-Host '[ViaProxy] 正在查询 ViaProxy 官方最新 Release...'
    $release = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repository/releases/latest" -Headers $Headers
    if (-not $release -or -not $release.tag_name) {
        throw '无法获取 ViaProxy 官方最新 Release 信息。'
    }

    $asset = $release.assets |
        Where-Object { $_.name -match '^ViaProxy-.+\.jar$' -and $_.name -notmatch '\+java8\.jar$' } |
        Select-Object -First 1

    if (-not $asset -or -not $asset.browser_download_url) {
        throw "官方 Release $($release.tag_name) 中没有找到 Java 17+ ViaProxy JAR。"
    }

    if (Test-Path $StatePath -PathType Leaf) {
        try {
            $state = Get-Content -Raw -Path $StatePath | ConvertFrom-Json
            if ($state.version -eq $asset.name -and $state.release_tag -eq $release.tag_name -and (Test-Path $TargetPath -PathType Leaf)) {
                $state.last_checked_utc = [DateTimeOffset]::UtcNow.ToString('o')
                $state | ConvertTo-Json | Set-Content -Encoding UTF8 -Path $StatePath
                Write-Host "[ViaProxy] 已是最新官方版本 ($($release.tag_name))。"
                exit 0
            }
        } catch {
            # Rebuild state from the successful update below.
        }
    }

    New-Item -ItemType Directory -Force -Path $TempRoot | Out-Null
    $jarPath = Join-Path $TempRoot $asset.name
    Write-Host "[ViaProxy] 正在下载 $($asset.name)..."
    $downloadSucceeded = $false
    $lastDownloadError = $null
    for ($attempt = 1; $attempt -le 3 -and -not $downloadSucceeded; $attempt++) {
        try {
            Invoke-ParallelDownload -Url $asset.browser_download_url -Destination $jarPath -ExpectedSize ([long]$asset.size)
            $downloadedSize = (Get-Item -LiteralPath $jarPath).Length
            if ($asset.size -and $downloadedSize -ne [long]$asset.size) {
                throw "下载文件大小不匹配：期望 $($asset.size) 字节，实际 $downloadedSize 字节。"
            }
            $downloadSucceeded = $true
        } catch {
            $lastDownloadError = $_
            Remove-Item -LiteralPath $jarPath -Force -ErrorAction SilentlyContinue
            if ($attempt -lt 3) {
                Write-Warning "[ViaProxy] 下载失败（第 $attempt 次），3 秒后重试：$($_.Exception.Message)"
                Start-Sleep -Seconds 3
            }
        }
    }

    if (-not $downloadSucceeded) {
        throw "ViaProxy JAR 下载失败，已重试 3 次。最后错误：$($lastDownloadError.Exception.Message)"
    }

    if ($asset.digest -notmatch '^sha256:(.+)$') {
        throw 'GitHub Release 未提供可验证的 SHA-256 摘要，拒绝安装。'
    }
    $expectedDigest = $Matches[1].ToLowerInvariant()
    $actualDigest = (Get-FileHash -Algorithm SHA256 -Path $jarPath).Hash.ToLowerInvariant()
    if ($actualDigest -ne $expectedDigest) {
        throw '官方 ViaProxy JAR 的 SHA-256 校验失败。'
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $jarArchive = [System.IO.Compression.ZipFile]::OpenRead($jarPath)
    try {
        $mainClassEntry = $jarArchive.GetEntry('net/raphimc/viaproxy/ViaProxy.class')
        if ($null -eq $mainClassEntry) {
            throw '下载的 JAR 未通过 ViaProxy 主类校验。'
        }
    } finally {
        $jarArchive.Dispose()
    }

    New-Item -ItemType Directory -Force -Path $TargetDirectory | Out-Null
    if (Test-Path $TargetPath -PathType Leaf) {
        $backupPath = "$TargetPath.backup.$([DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss'))"
        Copy-Item -Path $TargetPath -Destination $backupPath
        Write-Host "[ViaProxy] 已备份旧版本: $backupPath"
    }

    $stagedPath = "$TargetPath.download"
    Copy-Item -Path $jarPath -Destination $stagedPath -Force
    Move-Item -Path $stagedPath -Destination $TargetPath -Force

    @{
        release_tag = $release.tag_name
        version = $asset.name
        last_checked_utc = [DateTimeOffset]::UtcNow.ToString('o')
    } | ConvertTo-Json | Set-Content -Encoding UTF8 -Path $StatePath

    Write-Host "[ViaProxy] 已更新到官方 Release: $($release.tag_name) ($($asset.name))"
    Write-Host '[ViaProxy] 新版本将在本次启动中生效。'
} finally {
    if (Test-Path $TempRoot) {
        Remove-Item -Path $TempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
) {
            throw "无效的 Content-Range: $($probeResponse.Headers['Content-Range'])"
        }
        $total = [long]$Matches[1]
    } finally {
        if ($probeResponse) { $probeResponse.Dispose() }
    }

    if ($total -le 0 -or ($ExpectedSize -gt 0 -and $total -ne $ExpectedSize)) {
        throw "Range 探测文件大小异常：$total"
    }

    $workers = 4
    $chunkSize = [long][Math]::Ceiling($total / [double]$workers)
    $jobs = @()
    $parts = @()
    try {
        Write-Host "[ViaProxy] 启用 $workers 路并行下载..."
        for ($i = 0; $i -lt $workers; $i++) {
            $start = [long]($i * $chunkSize)
            if ($start -ge $total) { continue }
            $end = [Math]::Min($total - 1, $start + $chunkSize - 1)
            $part = "$Destination.part$i"
            $parts += $part
            $jobs += Start-Job -ArgumentList $Url, $start, $end, $part, $Headers['User-Agent'] -ScriptBlock {
                param($DownloadUrl, $RangeStart, $RangeEnd, $PartPath, $Agent)
                $request = [System.Net.HttpWebRequest]::Create([Uri]$DownloadUrl)
                $request.Method = 'GET'
                $request.UserAgent = $Agent
                $request.AddRange([long]$RangeStart, [long]$RangeEnd)
                $request.Timeout = 30000
                $request.ReadWriteTimeout = 120000
                $response = $null
                try {
                    $response = $request.GetResponse()
                    if ([int]$response.StatusCode -ne 206) { throw "Range 响应不是 HTTP 206" }
                    $expected = [long]$RangeEnd - [long]$RangeStart + 1
                    if ($response.ContentLength -ne $expected) { throw "分片长度不匹配" }
                    $input = $response.GetResponseStream()
                    $output = [System.IO.File]::Create($PartPath)
                    try { $input.CopyTo($output) } finally { $output.Dispose(); $input.Dispose() }
                    if ((Get-Item -LiteralPath $PartPath).Length -ne $expected) { throw "分片下载不完整" }
                } finally {
                    if ($response) { $response.Dispose() }
                }
            }
        }

        $jobs | Wait-Job | Out-Null
        foreach ($job in $jobs) {
            if ($job.State -ne 'Completed') {
                $details = Receive-Job -Job $job 2>&1 | Out-String
                throw "并行下载分片失败：$details"
            }
            Receive-Job -Job $job | Out-Null
        }

        $output = [System.IO.File]::Create($Destination)
        try {
            foreach ($part in $parts) {
                $input = [System.IO.File]::OpenRead($part)
                try { $input.CopyTo($output) } finally { $input.Dispose() }
            }
        } finally { $output.Dispose() }
        if ((Get-Item -LiteralPath $Destination).Length -ne $total) {
            throw '合并后的文件长度不匹配。'
        }
    } finally {
        if ($jobs.Count -gt 0) {
            $jobs | Remove-Job -Force -ErrorAction SilentlyContinue
        }
        foreach ($part in $parts) {
            Remove-Item -LiteralPath $part -Force -ErrorAction SilentlyContinue
        }
    }
}

try {
    if ((Test-Path $TargetPath -PathType Leaf) -and (Test-Path $StatePath -PathType Leaf)) {
        try {
            $state = Get-Content -Raw -Path $StatePath | ConvertFrom-Json
            $lastCheck = [DateTimeOffset]::Parse($state.last_checked_utc)
            $stateVersion = $null
            if ($state.release_tag -match '^v?(\d+\.\d+\.\d+)') {
                $stateVersion = [version]$Matches[1]
            }
            # Migrate older 3.4.x / CI-commit state files immediately to 3.5.1+.
            $recentCheck = (([DateTimeOffset]::UtcNow - $lastCheck).TotalHours -lt 24)
            if (($null -ne $stateVersion) -and ($stateVersion -ge $MinimumReleaseVersion) -and $recentCheck) {
                Write-Host '[ViaProxy] 最近 24 小时已检查过官方更新。'
                exit 0
            }
        } catch {
            # Invalid or old state is harmless; perform a fresh check.
        }
    }

    Write-Host '[ViaProxy] 正在查询 ViaProxy 官方最新 Release...'
    $release = Invoke-RestMethod -Uri "https://api.github.com/repos/$Repository/releases/latest" -Headers $Headers
    if (-not $release -or -not $release.tag_name) {
        throw '无法获取 ViaProxy 官方最新 Release 信息。'
    }

    $asset = $release.assets |
        Where-Object { $_.name -match '^ViaProxy-.+\.jar$' -and $_.name -notmatch '\+java8\.jar$' } |
        Select-Object -First 1

    if (-not $asset -or -not $asset.browser_download_url) {
        throw "官方 Release $($release.tag_name) 中没有找到 Java 17+ ViaProxy JAR。"
    }

    if (Test-Path $StatePath -PathType Leaf) {
        try {
            $state = Get-Content -Raw -Path $StatePath | ConvertFrom-Json
            if ($state.version -eq $asset.name -and $state.release_tag -eq $release.tag_name -and (Test-Path $TargetPath -PathType Leaf)) {
                $state.last_checked_utc = [DateTimeOffset]::UtcNow.ToString('o')
                $state | ConvertTo-Json | Set-Content -Encoding UTF8 -Path $StatePath
                Write-Host "[ViaProxy] 已是最新官方版本 ($($release.tag_name))。"
                exit 0
            }
        } catch {
            # Rebuild state from the successful update below.
        }
    }

    New-Item -ItemType Directory -Force -Path $TempRoot | Out-Null
    $jarPath = Join-Path $TempRoot $asset.name
    Write-Host "[ViaProxy] 正在下载 $($asset.name)..."
    # Stream the release asset with HttpWebRequest: this avoids the fragile
    # Windows PowerShell 5.1 Invoke-WebRequest parser and exposes download progress.
    $downloadSucceeded = $false
    $lastDownloadError = $null
    for ($attempt = 1; $attempt -le 3 -and -not $downloadSucceeded; $attempt++) {
        $response = $null
        $inputStream = $null
        $outputStream = $null
        try {
            $request = [System.Net.HttpWebRequest]::Create([Uri]$asset.browser_download_url)
            $request.Method = 'GET'
            $request.UserAgent = $Headers['User-Agent']
            $request.AllowAutoRedirect = $true
            $request.Timeout = 30000
            $request.ReadWriteTimeout = 30000

            $response = $request.GetResponse()
            $totalBytes = $response.ContentLength
            $inputStream = $response.GetResponseStream()
            $outputStream = [System.IO.File]::Create($jarPath)
            $buffer = New-Object byte[] (64 * 1024)
            $downloadedBytes = [long]0
            $lastProgressUpdate = [DateTime]::UtcNow

            if ($totalBytes -gt 0) {
                Write-Progress -Activity "[ViaProxy] 下载 $($asset.name)" -Status '准备下载...' -PercentComplete 0
            } else {
                Write-Progress -Activity "[ViaProxy] 下载 $($asset.name)" -Status '正在下载（服务器未提供文件总大小）...'
            }

            while (($bytesRead = $inputStream.Read($buffer, 0, $buffer.Length)) -gt 0) {
                $outputStream.Write($buffer, 0, $bytesRead)
                $downloadedBytes += $bytesRead

                if ((([DateTime]::UtcNow - $lastProgressUpdate).TotalMilliseconds -ge 150) -or ($totalBytes -gt 0 -and $downloadedBytes -ge $totalBytes)) {
                    $downloadedMb = $downloadedBytes / 1MB
                    if ($totalBytes -gt 0) {
                        $totalMb = $totalBytes / 1MB
                        $percent = [int][Math]::Min(100, [Math]::Floor(($downloadedBytes * 100.0) / $totalBytes))
                        Write-Progress -Activity "[ViaProxy] 下载 $($asset.name)" -Status ('{0:N1} / {1:N1} MB' -f $downloadedMb, $totalMb) -PercentComplete $percent
                    } else {
                        Write-Progress -Activity "[ViaProxy] 下载 $($asset.name)" -Status ('已下载 {0:N1} MB' -f $downloadedMb)
                    }
                    $lastProgressUpdate = [DateTime]::UtcNow
                }
            }

            $outputStream.Flush()
            $outputStream.Dispose()
            $outputStream = $null
            $inputStream.Dispose()
            $inputStream = $null
            $response.Dispose()
            $response = $null

            if (-not (Test-Path $jarPath -PathType Leaf)) {
                throw '下载请求结束，但目标文件不存在。'
            }

            $downloadedSize = (Get-Item -LiteralPath $jarPath).Length
            if ($downloadedSize -le 0) {
                throw '下载的 ViaProxy JAR 是空文件。'
            }
            if ($asset.size -and $downloadedSize -ne [long]$asset.size) {
                throw "下载文件大小不匹配：期望 $($asset.size) 字节，实际 $downloadedSize 字节。"
            }

            if ($totalBytes -gt 0) {
                Write-Progress -Activity "[ViaProxy] 下载 $($asset.name)" -Status ('{0:N1} / {1:N1} MB' -f ($downloadedSize / 1MB), ($totalBytes / 1MB)) -PercentComplete 100
            } else {
                Write-Progress -Activity "[ViaProxy] 下载 $($asset.name)" -Status ('已下载 {0:N1} MB' -f ($downloadedSize / 1MB))
            }
            $downloadSucceeded = $true
        } catch {
            $lastDownloadError = $_
            Remove-Item -LiteralPath $jarPath -Force -ErrorAction SilentlyContinue
            if ($attempt -lt 3) {
                Write-Warning "[ViaProxy] 下载失败（第 $attempt 次），3 秒后重试：$($_.Exception.Message)"
                Start-Sleep -Seconds 3
            }
        } finally {
            Write-Progress -Activity "[ViaProxy] 下载 $($asset.name)" -Completed
            if ($outputStream) { $outputStream.Dispose() }
            if ($inputStream) { $inputStream.Dispose() }
            if ($response) { $response.Dispose() }
        }
    }

    if (-not $downloadSucceeded) {
        throw "ViaProxy JAR 下载失败，已重试 3 次。最后错误：$($lastDownloadError.Exception.Message)"
    }

    if ($asset.digest -notmatch '^sha256:(.+)$') {
        throw 'GitHub Release 未提供可验证的 SHA-256 摘要，拒绝安装。'
    }
    $expectedDigest = $Matches[1].ToLowerInvariant()
    $actualDigest = (Get-FileHash -Algorithm SHA256 -Path $jarPath).Hash.ToLowerInvariant()
    if ($actualDigest -ne $expectedDigest) {
        throw '官方 ViaProxy JAR 的 SHA-256 校验失败。'
    }

    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $jarArchive = [System.IO.Compression.ZipFile]::OpenRead($jarPath)
    try {
        $mainClassEntry = $jarArchive.GetEntry('net/raphimc/viaproxy/ViaProxy.class')
        if ($null -eq $mainClassEntry) {
            throw '下载的 JAR 未通过 ViaProxy 主类校验。'
        }
    } finally {
        $jarArchive.Dispose()
    }

    New-Item -ItemType Directory -Force -Path $TargetDirectory | Out-Null
    if (Test-Path $TargetPath -PathType Leaf) {
        $backupPath = "$TargetPath.backup.$([DateTime]::UtcNow.ToString('yyyyMMdd-HHmmss'))"
        Copy-Item -Path $TargetPath -Destination $backupPath
        Write-Host "[ViaProxy] 已备份旧版本: $backupPath"
    }

    $stagedPath = "$TargetPath.download"
    Copy-Item -Path $jarPath -Destination $stagedPath -Force
    Move-Item -Path $stagedPath -Destination $TargetPath -Force

    @{
        release_tag = $release.tag_name
        version = $asset.name
        last_checked_utc = [DateTimeOffset]::UtcNow.ToString('o')
    } | ConvertTo-Json | Set-Content -Encoding UTF8 -Path $StatePath

    Write-Host "[ViaProxy] 已更新到官方 Release: $($release.tag_name) ($($asset.name))"
    Write-Host '[ViaProxy] 新版本将在本次启动中生效。'
} finally {
    if (Test-Path $TempRoot) {
        Remove-Item -Path $TempRoot -Recurse -Force -ErrorAction SilentlyContinue
    }
}
