# 用模拟器驱动 Dalapp 界面：截图、列出可见元素、按文字/描述点击、输入文字。
# 用法：. D:\dalapp\tools\ui.ps1  然后调用 Shot / Ui / Tap / TypeText / Key
$script:adb = 'D:\Android\Sdk\platform-tools\adb.exe'
$script:shotDir = 'D:\dalapp\.uitest'
New-Item -ItemType Directory -Force $script:shotDir | Out-Null

function Shot([string]$name) {
    $remote = '/sdcard/__shot.png'
    & $script:adb shell screencap -p $remote | Out-Null
    $path = Join-Path $script:shotDir "$name.png"
    & $script:adb pull $remote $path 2>&1 | Out-Null
    $path
}

function Get-UiNodes {
    & $script:adb shell uiautomator dump /sdcard/__ui.xml 2>&1 | Out-Null
    $local = Join-Path $script:shotDir '__ui.xml'
    & $script:adb pull /sdcard/__ui.xml $local 2>&1 | Out-Null
    [xml]$x = Get-Content $local -Raw -Encoding UTF8
    $x.SelectNodes('//node') | ForEach-Object {
        if ($_.bounds -match '\[(\d+),(\d+)\]\[(\d+),(\d+)\]') {
            [pscustomobject]@{
                Text      = $_.text
                Desc      = $_.'content-desc'
                Clickable = $_.clickable -eq 'true'
                X         = [int](([int]$Matches[1] + [int]$Matches[3]) / 2)
                Y         = [int](([int]$Matches[2] + [int]$Matches[4]) / 2)
                Bounds    = $_.bounds
            }
        }
    }
}

# 列出有文字或描述的元素
function Ui {
    Get-UiNodes | Where-Object { $_.Text -or $_.Desc } |
        ForEach-Object { '{0,-28} {1,-22} ({2},{3}){4}' -f $_.Text, $_.Desc, $_.X, $_.Y, $(if ($_.Clickable) { ' *' } else { '' }) }
}

# 按文字或描述点击（完全匹配优先，否则包含匹配；-Index 选第几个）
function Tap([string]$label, [int]$Index = 0) {
    $nodes = Get-UiNodes
    $hit = @($nodes | Where-Object { $_.Text -eq $label -or $_.Desc -eq $label })
    if ($hit.Count -eq 0) { $hit = @($nodes | Where-Object { ($_.Text -and $_.Text.Contains($label)) -or ($_.Desc -and $_.Desc.Contains($label)) }) }
    if ($hit.Count -le $Index) { throw "找不到：$label" }
    $n = $hit[$Index]
    & $script:adb shell input tap $n.X $n.Y
    Start-Sleep -Milliseconds 700
    "tap '$label' at ($($n.X),$($n.Y))"
}

function TapXY([int]$x, [int]$y) { & $script:adb shell input tap $x $y; Start-Sleep -Milliseconds 700 }

# 输入 ASCII 文字（adb input text 不支持中文）
function TypeText([string]$text) {
    $escaped = $text -replace ' ', '%s' -replace '([&|<>;()$`\\"''])', '\$1'
    & $script:adb shell input text $escaped
    Start-Sleep -Milliseconds 400
}

function Key([string]$code) { & $script:adb shell input keyevent $code; Start-Sleep -Milliseconds 500 }

function Swipe([int]$x1, [int]$y1, [int]$x2, [int]$y2, [int]$ms = 300) { & $script:adb shell input swipe $x1 $y1 $x2 $y2 $ms; Start-Sleep -Milliseconds 600 }
