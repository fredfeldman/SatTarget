# Tests and builds the app. Works around two problems seen on this PC:
#  - Java cannot open its local socket in the default temp folder.
#  - Norton re-signs HTTPS traffic with a root certificate that Java does not know.
# The trust file is used for this build only.
$ErrorActionPreference = 'Stop'
$dir = Join-Path $PSScriptRoot '.gradle'
New-Item -ItemType Directory -Force "$dir\sock" | Out-Null
$opts = "-Djdk.net.unixdomain.tmpdir=$dir\sock"

$norton = Get-ChildItem Cert:\LocalMachine\Root |
    Where-Object { $_.Subject -like 'CN=Norton Web/Mail Shield Root*' } | Select-Object -First 1
if ($norton) {
    if (-not (Test-Path "$dir\truststore")) {
        Export-Certificate -Cert $norton -FilePath "$dir\norton.cer" | Out-Null
        Copy-Item "$env:JAVA_HOME\lib\security\cacerts" "$dir\truststore"
        $ErrorActionPreference = 'Continue'
        & "$env:JAVA_HOME\bin\keytool.exe" -importcert -noprompt -alias norton -file "$dir\norton.cer" -keystore "$dir\truststore" -storepass changeit
        if ($LASTEXITCODE -ne 0) { Remove-Item "$dir\truststore"; exit 1 }
    }
    $opts += " -Djavax.net.ssl.trustStore=$dir\truststore -Djavax.net.ssl.trustStorePassword=changeit"
}
$ErrorActionPreference = 'Continue'
$old = $env:JAVA_TOOL_OPTIONS
$env:JAVA_TOOL_OPTIONS = $opts.Replace('\', '/')
try {
    & "$PSScriptRoot\gradlew.bat" -p $PSScriptRoot testDebugUnitTest assembleDebug --configuration-cache --console=plain
    $code = $LASTEXITCODE
} finally { $env:JAVA_TOOL_OPTIONS = $old }
exit $code
