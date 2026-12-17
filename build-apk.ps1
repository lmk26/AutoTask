# Build AutoTask's debug APK (universal + one APK per ABI, see app/build.gradle.kts splits).
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File .\build-apk.ps1
#   powershell -ExecutionPolicy Bypass -File .\build-apk.ps1 -Workspace D:\android -JavaHome D:\jdk-17 -AndroidSdk D:\sdk
#
# The script exits 0 on success. Redirect its output ("> log.txt 2>&1") instead
# of piping it into another cmdlet: the Gradle daemon inherits stdout and keeps
# the pipe open after the script returns, so "| Tee-Object" never completes.
#
# A plain `gradlew assembleDebug` is not enough on some setups; this script
# handles three quirks (all of them are environment problems, not project bugs):
#
#   1. Gradle's Groovy script compiler cannot parse class files newer than its
#      bundled ASM, so building with a JDK other than 17 fails with
#      "Unsupported class file major version 69" (JDK 25) or similar for 21/23.
#      AGP 8.13 wants JDK 17 anyway, so the script looks for one.
#   2. CMAKE/ninja is unusable in a sandbox that blocks child processes: the
#      :ssl CMake build never finishes. The native libraries are therefore
#      compiled up front by the NDK clang driver (Build-NativeLibs below) and
#      packaged via -PusePrebuiltSsl=true.
#   3. HOME-based directories may be read-only and TLS to Maven Central may
#      need a prepared truststore. The script honors GRADLE_USER_HOME when set
#      so Gradle can read its signing properties, and redirects ANDROID_USER_HOME.
#
# Nothing is machine-specific: paths come from the script location and are
# overridable through parameters or the usual env vars (JAVA_HOME, ANDROID_HOME,
# ANDROID_SDK_ROOT). The Gradle build itself runs with --offline, so the
# dependency cache in GRADLE_USER_HOME (or $Workspace\.gradle-home) must already exist.

[CmdletBinding()]
param(
    # Directory holding the SDK / Gradle cache / user homes. Defaults to the
    # parent directory of this checkout.
    [string]$Workspace,
    # JDK 17 home. Defaults to $env:JAVA_HOME when it is a 17, otherwise the
    # first JDK 17 found under the usual install roots.
    [string]$JavaHome,
    # Android SDK root. Defaults to $env:ANDROID_HOME / $env:ANDROID_SDK_ROOT,
    # then to <workspace>/sdk-overlay.
    [string]$AndroidSdk,
    # NDK version under <sdk>/ndk. Defaults to whatever single version is installed.
    [string]$NdkVersion = ''
)

$ErrorActionPreference = 'Stop'

function Resolve-Directory {
    param([string[]]$Candidates, [string]$What, [string]$Hint)
    foreach ($c in $Candidates) {
        if ($c -and (Test-Path -LiteralPath $c -PathType Container)) {
            return (Resolve-Path -LiteralPath $c).Path
        }
    }
    throw "Could not locate $What. $Hint"
}

function Test-Jdk17 {
    param([string]$JdkHome)
    if (-not $JdkHome -or -not (Test-Path -LiteralPath $JdkHome -PathType Container)) { return $false }
    $java = Join-Path $JdkHome 'bin/java.exe'
    if (-not (Test-Path -LiteralPath $java)) { $java = Join-Path $JdkHome 'bin/java' }
    if (-not (Test-Path -LiteralPath $java)) { return $false }
    # java -version prints to stderr; with $ErrorActionPreference = 'Stop' a
    # redirected native stderr line becomes a terminating error. 'Continue' keeps
    # the merged records in the pipeline (so they can be matched) without
    # aborting the script.
    $eap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = & $java -version 2>&1 | Out-String
    } finally {
        $ErrorActionPreference = $eap
    }
    return ($out -match 'version "17[."]')
}

function Resolve-Jdk17 {
    param([string]$Preferred)
    $candidates = New-Object System.Collections.Generic.List[string]
    if ($Preferred) { $candidates.Add($Preferred) }
    if ($env:JAVA_HOME) { $candidates.Add($env:JAVA_HOME) }
    # JDK vendors install either directly under the root (C:\Program Files\jdk-17)
    # or one level deeper (C:\Program Files\Java\jdk-17, .../Eclipse Adoptium/jdk-17...),
    # so look in the roots plus every immediate sub-directory of them.
    $baseRoots = @($env:ProgramFiles, ${env:ProgramFiles(x86)}, '/usr/lib/jvm', (Join-Path $HOME '.jdks'))
    $roots = New-Object System.Collections.Generic.List[string]
    foreach ($r in $baseRoots) {
        if (-not $r -or -not (Test-Path -LiteralPath $r -PathType Container)) { continue }
        $roots.Add($r)
        Get-ChildItem -LiteralPath $r -Directory -ErrorAction SilentlyContinue |
            ForEach-Object { $roots.Add($_.FullName) }
    }
    foreach ($root in $roots) {
        Get-ChildItem -LiteralPath $root -Directory -ErrorAction SilentlyContinue |
            Where-Object { $_.Name -match '(?i)^jdk-?17' -or $_.Name -match '(?i)^17\.' } |
            ForEach-Object { if (-not $candidates.Contains($_.FullName)) { $candidates.Add($_.FullName) } }
    }
    foreach ($c in $candidates) {
        if (Test-Jdk17 $c) { return (Resolve-Path -LiteralPath $c).Path }
    }
    throw ("Could not locate JDK 17. Install one, or pass -JavaHome <path>. " +
        "Building with a newer JDK fails in Gradle's Groovy script compiler.")
}

