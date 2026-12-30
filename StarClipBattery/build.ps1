param(
    [string]$SdkRoot = (Join-Path $PSScriptRoot '..\android-sdk')
)

# Test-only, no-Gradle build: aapt2 -> javac -> d8 -> zip -> zipalign -> apksigner.
$ErrorActionPreference = 'Continue'
$proj = (Resolve-Path $PSScriptRoot).Path
$sdk = (Resolve-Path $SdkRoot).Path
$bt = Join-Path $sdk 'build-tools\35.0.0'
$platform = Join-Path $sdk 'platforms\android-35\android.jar'
$build = Join-Path $proj 'build\manual'
$out = Join-Path $proj 'dist\StarClipBattery-0.1.1-test.apk'
$keystore = Join-Path $proj 'keystore\debug.keystore'

if (Test-Path $build) { Remove-Item -Recurse -Force $build }
New-Item -ItemType Directory -Force -Path "$build\gen", "$build\classes", "$build\dex", "$proj\dist" | Out-Null

& "$bt\aapt2.exe" compile --dir "$proj\app\src\main\res" -o "$build\resources.zip"
if ($LASTEXITCODE -ne 0) { throw 'aapt2 compile failed' }
& "$bt\aapt2.exe" link -o "$build\base.apk" -I $platform `
    --manifest "$proj\app\src\main\AndroidManifest.xml" "$build\resources.zip" `
    --java "$build\gen" --min-sdk-version 28 --target-sdk-version 35 `
    --version-code 2 --version-name 0.1.1
if ($LASTEXITCODE -ne 0) { throw 'aapt2 link failed' }

$javaSources = @(
    "$build\gen\com\yg\starclipbattery\R.java",
    "$proj\app\src\main\java\com\yg\starclipbattery\Protocol.java",
    "$proj\app\src\main\java\com\yg\starclipbattery\MainActivity.java"
)
& javac -encoding UTF-8 --release 8 -Xlint:-options -cp $platform -d "$build\classes" @javaSources 2> "$build\javac.log"
if ($LASTEXITCODE -ne 0) { Get-Content "$build\javac.log"; throw 'javac failed' }

$classes = Get-ChildItem "$build\classes" -Recurse -File -Filter '*.class' | ForEach-Object { $_.FullName }
& "$bt\d8.bat" --release --min-api 28 --lib $platform --output "$build\dex" @classes
if ($LASTEXITCODE -ne 0) { throw 'd8 failed' }

Copy-Item "$build\base.apk" "$build\with-dex.apk" -Force
@'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1], "a", zipfile.ZIP_DEFLATED) as archive:
    archive.write(sys.argv[2], "classes.dex")
'@ | python - "$build\with-dex.apk" "$build\dex\classes.dex"
if ($LASTEXITCODE -ne 0) { throw 'dex packaging failed' }

& "$bt\zipalign.exe" -p -f 4 "$build\with-dex.apk" "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw 'zipalign failed' }
if (Test-Path $out) { Remove-Item -Force $out }
& "$bt\apksigner.bat" sign --ks $keystore --ks-key-alias starclip `
    --ks-pass pass:android --key-pass pass:android --out $out "$build\aligned.apk"
if ($LASTEXITCODE -ne 0) { throw 'apksigner sign failed' }
& "$bt\apksigner.bat" verify --verbose --print-certs $out
if ($LASTEXITCODE -ne 0) { throw 'apksigner verify failed' }
& "$bt\zipalign.exe" -c -v 4 $out | Select-Object -Last 3
if ($LASTEXITCODE -ne 0) { throw 'zipalign verify failed' }

$file = Get-Item $out
Write-Output "APK=$($file.FullName)"
Write-Output "BYTES=$($file.Length)"
Write-Output "SHA256=$((Get-FileHash -Algorithm SHA256 $out).Hash.ToLower())"
