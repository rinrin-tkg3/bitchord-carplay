<#
.SYNOPSIS
    Builds the signed BitChord rinrin.ver Android APK and publishes it to GitHub Releases
    on rinrin-tkg3/bitchord-carplay so installed phones receive the in-app update prompt.

.DESCRIPTION
    Requires either:
      - Environment variable GITHUB_TOKEN (classic PAT or fine-grained token with Contents: Write), OR
      - GitHub CLI (`gh`) authenticated against GitHub.

    Signing consistency:
      Uses the local debug keystore (`~/.android/debug.keystore`) via `:app:assembleDevDebug`
      so the APK matches the already-installed `com.dev.bitchord` package signature and keeps
      `GEMINI_API_KEY` from local `local.properties`.

.EXAMPLE
    $env:GITHUB_TOKEN = "ghp_..."
    .\tools\publish-rinrin-release.ps1 -Notes "- Wi-Fi startup Home speed fix`n- rinrin.ver auto-update"
#>
param(
    [string]$Notes = "BitChord rinrin.ver update.",
    [switch]$SkipBuild,
    [string]$Repo = "rinrin-tkg3/bitchord-carplay"
)

$ErrorActionPreference = "Stop"
$RepoRoot = Resolve-Path (Join-Path $PSScriptRoot "..")
Set-Location $RepoRoot

$rootGradle = Get-Content (Join-Path $RepoRoot "build.gradle.kts") -Raw
if ($rootGradle -notmatch 'extra\["bitchordVersionName"\]\s*=\s*"([^"]+)"') {
    throw "Could not read bitchordVersionName from build.gradle.kts"
}
$version = $Matches[1]
$tag = "v$version"
$assetName = "BitChord-rinrin-$tag.apk"
$builtApk = Join-Path $RepoRoot "app\build\outputs\apk\dev\debug\app-dev-universal-debug.apk"
$stagedApk = Join-Path $RepoRoot "app\build\outputs\apk\dev\debug\$assetName"

if (-not $SkipBuild) {
    Write-Host "Building :app:assembleDevDebug for $version..."
    $env:PATH = ($env:PATH -replace '"', '')
    & .\gradlew.bat :app:assembleDevDebug '-Pbitchord.bundleWear=false' --no-configuration-cache
    if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }
}

if (-not (Test-Path $builtApk)) {
    throw "Built APK not found at $builtApk"
}

Copy-Item -Path $builtApk -Destination $stagedApk -Force
$sha256 = (Get-FileHash -Path $stagedApk -Algorithm SHA256).Hash.ToLowerInvariant()
Write-Host "Prepared $assetName (SHA-256: $sha256)"

$gh = Get-Command gh -ErrorAction SilentlyContinue
if ($gh) {
    Write-Host "Publishing GitHub Release $tag via gh CLI..."
    & gh release create $tag $stagedApk --repo $Repo --title "BitChord $tag" --notes $Notes
    if ($LASTEXITCODE -ne 0) { throw "gh release create failed" }
    Write-Host "Published $tag to https://github.com/$Repo/releases/tag/$tag"
    exit 0
}

$token = $env:GITHUB_TOKEN
if ([string]::IsNullOrWhiteSpace($token)) {
    throw "Set `$env:GITHUB_TOKEN (with repo/contents:write) or install `gh` CLI to upload $assetName."
}

$headers = @{
    "Authorization"        = "Bearer $token"
    "Accept"               = "application/vnd.github+json"
    "User-Agent"           = "BitChord-rinrin-Publisher"
    "X-GitHub-Api-Version" = "2022-11-28"
}

$releasePayload = @{
    tag_name         = $tag
    target_commitish = "main"
    name             = "BitChord $tag"
    body             = $Notes
    draft            = $false
    prerelease       = $false
} | ConvertTo-Json -Depth 4

Write-Host "Creating GitHub Release $tag on $Repo..."
$release = Invoke-RestMethod `
    -Method Post `
    -Uri "https://api.github.com/repos/$Repo/releases" `
    -Headers $headers `
    -ContentType "application/json" `
    -Body ([System.Text.Encoding]::UTF8.GetBytes($releasePayload))

$uploadBase = ($release.upload_url -replace '\{\?.*\}$', '')
$uploadUri = "${uploadBase}?name=$([uri]::EscapeDataString($assetName))"
Write-Host "Uploading $assetName..."
Invoke-RestMethod `
    -Method Post `
    -Uri $uploadUri `
    -Headers $headers `
    -ContentType "application/vnd.android.package-archive" `
    -InFile $stagedApk | Out-Null

Write-Host "Done: $($release.html_url)"