$Project = if ($PSScriptRoot) { $PSScriptRoot } else { (Get-Location).Path }
if (-not $Workspace) { $Workspace = Split-Path -Path $Project -Parent }
$Workspace = Resolve-Directory @($Workspace) 'the workspace directory' 'Pass -Workspace <dir>.'

$Sdk = Resolve-Directory @($AndroidSdk, $env:ANDROID_HOME, $env:ANDROID_SDK_ROOT,
        (Join-Path $Workspace 'sdk-overlay')) 'the Android SDK' `
    'Pass -AndroidSdk <dir> or set ANDROID_HOME.'

$NdkRoot = Join-Path $Sdk 'ndk'
if (-not $NdkVersion) {
    $installed = @(Get-ChildItem -LiteralPath $NdkRoot -Directory -ErrorAction SilentlyContinue)
    if ($installed.Count -eq 0) { throw "No NDK found under '$NdkRoot'. Install one via sdkmanager." }
    $NdkVersion = $installed[0].Name
}
$Ndk = Resolve-Directory @((Join-Path $NdkRoot $NdkVersion)) "the NDK '$NdkVersion'" `
    'Pass -NdkVersion <version>, or install that NDK under <sdk>/ndk.'

$env:JAVA_HOME         = Resolve-Jdk17 $JavaHome
if (-not $env:GRADLE_USER_HOME) {
    $env:GRADLE_USER_HOME = Join-Path $Workspace '.gradle-home'
}
$env:ANDROID_USER_HOME = Join-Path $Workspace '.android-home'
$env:ANDROID_HOME      = $Sdk
$env:ANDROID_SDK_ROOT  = $Sdk

Write-Host "project : $Project"
Write-Host "sdk     : $Sdk"
Write-Host "ndk     : $Ndk"
Write-Host "jdk     : $env:JAVA_HOME"

function Build-NativeLibs {
    # Compile libssl.so for each ABI with clang directly (no ninja/CMake).
    # C and C++ sources must go through their own driver: aes.c / base64.c are
    # C, and feeding them to clang++ makes them fail to compile.
    $bin = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin'
    if (-not (Test-Path -LiteralPath $bin -PathType Container)) {
        $bin = Join-Path $Ndk 'toolchains\llvm\prebuilt\linux-x86_64\bin'
    }
    if (-not (Test-Path -LiteralPath $bin -PathType Container)) {
        throw "Could not find the NDK LLVM toolchain under '$Ndk'."
    }
    $src = Join-Path $Project 'ssl\src\main\cpp'
    $out = Join-Path $Project 'ssl\jniLibs.prebuilt'

    $targets = @(
        @{ abi = 'arm64-v8a';   pfx = 'aarch64-linux-android24-' },
        @{ abi = 'armeabi-v7a'; pfx = 'armv7a-linux-androideabi24-' },
        @{ abi = 'x86_64';      pfx = 'x86_64-linux-android24-'  },
        @{ abi = 'x86';         pfx = 'i686-linux-android24-'    }
    )

    foreach ($t in $targets) {
        $obj = Join-Path $env:TEMP ("sslobj-" + $t.abi)
        New-Item -ItemType Directory -Force -Path $obj, (Join-Path $out $t.abi) | Out-Null
        $p = $t.pfx

        & "$bin\${p}clang.cmd"   -std=c11   -fPIC -O2 -c (Join-Path $src 'aes.c')    -o (Join-Path $obj 'aes.o')
        & "$bin\${p}clang.cmd"   -std=c11   -fPIC -O2 -c (Join-Path $src 'base64.c') -o (Join-Path $obj 'base64.o')
        & "$bin\${p}clang++.cmd" -std=c++11 -fvisibility=hidden -fPIC -O2 -c (Join-Path $src 'apkprotect.cpp') -o (Join-Path $obj 'apkprotect.o')
        & "$bin\${p}clang++.cmd" -std=c++11 -fvisibility=hidden -fPIC -O2 -c (Join-Path $src 'md5.cpp')        -o (Join-Path $obj 'md5.o')
        # -static-libstdc++ folds the C++ runtime into libssl.so. Without it the
        # library needs a companion libc++_shared.so, which is NOT packaged in
        # the APK and would crash at load time on every ABI.
        & "$bin\${p}clang++.cmd" -shared -static-libstdc++ -o (Join-Path $out "$($t.abi)\libssl.so") `
            (Join-Path $obj 'apkprotect.o') (Join-Path $obj 'md5.o') `
            (Join-Path $obj 'aes.o') (Join-Path $obj 'base64.o') -llog -lz

        if ($LASTEXITCODE -ne 0) { throw "native link failed for $($t.abi)" }

        # Strip debug info and the static symbol table: without this the four
        # libssl.so files carry ~2 MB of .debug_* sections into the APK.
        $so = Join-Path $out "$($t.abi)\libssl.so"
        & "$bin\llvm-strip.exe" --strip-unneeded $so
        if ($LASTEXITCODE -ne 0) { throw "strip failed for $($t.abi)" }

        Write-Host "built libssl.so for $($t.abi)"
    }
}

function Build-Apk {
    param([string]$Variant = 'Debug')
    Push-Location $Project
    try {
        & .\gradlew.bat ":app:assemble$Variant" --offline --console=plain -PusePrebuiltSsl=true
        if ($LASTEXITCODE -ne 0) { throw 'gradle failed' }
    } finally { Pop-Location }
}

Build-NativeLibs
Build-Apk -Variant Debug

# ABI splits are enabled, so the outputs are app-<abi>-debug.apk plus app-universal-debug.apk.
Get-ChildItem (Join-Path $Project 'app\build\outputs\apk\debug\*.apk') |
    Sort-Object Name |
    Select-Object Name, Length, LastWriteTime
