# Build the TAK Lens APK with the Android SDK command-line tools only (no Gradle), the way g3arapp\build.ps1 does:
# aapt2 (manifest + assets) -> javac -> d8 -> dex into the apk -> zipalign -> apksigner (debug key).
# The goggles side (..\goggles\build.ps1) is rebuilt first and goes in as assets.
# -Release: the APK for other people. The goggles side is built with its own -Release (stripped, no add-on loader),
#   packed from out\assets_release so the everyday assets\ are left alone, and signed with the release key in
#   ..\signing (release.keystore + release.pass, both git-ignored; made on first use). Result: out\taklens-release.apk.
#   It cannot be installed over a debug-signed copy: Android refuses a different signing key (uninstall first).
param([switch]$NoGoggles,   # keep the goggles binaries already in assets\ (do not rebuild them)
      [switch]$Release)
$ErrorActionPreference = 'Stop'
$here = $PSScriptRoot
$sdk = "$env:LOCALAPPDATA\Android\Sdk"
$bt = (Get-ChildItem "$sdk\build-tools" -Directory | Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1).FullName
$jar = "$sdk\platforms\android-34\android.jar"
$o = "$here\out"
function Run($exe) {
    $flat = foreach ($a in $args) { $a }
    & $exe @flat
    if ($LASTEXITCODE) { throw "$exe failed ($LASTEXITCODE)" }
}
if ($Release -and $NoGoggles) { throw '-Release always rebuilds the goggles side; do not combine it with -NoGoggles' }
if (-not (Test-Path "$here\..\goggles\build.ps1")) {   # the public repository: the overlay's source is not in it
    if ($Release) { throw 'the goggles overlay source is not in this copy, and -Release needs it' }
    Write-Warning ('The goggles overlay is not in this repository. This APK will have the map and the server link, ' +
        'but START GOGGLES HUD cannot work without the overlay files: use the released APK for that.')
    $NoGoggles = $true
}
$gout = if ($Release) { "$here\..\goggles\out\release" } else { "$here\..\goggles\out" }
$assets = if ($Release) { "$o\assets_release" } else { "$here\assets" }
if ($Release) { & "$here\..\goggles\build.ps1" -Release | Out-Null } elseif (-not $NoGoggles) { & "$here\..\goggles\build.ps1" | Out-Null }
foreach ($sub in 'gen', 'classes', 'dex') { New-Item -ItemType Directory -Force "$o\$sub" | Out-Null }
Get-ChildItem "$o\classes" -Recurse -Filter *.class | Remove-Item -Force
New-Item -ItemType Directory -Force $assets | Out-Null
if (-not $NoGoggles) { foreach ($f in 'g3ar', 'g3ar.sh', 'g3arhook.so', 'g3feed') { Copy-Item "$gout\$f" "$assets\" -Force } }
Run "$bt\aapt2.exe" link -I $jar --manifest "$here\AndroidManifest.xml" --java "$o\gen" -o "$o\base.apk" `
    --min-sdk-version 26 --target-sdk-version 33 -A $assets
$src = @(Get-ChildItem "$here\src" -Recurse -Filter *.java | ForEach-Object FullName)
Run javac -encoding UTF-8 -source 11 -target 11 '-Xlint:-options' -classpath $jar -d "$o\classes" $src
Run jar cf "$o\classes.jar" -C "$o\classes" .
Run "$bt\d8.bat" --release --min-api 26 --lib $jar --output "$o\dex" "$o\classes.jar"
python -c "import zipfile,sys; z=zipfile.ZipFile(sys.argv[1],'a'); z.write(sys.argv[2],'classes.dex'); z.close()" "$o\base.apk" "$o\dex\classes.dex"
Run "$bt\zipalign.exe" -f -p 4 "$o\base.apk" "$o\aligned.apk"
if ($Release) {
    $sd = "$here\..\signing"; $ks = "$sd\release.keystore"; $pw = "$sd\release.pass"
    if (-not (Test-Path $ks)) {
        New-Item -ItemType Directory -Force $sd | Out-Null
        # a random password that goes straight into the file: it is never printed
        $b = [byte[]]::new(24); [Security.Cryptography.RandomNumberGenerator]::Fill($b)
        [IO.File]::WriteAllText($pw, [Convert]::ToBase64String($b).Replace('+', 'a').Replace('/', 'b'))
        Run keytool -genkeypair -keystore $ks -storetype PKCS12 "-storepass:file" $pw -alias taklens -keyalg RSA -keysize 4096 -validity 10000 -dname "CN=TAK Lens"
        Write-Host "NEW release key: $ks  (password in release.pass). Back both up: without them no update can be installed over this APK."
    }
    Run "$bt\apksigner.bat" sign --ks $ks --ks-key-alias taklens --ks-pass "file:$pw" --out "$o\taklens-release.apk" "$o\aligned.apk"
    Run "$bt\apksigner.bat" verify --print-certs "$o\taklens-release.apk"
    Get-Item "$o\taklens-release.apk" | Select-Object FullName, Length
    return
}
$ks = "$here\debug.keystore"
if (-not (Test-Path $ks)) {
    Run keytool -genkeypair -keystore $ks -storepass android -keypass android -alias taklens -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=taklens debug"
}
Run "$bt\apksigner.bat" sign --ks $ks --ks-pass pass:android --key-pass pass:android --out "$o\taklens.apk" "$o\aligned.apk"
Get-Item "$o\taklens.apk" | Select-Object FullName, Length
