# Run in PowerShell 7 with the EDT installation folder and a JDK 17 bin directory.
param([Parameter(Mandatory)][string]$Edt,[Parameter(Mandatory)][string]$JdkBin)
$ErrorActionPreference = 'Stop'
Set-Location (Split-Path $PSScriptRoot)
$Edt = (Resolve-Path $Edt).Path
$work = Join-Path (Get-Location) ("target/build-" + [guid]::NewGuid())
$source = "$work/source"
$site = "$work/site"
$config = "$work/configuration"
$id = 'ru.cicd.edt.extensionmigrator'
$version = ([xml](Get-Content packaging/feature.xml -Raw -Encoding utf8)).feature.version
if (!(Select-String -Path META-INF/MANIFEST.MF -SimpleMatch -Pattern "Bundle-Version: $version")) {throw 'Version mismatch'}
New-Item -ItemType Directory -Path "$config/org.eclipse.equinox.simpleconfigurator","$source/plugins","$source/features",$site,"$work/classes" | Out-Null
$bundles = @{}
Get-Content "$Edt/configuration/org.eclipse.equinox.simpleconfigurator/bundles.info" | ForEach-Object {
    if ($_.StartsWith('#')) { $_; return }
    $parts = $_.Split(',')
    if ($parts.Length -ne 5) {throw "Invalid entry $_"}
    $uri = [uri]::new([uri]::new("$Edt/"),$parts[2])
    if (!$bundles.ContainsKey($parts[0])) { $bundles[$parts[0]] = $uri.LocalPath }
    else { $bundles[$parts[0]+":"+ $parts[1]] = $uri.LocalPath }
    if ($parts[0] -notmatch '^(org\.eclipse\.(equinox|core|osgi|ecf|compare\.core)|org\.apache\.|org\.osgi\.|org\.tukaani\.|org\.sat4j\.|org\.slf4j\.|org\.bouncycastle\.|bc|com\.google\.|javax\.|jakarta\.|com\.ibm\.icu)') {return}
    if ($parts[0] -match '(\.ui($|\.)|\.externaltools|\.http\.jetty|\.jsp\.|\.httpclient5\.win32)') {return}
    $parts[2] = $uri.AbsoluteUri
    if ($parts[0] -notin @('org.eclipse.equinox.simpleconfigurator','org.eclipse.equinox.common','org.eclipse.core.runtime','org.eclipse.equinox.ds','org.apache.felix.scr','org.eclipse.equinox.event')) { $parts[4]='false' }
    $parts -join ','
} | Set-Content "$config/org.eclipse.equinox.simpleconfigurator/bundles.info" -Encoding utf8NoBOM
$framework = ([uri]$bundles['org.eclipse.osgi']).AbsoluteUri
$starter = ([uri]$bundles['org.eclipse.equinox.simpleconfigurator']).AbsoluteUri
@"
osgi.configuration.cascaded=false
osgi.framework=$framework
osgi.bundles=reference:$starter@1:start
osgi.bundles.defaultStartLevel=4
org.eclipse.equinox.simpleconfigurator.configUrl=file:org.eclipse.equinox.simpleconfigurator/bundles.info
"@ | Set-Content "$config/config.ini" -Encoding ascii
function Invoke-JdkTool([string]$Tool, [string[]]$Arguments) {
    & "$JdkBin/$Tool.exe" @Arguments
    if ($LASTEXITCODE) {throw "$Tool failed: $LASTEXITCODE"}
}
$cp = $bundles.Values | Where-Object { $_ -like '*.jar' -and $_ -notmatch '\.nl_' }
$cp -join ';' | ForEach-Object { '"'+$_.Replace('\','/')+'"' } | Set-Content "$work/cp.txt" -Encoding utf8NoBOM
Invoke-JdkTool javac (@('-proc:none','-encoding','UTF-8','--release','17','-cp',"@$work/cp.txt",'-d',"$work/classes") + (Get-ChildItem src -Recurse -Filter *.java).FullName)
New-Item -ItemType Directory "$work/tests" | Out-Null
Invoke-JdkTool javac (@('-proc:none','-encoding','UTF-8','--release','17','-cp',"@$work/cp.txt",'-d',"$work/tests") + (Get-ChildItem src,tests -Recurse -Filter *.java).FullName)
('"'+("$work/tests;"+($cp -join ';')).Replace('\','/')+'"') | Set-Content "$work/testcp.txt" -Encoding utf8NoBOM
foreach ($test in 'TransferTest','LocalGitTest','TaskUpdateTest','StructureTest','FormBindingsTest','MetadataLinksTest','ReviewTest','WizardPlanTest','WizardSmokeTest') {
    Invoke-JdkTool java @('-cp',"@$work/testcp.txt","$id.$test")
}
Invoke-JdkTool jar @('cfm',"$source/plugins/$($id)_$version.jar",'META-INF/MANIFEST.MF','-C',"$work/classes",'.','plugin.xml')
Invoke-JdkTool jar @('cf',"$source/features/$id.feature_$version.jar",'-C','packaging','feature.xml')
function Invoke-Publisher([string]$App,[string[]]$Options) {
    Invoke-JdkTool java (@('-jar',$bundles['org.eclipse.equinox.launcher'],'-install',$Edt,'-configuration',$config,'-data',"$work/data",'-nosplash','-consoleLog','-application',"org.eclipse.equinox.p2.$App")+$Options)
}
$location = ([uri]$site).AbsoluteUri
Invoke-Publisher publisher.FeaturesAndBundlesPublisher @('-metadataRepository',$location,'-artifactRepository',$location,'-source',$source,'-publishArtifacts','-compress')
Invoke-Publisher publisher.CategoryPublisher @('-metadataRepository',$location,'-categoryQualifier','migrator','-categoryDefinition',([uri](Resolve-Path packaging/category.xml).Path).AbsoluteUri,'-compress')
Invoke-Publisher director @('-repository',$location,'-list')
@"
version=1
metadata.repository.factory.order=content.xml,!
artifact.repository.factory.order=artifacts.xml,!
"@ | Set-Content "$site/p2.index" -Encoding ascii
Compress-Archive -Path "$site/*" -DestinationPath "$work/edt-extension-migrator-$version.zip"
Write-Output $site
