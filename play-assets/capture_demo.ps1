<#
Repeatable ZoomTap demo screenshot capture for one emulator/form-factor.

Seeds the Demo magnify profile (screenshot capture mode), enables accessibility, starts the overlay,
launches the demo app underneath, and captures a screenshot.

Usage:
  powershell -File capture_demo.ps1 -Serial emulator-5556 -Device phone -W 1080 -H 2400 -Rot 0 -Out out.png [-Edit]

  -Edit  also enter edit mode (shows the source boxes + connector lines) before capturing.
#>
param(
  [Parameter(Mandatory=$true)][string]$Serial,
  [Parameter(Mandatory=$true)][string]$Device,
  [Parameter(Mandatory=$true)][int]$W,
  [Parameter(Mandatory=$true)][int]$H,
  [Parameter(Mandatory=$true)][int]$Rot,
  [Parameter(Mandatory=$true)][string]$Out,
  [switch]$Edit
)

$ErrorActionPreference = "Stop"
$pkg = "com.precisionbuttons"
$accSvc = "$pkg/com.precisionbuttons.app.service.KeyAccessibilityService"
$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$prefs = Join-Path $here "demo_prefs_$Device.xml"

function Dump-Ui($name) {
  adb -s $Serial shell uiautomator dump /sdcard/$name | Out-Null
  return (adb -s $Serial shell cat /sdcard/$name) -join "`n"
}

Write-Host "== generate prefs =="
python (Join-Path $here "gen_magnify_prefs.py") $Device $W $H $Rot $prefs

Write-Host "== force-stop + reseed prefs =="
adb -s $Serial shell am force-stop $pkg
$uid = (adb -s $Serial shell "stat -c '%U' /data/data/$pkg").Trim()
adb -s $Serial push $prefs /data/local/tmp/pb.xml | Out-Null
$dst = "/data/data/$pkg/shared_prefs/precisionbuttons_prefs.xml"
adb -s $Serial shell "mkdir -p /data/data/$pkg/shared_prefs; cp /data/local/tmp/pb.xml $dst; chown ${uid}:${uid} $dst; chmod 660 $dst; restorecon $dst"

Write-Host "== enable accessibility (after force-stop) =="
adb -s $Serial shell settings put secure enabled_accessibility_services $accSvc
adb -s $Serial shell settings put secure accessibility_enabled 1
adb -s $Serial shell appops set $pkg SYSTEM_ALERT_WINDOW allow
adb -s $Serial shell pm grant $pkg android.permission.POST_NOTIFICATIONS 2>$null

Write-Host "== launch app + Start overlay =="
adb -s $Serial shell am start -n "$pkg/com.precisionbuttons.app.MainActivity" | Out-Null
Start-Sleep 2
$ui = Dump-Ui "ui.xml"
$m = [regex]::Match($ui, 'text="Start overlay"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
if ($m.Success) {
  $cx = [int](([int]$m.Groups[1].Value + [int]$m.Groups[3].Value)/2)
  $cy = [int](([int]$m.Groups[2].Value + [int]$m.Groups[4].Value)/2)
  Write-Host "   tapping Start overlay at $cx,$cy"
  adb -s $Serial shell input tap $cx $cy
} else {
  Write-Host "   (Start overlay button not found - overlay may already be running)"
}
Start-Sleep 2
# Grant a POST_NOTIFICATIONS dialog if it pops up.
$ui2 = Dump-Ui "ui2.xml"
$ma = [regex]::Match($ui2, 'resource-id="com.android.permissioncontroller:id/permission_allow_button"[^>]*bounds="\[(\d+),(\d+)\]\[(\d+),(\d+)\]"')
if ($ma.Success) {
  $ax = [int](([int]$ma.Groups[1].Value + [int]$ma.Groups[3].Value)/2)
  $ay = [int](([int]$ma.Groups[2].Value + [int]$ma.Groups[4].Value)/2)
  Write-Host "   granting notifications at $ax,$ay"
  adb -s $Serial shell input tap $ax $ay
  Start-Sleep 1
}

Write-Host "== launch demo underneath =="
adb -s $Serial shell am start -n "com.zoomtap.demo/.DemoActivity" | Out-Null
Start-Sleep 3

if ($Edit) {
  Write-Host "== enter edit mode =="
  adb -s $Serial shell am start-service -n "$pkg/com.precisionbuttons.app.service.OverlayService" -a "com.precisionbuttons.app.ENTER_EDIT" | Out-Null
  Start-Sleep 2
}

# The accessibility screenshot loop can stall on the system rate-limit and freeze on a stale frame,
# so force a couple of fresh refreshes (spaced past the ~450ms rate-limit) to grab the demo content.
Write-Host "== force fresh magnify refresh =="
adb -s $Serial shell am start-service -n "$pkg/com.precisionbuttons.app.service.OverlayService" -a "com.precisionbuttons.app.REFRESH" | Out-Null
Start-Sleep 2
adb -s $Serial shell am start-service -n "$pkg/com.precisionbuttons.app.service.OverlayService" -a "com.precisionbuttons.app.REFRESH" | Out-Null
Start-Sleep 2

Write-Host "== capture $Out =="
adb -s $Serial shell screencap -p /sdcard/pb_shot.png
adb -s $Serial pull /sdcard/pb_shot.png $Out | Out-Null
Write-Host "wrote $Out"
