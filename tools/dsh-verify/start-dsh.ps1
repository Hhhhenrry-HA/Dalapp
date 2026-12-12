# 启动隔离的 DSH 测试实例（与日常 DSH 数据分开）。
# 前提：E:\dalapp-dshtest 下已装 Node 24.24 与 @deepseek-ai/dsh（见 docs/dev/DSH_REMOTE.md 第 3 节）。
param(
    [string]$BindHost = '192.168.1.6',
    [int]$Port = 47811,
    [string]$Root = 'E:\dalapp-dshtest'
)
$env:DSH_HOME = "$Root\home"
$env:MOCK_API_KEY = 'mock-key'
$env:NO_PROXY = '127.0.0.1,localhost'
$node = Get-ChildItem $Root -Directory -Filter 'node-v24*' | Select-Object -First 1
New-Item -ItemType Directory -Force "$Root\ws" | Out-Null
Set-Location "$Root\ws"
& "$($node.FullName)\node.exe" "$Root\pkg\node_modules\@deepseek-ai\dsh\lib\bin.js" --profile web --no-open --host $BindHost --port $Port
