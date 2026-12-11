# ============================================================================
# DeepSeek Harness - 自动安装与启动脚本（Windows / PowerShell）
#
# 用法：
#   powershell -NoProfile -ExecutionPolicy Bypass -File .\install\auto_install.ps1
#
# 支持两种部署方式：
#   1) Docker   - 自动检测/安装 Docker + Compose，再 compose 一键起
#   2) 本机直装 - 自选是否使用 MySQL / Redis，检测并安装缺失项，
#                 然后打包后端、初始化数据库、启动前后端
#
# 设计要点：
#   · 幂等：重复执行只补缺失步骤，不推翻已有环境；
#   · 可回退：任一步失败都给出明确的「接下来该做什么」；
#   · 与 auto_install.bash 逻辑一一对应（只有命令不同），改动时请同步两个文件；
#   · 本文件存为 UTF-8 with BOM：Windows PowerShell 5.1 会把无 BOM 的 UTF-8
#     当 ANSI 读，中文全部乱码。
# ============================================================================

[CmdletBinding()]
param(
    [ValidateSet('', 'docker', 'native')]
    [string]$Mode = '',

    [string]$RepoUrl = 'https://gitee.com/bingbingyihao/deepseek-harness.git',
    [string]$ArchiveUrl = 'https://gitee.com/bingbingyihao/deepseek-harness/repository/archive/master.zip',
    [string]$Branch = 'master',
    [string]$InstallDir = '',

    [ValidateSet('', 'mysql', 'h2')]
    [string]$Database = '',
    [ValidateSet('', 'redis', 'memory')]
    [string]$Cache = '',

    [string]$DbHost = '127.0.0.1',
    [int]$DbPort = 3306,
    [string]$DbUser = 'root',
    [string]$DbPassword = '',
    [string]$DbName = 'deepseek_harness',
    [string]$RedisHost = '127.0.0.1',
    [int]$RedisPort = 6379,
    [string]$RedisPassword = '',

    [int]$FrontendPort = 8080,
    [string]$BindIp = '127.0.0.1',
    [string]$ApiKey = '',

    [switch]$CheckOnly,
    [switch]$Yes,
    [switch]$NoClone,
    [switch]$ForceBuild
)

$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------------------
# 控制台编码：PS 5.1 在中文 Windows 上默认用 GBK 写控制台，
# 不设这个的话脚本里的中文和符号全部显示成问号。
# ---------------------------------------------------------------------------
try {
    $utf8 = New-Object System.Text.UTF8Encoding($false)
    [Console]::OutputEncoding = $utf8
    [Console]::InputEncoding = $utf8
    $OutputEncoding = $utf8
} catch {
    # 无控制台宿主（如某些 CI）会失败，不影响主流程
}

$script:ProjectRoot = ''
$script:LogFile = Join-Path $env:TEMP ("dsh-install-{0}.log" -f (Get-Date -Format 'yyyyMMdd-HHmmss'))
$script:StepNo = 0
$script:TotalSteps = 7
# ===========================================================================
# 输出与交互工具
# ===========================================================================

function Write-Banner {
    param([string]$Text)
    Write-Host ''
    Write-Host ('=' * 74) -ForegroundColor DarkCyan
    Write-Host "  $Text" -ForegroundColor Cyan
    Write-Host ('=' * 74) -ForegroundColor DarkCyan
}

function Write-Step {
    param([string]$Text)
    $script:StepNo++
    Write-Host ''
    Write-Host "[$script:StepNo/$script:TotalSteps] $Text" -ForegroundColor Cyan
}

function Write-Ok   { param([string]$Text) Write-Host "  [OK]   $Text" -ForegroundColor Green }
function Write-Info { param([string]$Text) Write-Host "  [信息] $Text" -ForegroundColor Gray }
function Write-Warn { param([string]$Text) Write-Host "  [注意] $Text" -ForegroundColor Yellow }
function Write-Err  { param([string]$Text) Write-Host "  [失败] $Text" -ForegroundColor Red }

# 致命错误：打印定位建议后退出。
# 不用 throw：PS 5.1 的 throw 会把整段调用栈糊在用户面前，
# 对「装个软件」这种场景毫无帮助，真正该看的是那句建议。
function Exit-WithError {
    param([string]$Message, [string]$Hint = '')
    Write-Host ''
    Write-Host ('-' * 74) -ForegroundColor Red
    Write-Host "  安装中止：$Message" -ForegroundColor Red
    if ($Hint) {
        Write-Host ''
        Write-Host '  建议：' -ForegroundColor Yellow
        foreach ($line in ($Hint -split "`n")) {
            Write-Host "  $line" -ForegroundColor Yellow
        }
    }
    if ($script:LogFile -and (Test-Path $script:LogFile)) {
        Write-Host ''
        Write-Host "  完整日志：$script:LogFile" -ForegroundColor DarkGray
    }
    Write-Host ('-' * 74) -ForegroundColor Red
    Write-Host ''
    exit 1
}

function Test-CommandExists {
    param([string]$Name)
    return [bool](Get-Command $Name -ErrorAction SilentlyContinue)
}

# 进程/服务级判断：很多软件（MySQL、Redis 的 Windows 移植版）装好后
# 并不会进 PATH，用 Get-Command 会误判成「未安装」——
# 实测本机 mysqld 与 redis-server 都在跑，但 where 找不到它们。
# 安装决策必须基于「是否真的有进程在跑」，否则会重复安装一遍。
function Test-ProcessRunning {
    param([string[]]$Names)
    foreach ($n in $Names) {
        $p = Get-Process -Name $n -ErrorAction SilentlyContinue
        if ($p) { return $true }
    }
    return $false
}

function Test-ServicePresent {
    param([string[]]$Names)
    foreach ($n in $Names) {
        if (Get-Service -Name $n -ErrorAction SilentlyContinue) { return $true }
    }
    return $false
}

# 执行命令并把输出落日志，便于失败后排查（用户看不到滚过去的几百行）
#
# 【必须临时降级 ErrorActionPreference，不能省】
# 原生程序（git / mvn / npm / docker / winget）会把进度与告警写到 stderr，
# 例如 git clone 的 "Cloning into '...'..."。
# 在 $ErrorActionPreference='Stop' 下，2>&1 会把这类 stderr 包装成 ErrorRecord，
# 进而被当成「终止性错误」直接抛出 —— 于是明明命令能成功，脚本却在第一行
# 进度输出处崩掉，报出一句莫名其妙的「未预期的错误：Cloning into '...'」。
# 这里改为 Continue 只收集文本，真实成败仍由 $LASTEXITCODE 判断。
function Invoke-Logged {
    param(
        [Parameter(Mandatory = $true)][scriptblock]$Command,
        [string]$What = 'command'
    )

    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $output = & $Command 2>&1
    } catch {
        # 真·终止性异常（如可执行文件不存在）：当作失败返回，交给调用方处理
        if ($script:LogFile) {
            ("`n### $What (threw: $($_.Exception.Message))`n") |
                Out-File -FilePath $script:LogFile -Append -Encoding utf8
        }
        return @{ Output = @($_.Exception.Message); Code = 1 }
    } finally {
        $ErrorActionPreference = $prevEap
    }

    $code = $LASTEXITCODE
    if ($null -eq $code) { $code = 0 }

    # 把 ErrorRecord 摊平成可读文本，日志里不出现 "System.Management.Automation..."
    $lines = foreach ($item in $output) {
        if ($item -is [System.Management.Automation.ErrorRecord]) { $item.Exception.Message }
        elseif ($item -is [System.Management.Automation.WarningRecord]) { $item.Message }
        else { [string]$item }
    }
    $text = ($lines -join "`n")

    if ($script:LogFile) {
        ("`n### $What (exit=$code)`n" + $text + "`n") |
            Out-File -FilePath $script:LogFile -Append -Encoding utf8
    }
    return @{ Output = $output; Code = $code }
}

# ---------------------------------------------------------------------------
# 长任务执行：实时输出 + 空闲心跳
# ---------------------------------------------------------------------------
#
# 【为什么需要它】
# Invoke-Logged 是「先全收完再返回」：docker compose build 要 5~15 分钟，
# 这期间控制台一个字都没有，用户完全不知道是在下载、编译，还是已经卡死。
# 本函数让子进程输出直接流到控制台（天然逐行实时），同时在「一段时间没有
# 新内容」时打印一次心跳（已运行时长 + 旋转指示），让用户知道脚本还活着。
#
# 【为什么是「不重定向 + 轮询 HasExited」这个看起来最朴素的写法】
# 其它几种写法在 PS 5.1 上都有硬伤，踩过才定下来：
#   a) `& cmd 2>&1 | ForEach-Object`：同步阻塞，拿不到「空闲多久」，做不出心跳。
#   b) Start-Process -RedirectStandard* + 轮询临时文件：心跳可行，但
#      $proc.ExitCode 在本环境恒为 $null（PowerShell 已知缺陷），
#      于是「构建失败」会被误判成成功 —— 这是会掩盖真故障的严重问题。
#   c) Diagnostics.Process + BeginOutputReadLine（异步事件）：退出码可靠，
#      但 PowerShell 的 scriptblock 不能作为 .NET 事件委托在后台线程执行，
#      会抛「此线程中没有可用于运行脚本的运行空间」并让整个进程崩溃。
#   d) Diagnostics.Process + RedirectStandardOutput（同步读）：先读完 stdout
#      再读 stderr 会死锁（两个缓冲区互相等），且期间无法做心跳。
# 最终方案：Process 不重定向 —— 子进程直接写控制台，实时性最好；
# 主线程只负责轮询 HasExited 并打心跳；退出码在进程结束后读，稳定可靠。
#
# 代价：无法在这里捕获输出写进日志文件（输出已经直接进控制台了）。
# 需要留存完整输出的场景，请在排障时用 `docker compose logs` / `mvn ... > log`。
function Invoke-Streaming {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [string[]]$Arguments = @(),
        [string]$What = 'command',
        # 空闲多少秒后打印一次心跳
        [int]$HeartbeatSec = 5,
        [string]$WorkingDirectory = ''
    )

    $startTime = Get-Date

    $argList = ($Arguments | ForEach-Object {
        if ($_ -match '[\s"]') { '"' + ($_ -replace '"', '\"') + '"' } else { $_ }
    }) -join ' '

    # ---------------------------------------------------------------------
    # 解析真正可执行的文件
    # ---------------------------------------------------------------------
    # 这里不能简单用 Get-Command 的 Source：Windows 上同名命令常有多个载体，
    # 而 PowerShell 的默认优先级对 CreateProcess 并不合适。
    #
    # 实测本机 `Get-Command npm` 返回的是 npm.ps1（ExternalScript），
    # 拿它给 ProcessStartInfo 会直接报
    #   「指定的可执行文件不是此操作系统平台的有效应用程序」
    # —— .ps1 是脚本、不是可执行体，CreateProcess 当然起不来。
    # 而同一个目录下其实还有 npm.cmd，那才是能跑的。
    #
    # 因此按「可执行优先级」自己挑：
    #   .exe → 直接执行
    #   .cmd / .bat → 经 cmd.exe /c 转一手
    #   .ps1 → 经 powershell.exe 执行（最后手段，仍比直接报错好）
    $exePath = $null
    $resolved = $null

    # 【只接受「真·可执行文件」，绝不能落到目录或脚本上】
    #
    # 这里踩过一个坑：判断写成 `Test-Path $FilePath` 时，
    # 因为 PowerShell 会把相对路径按当前目录解析，而本项目根目录下恰好有个
    # docker/ 目录（放 Dockerfile 的）。于是 `docker` 命中了那个目录，
    # 把目录路径交给 ProcessStartInfo 就报
    #   「使用"0"个参数调用"Start"时发生异常:Access is denied」
    # —— 报错信息完全看不出是「把目录当程序启动」。
    #
    # 现在的判定顺序：
    #   1) PowerShell 的当前位置不能参与命令解析 —— 必须是「显式路径」才认，
    #      即含路径分隔符或已有扩展名的才当文件路径处理；
    #   2) 命中项必须是文件（-not PSIsContainer），目录一律跳过；
    #   3) 优先从 PATH 里找（Get-Command），按 .exe > .cmd/.bat > 其它 挑载体。
    $exePath = $null
    $resolved = $null

    $looksLikePath = ($FilePath -match '[\\/]') -or ($FilePath -match '\.[A-Za-z0-9]+$')

    if ($looksLikePath) {
        # 显式路径：必须存在且是文件
        $item = Get-Item -LiteralPath $FilePath -ErrorAction SilentlyContinue
        if ($item -and -not $item.PSIsContainer) {
            $resolved = $item.FullName
        } else {
            Write-Warn "$What 启动失败：$FilePath 不是一个可执行文件"
            return @{ Code = 1; Output = @() }
        }
    }

    if (-not $resolved) {
        $cands = @(Get-Command $FilePath -All -ErrorAction SilentlyContinue |
                   Where-Object { $_.Source -and -not (Test-Path -LiteralPath $_.Source -PathType Container) })
        if (-not $cands -or $cands.Count -eq 0) {
            Write-Warn "$What 启动失败：找不到命令 $FilePath（请确认它已安装并在 PATH 中）"
            return @{ Code = 1; Output = @() }
        }
        # 优先 .exe，其次 .cmd/.bat，最后才考虑 .ps1 之类
        $exe  = $cands | Where-Object { $_.Source -match '\.exe$' }        | Select-Object -First 1
        $btch = $cands | Where-Object { $_.Source -match '\.(cmd|bat)$' }  | Select-Object -First 1
        $pick = if ($exe) { $exe } elseif ($btch) { $btch } else { $cands[0] }
        $resolved = $pick.Source
        if (-not $resolved) { $resolved = $pick.Path }
    }

    if (-not $resolved) {
        Write-Warn "$What 启动失败：无法解析 $FilePath 的可执行文件"
        return @{ Code = 1; Output = @() }
    }

    if ($resolved -match '\.(cmd|bat)$') {
        # .cmd / .bat 不能直接 CreateProcess，必须经 cmd.exe 转一手
        $exePath = "$env:ComSpec"
        $argList = '/c "' + $resolved + '" ' + $argList
    } elseif ($resolved -match '\.ps1$') {
        # .ps1 只能由 powershell 执行
        $exePath = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
        if (-not $exePath) { $exePath = 'powershell.exe' }
        $argList = '-NoProfile -ExecutionPolicy Bypass -File "' + $resolved + '" ' + $argList
    } else {
        $exePath = $resolved
    }

    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $exePath
    $psi.Arguments = $argList
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $false
    $psi.RedirectStandardError = $false
    $psi.CreateNoWindow = $false
    # 【工作目录必须显式给】
    # Diagnostics.Process 的子进程默认继承「进程启动时」的目录，
    # 而不是 PowerShell 当前的 $PWD —— Push-Location 对它毫无影响。
    # 之前这里只在调用方传了 -WorkingDirectory 时才设置，于是
    # docker compose 去原始目录里找 docker-compose.yml 而报
    # "The system cannot find the file specified"。
    # 现在：调用方没传就用 PowerShell 的当前位置，与 `& cmd` 的行为对齐。
    if ($WorkingDirectory) {
        $psi.WorkingDirectory = $WorkingDirectory
    } else {
        try { $psi.WorkingDirectory = (Get-Location).Path } catch { }
    }

    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi

    Write-Host ''
    try {
        if (-not $proc.Start()) {
            Write-Warn "$What 启动失败"
            return @{ Code = 1; Output = @() }
        }
    } catch {
        Write-Warn "$What 启动失败：$($_.Exception.Message)"
        return @{ Code = 1; Output = @($_.Exception.Message) }
    }

    # 主线程只做一件事：轮询 + 心跳。子进程输出已经直接进控制台。
    $spin = @('|', '/', '-', '\')
    $spinIdx = 0
    $lastMark = Get-Date
    $beatShown = $false

    while (-not $proc.HasExited) {
        $now = Get-Date
        if (($now - $lastMark).TotalSeconds -ge $HeartbeatSec) {
            $elapsed = $now - $startTime
            $mm = [int]$elapsed.TotalMinutes
            $ss = $elapsed.Seconds
            if ($beatShown) { Write-Host ("`r" + (' ' * 78) + "`r") -NoNewline }
            Write-Host ("  正在$What … 已运行 {0:00}:{1:00}  {2}" -f $mm, $ss, $spin[$spinIdx]) -NoNewline
            $spinIdx = ($spinIdx + 1) % $spin.Length
            $beatShown = $true
            $lastMark = $now
        }
        Start-Sleep -Milliseconds 250
    }

    $proc.WaitForExit()
    if ($beatShown) { Write-Host '' }

    $code = $proc.ExitCode
    $proc.Dispose()

    $elapsedSec = [int]((Get-Date) - $startTime).TotalSeconds
    if ($script:LogFile) {
        ("`n### $What (exit=$code, ${elapsedSec}s) —— 输出已直接打印到控制台`n") |
            Out-File -FilePath $script:LogFile -Append -Encoding utf8
    }

    return @{ Code = $code; Output = @() }
}

# 非交互（-Yes）时不阻塞：直接取默认值
function Read-Choice {
    param(
        [string]$Prompt,
        [string[]]$Options,
        [int]$Default = 1
    )
    if ($Yes) {
        Write-Info "非交互模式，自动选择：$($Options[$Default - 1])"
        return $Default
    }
    while ($true) {
        Write-Host ''
        for ($i = 0; $i -lt $Options.Count; $i++) {
            Write-Host ("    {0}) {1}" -f ($i + 1), $Options[$i])
        }
        $hint = if ($Default -gt 0) { " [默认 $Default]" } else { '' }
        Write-Host "  ${Prompt}${hint} : " -NoNewline
        $raw = Read-Host
        if ([string]::IsNullOrWhiteSpace($raw)) {
            if ($Default -gt 0) { return $Default }
            continue
        }
        $n = 0
        if ([int]::TryParse($raw.Trim(), [ref]$n) -and $n -ge 1 -and $n -le $Options.Count) {
            return $n
        }
        Write-Warn "请输入 1-$($Options.Count) 之间的序号"
    }
}

function Read-Value {
    param(
        [string]$Prompt,
        [string]$Default = '',
        [switch]$Secret,
        [switch]$AllowEmpty
    )
    if ($Yes -and ($Default -or $AllowEmpty)) { return $Default }
    $hint = if ($Default) { " [默认 $Default]" } else { '' }
    while ($true) {
        Write-Host "  ${Prompt}${hint} : " -NoNewline
        $raw = ''
        if ($Secret) {
            $secure = Read-Host -AsSecureString
            $bstr = [Runtime.InteropServices.Marshal]::SecureStringToBSTR($secure)
            try {
                $raw = [Runtime.InteropServices.Marshal]::PtrToStringAuto($bstr)
            } finally {
                [Runtime.InteropServices.Marshal]::ZeroFreeBSTR($bstr)
            }
            if ([string]::IsNullOrEmpty($raw)) { $raw = '' }
        } else {
            $raw = Read-Host
        }
        if ([string]::IsNullOrWhiteSpace($raw)) {
            if ($Default) { return $Default }
            if ($AllowEmpty) { return '' }
            Write-Warn '此项不能为空，请重新输入'
            continue
        }
        return $raw.Trim()
    }
}

function Test-PortOpen {
    param([string]$TargetHost, [int]$Port, [int]$TimeoutMs = 2000)
    $client = New-Object System.Net.Sockets.TcpClient
    try {
        $iar = $client.BeginConnect($TargetHost, $Port, $null, $null)
        if (-not $iar.AsyncWaitHandle.WaitOne($TimeoutMs)) { return $false }
        $client.EndConnect($iar)
        return $true
    } catch {
        return $false
    } finally {
        $client.Close()
    }
}

function Test-HttpOk {
    param([string]$Url, [int]$TimeoutSec = 5)
    try {
        $resp = Invoke-WebRequest -Uri $Url -UseBasicParsing -TimeoutSec $TimeoutSec
        return ($resp.StatusCode -ge 200 -and $resp.StatusCode -lt 400)
    } catch {
        return $false
    }
}
# ===========================================================================
# 第 1 步：检测系统环境
# ===========================================================================

function Get-SystemInfo {
    $os = [Environment]::OSVersion
    $isAdmin = $false
    try {
        $id = [Security.Principal.WindowsIdentity]::GetCurrent()
        $principal = New-Object Security.Principal.WindowsPrincipal($id)
        $isAdmin = $principal.IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)
    } catch {
        $isAdmin = $false
    }
    $caption = ''
    try {
        $caption = (Get-CimInstance Win32_OperatingSystem -ErrorAction Stop).Caption
    } catch {
        $caption = 'Windows'
    }
    # 架构优先用 RuntimeInformation：$env:PROCESSOR_ARCHITECTURE 在某些
    # 终端/服务宿主里是空的（实测 Windows Terminal + -NoProfile 下取不到），
    # 直接用它会让「架构」那一行显示成空括号。
    $arch = ''
    try {
        $arch = [System.Runtime.InteropServices.RuntimeInformation]::OSArchitecture.ToString()
    } catch {
        $arch = $env:PROCESSOR_ARCHITECTURE
    }
    if (-not $arch) { $arch = 'Unknown' }

    return [pscustomobject]@{
        Caption   = $caption
        Version   = $os.Version.ToString()
        Arch      = $arch
        IsAdmin   = $isAdmin
        PSVersion = $PSVersionTable.PSVersion.ToString()
    }
}

function Show-SystemInfo {
    $info = Get-SystemInfo
    Write-Info "操作系统  : $($info.Caption)"
    Write-Info "版本      : $($info.Version)  ($($info.Arch))"
    Write-Info "PowerShell: $($info.PSVersion)"
    if ($info.IsAdmin) {
        Write-Info '当前权限  : 管理员（可自动安装系统组件）'
    } else {
        Write-Warn '当前权限  : 普通用户。自动安装 Docker / MySQL 需要管理员权限，届时会弹 UAC'
    }

    # 只做展示：装不装由后面的分支按需决定，这里不擅自改动系统
    Write-Host ''
    Write-Info '已安装的工具与服务：'
    $rows = @(
        @{ Label = 'Git';   Ok = (Test-CommandExists 'git') },
        @{ Label = 'Docker';Ok = (Test-CommandExists 'docker') },
        @{ Label = 'JDK';   Ok = ((Get-JavaMajorVersion) -ge 17) },
        @{ Label = 'Node.js'; Ok = (Test-CommandExists 'node') },
        @{ Label = 'Maven'; Ok = (Test-CommandExists 'mvn') },
        @{ Label = 'MySQL'; Ok = ((Test-ProcessRunning @('mysqld')) -or
                                 (Test-ServicePresent @('MySQL80','MySQL','MySQL57')) -or
                                 (Test-CommandExists 'mysql')) },
        @{ Label = 'Redis'; Ok = ((Test-ProcessRunning @('redis-server','memurai')) -or
                                 (Test-ServicePresent @('Redis','Memurai')) -or
                                 (Test-CommandExists 'redis-server')) }
    )
    foreach ($r in $rows) {
        if ($r.Ok) {
            Write-Host ("    {0,-12} 已安装" -f $r.Label) -ForegroundColor Green
        } else {
            Write-Host ("    {0,-12} 未安装" -f $r.Label) -ForegroundColor DarkGray
        }
    }
    return $info
}

# ===========================================================================
# 第 2 步：获取项目源码
# ===========================================================================

function Test-InProjectRoot {
    param([string]$Path)
    if ([string]::IsNullOrWhiteSpace($Path)) { return $false }
    if (-not (Test-Path $Path)) { return $false }
    return (Test-Path (Join-Path $Path 'docker-compose.yml')) -and
           (Test-Path (Join-Path $Path 'backend')) -and
           (Test-Path (Join-Path $Path 'frontend'))
}

function Get-DefaultInstallDir {
    if ($env:LOCALAPPDATA) { return (Join-Path $env:LOCALAPPDATA 'DeepSeekHarness') }
    return (Join-Path $HOME 'DeepSeekHarness')
}

# 下载文件到本地。
#
# 【为什么不用 Invoke-WebRequest】
# Gitee 的 repository/archive 接口会按 User-Agent 返回不同内容：
# 用 PowerShell 默认 UA 请求时，返回的是一个 46KB 的 HTML 提示页
# （HTTP 200，看不出异常），带 curl 的 UA 才给真正的 zip（11MB）。
# 实测 WebClient + 显式 UA 可以稳定拿到真实包。
#
# 另外下载完必须校验「是不是真的 zip」：只看文件大小容易漏，
# 因为错误页也有几十 KB，解压时才炸会更难定位。
function Invoke-FileDownload {
    param(
        [string]$Url,
        [string]$OutPath,
        [int]$TimeoutSec = 300
    )

    try {
        # 老版本 PowerShell 默认可能还是 TLS1.0，gitee 已不支持
        try {
            [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
        } catch { }

        $wc = New-Object System.Net.WebClient
        try {
            # 关键：伪装成 curl，否则 Gitee 回 HTML 而不是压缩包
            $wc.Headers.Add('User-Agent', 'curl/8.5.0')
            $wc.Headers.Add('Accept', '*/*')
            $wc.DownloadFile($Url, $OutPath)
        } finally {
            $wc.Dispose()
        }
    } catch {
        Write-Warn "下载失败：$($_.Exception.Message)"
        return $false
    }

    if (-not (Test-Path $OutPath)) { return $false }

    # 校验 zip 魔数 PK：拿到 HTML 错误页时这里就失败，
    # 从而正确落到 git clone 兜底分支，而不是把 HTML 当压缩包去解压。
    $sig = New-Object byte[] 4
    $n = 0
    try {
        $fs = [IO.File]::OpenRead($OutPath)
        try {
            $n = $fs.Read($sig, 0, 4)
        } finally {
            $fs.Close()
        }
    } catch {
        return $false
    }

    if ($n -lt 4 -or $sig[0] -ne 0x50 -or $sig[1] -ne 0x4B) {
        $size = (Get-Item $OutPath).Length
        Write-Warn "下载到的不是压缩包（$size 字节，可能被重定向到了提示页）"
        return $false
    }

    Write-Info ("下载完成（{0:N1} MB）" -f ((Get-Item $OutPath).Length / 1MB))
    return $true
}

function Expand-ProjectArchive {
    param([string]$ZipPath, [string]$TargetDir)
    Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
    $tmp = Join-Path $env:TEMP ("dsh-extract-{0}" -f (Get-Date -Format 'yyyyMMddHHmmss'))
    try {
        [IO.Compression.ZipFile]::ExtractToDirectory($ZipPath, $tmp)
        # Gitee/GitHub 的压缩包都带一层 <repo>-<branch>/ 目录，需要剥掉
        $inner = @(Get-ChildItem -Path $tmp -Directory)
        if ($inner.Count -lt 1) { throw '压缩包结构异常：没有找到内层目录' }
        foreach ($item in Get-ChildItem -Path $inner[0].FullName -Force) {
            $dest = Join-Path $TargetDir $item.Name
            if (Test-Path $dest) { Remove-Item $dest -Recurse -Force -ErrorAction SilentlyContinue }
            Move-Item -Path $item.FullName -Destination $dest -Force
        }
    } finally {
        Remove-Item -Path $tmp -Recurse -Force -ErrorAction SilentlyContinue
    }
}

<#
获取项目源码。三种情况：
  1) -NoClone 或当前已在项目根目录 -> 直接沿用；
  2) 目标目录已是有效项目         -> 复用（不重复下载）；
  3) 否则下载压缩包；失败再退到 git clone。

为什么优先压缩包而不是 git clone：
  压缩包只走一次 HTTP，不需要本地有 git；干净服务器上往往只有 Docker，
  clone 会白白多失败一轮。git 仍保留作兜底（压缩包地址变更时还能救）。
#>
function Get-ProjectSource {
    param([string]$TargetDir)

    $here = (Get-Location).Path
    if ($NoClone -or (Test-InProjectRoot $here)) {
        if (Test-InProjectRoot $here) {
            $script:ProjectRoot = $here
            Write-Ok "使用当前目录的项目代码：$here"
            return $here
        }
        Write-Warn '-NoClone 已指定，但当前目录不是项目根，改为按目标目录查找'
    }

    if ([string]::IsNullOrWhiteSpace($TargetDir)) { $TargetDir = Get-DefaultInstallDir }

    if (Test-InProjectRoot $TargetDir) {
        $script:ProjectRoot = $TargetDir
        Write-Ok "目标目录已有项目，直接复用：$TargetDir"
        return $TargetDir
    }

    if (-not (Test-Path $TargetDir)) {
        New-Item -ItemType Directory -Path $TargetDir -Force | Out-Null
        Write-Info "已创建安装目录：$TargetDir"
    } else {
        Write-Info "目标目录已存在，将下载到其中：$TargetDir"
    }

    # ---- 方式 A：压缩包 ----
    $zipPath = Join-Path $env:TEMP ("dsh-{0}.zip" -f (Get-Date -Format 'yyyyMMddHHmmss'))
    Write-Info '正在下载项目源码包（约 11MB）…'
    Write-Info "  来源：$ArchiveUrl"
    $ok = Invoke-FileDownload -Url $ArchiveUrl -OutPath $zipPath

    if ($ok) {
        Write-Info '下载完成，正在解压…'
        try {
            Expand-ProjectArchive -ZipPath $zipPath -TargetDir $TargetDir
            if (Test-InProjectRoot $TargetDir) {
                $script:ProjectRoot = $TargetDir
                Write-Ok "源码已就位：$TargetDir"
                Remove-Item -Path $zipPath -Force -ErrorAction SilentlyContinue
                return $TargetDir
            }
            Write-Warn '解压后目录结构不符合预期'
        } catch {
            Write-Warn "解压失败：$($_.Exception.Message)"
        } finally {
            Remove-Item -Path $zipPath -Force -ErrorAction SilentlyContinue
        }
    }

    # ---- 方式 B：git clone 兜底 ----
    if (Test-CommandExists 'git') {
        Write-Info "改用 git clone（分支 $Branch）…"
        $cloneTarget = Join-Path $TargetDir 'src'
        if (Test-Path $cloneTarget) { Remove-Item $cloneTarget -Recurse -Force -ErrorAction SilentlyContinue }
        $r = Invoke-Logged -What 'git clone' -Command {
            git clone --depth 1 --branch $Branch $RepoUrl $cloneTarget
        }
        if ($r.Code -eq 0 -and (Test-InProjectRoot $cloneTarget)) {
            $script:ProjectRoot = $cloneTarget
            Write-Ok "源码已克隆到：$cloneTarget"
            return $cloneTarget
        }
        Write-Warn 'git clone 同样失败'
    }

    Exit-WithError '无法获取项目源码' @"
请手动把仓库克隆或解压到指定目录，然后带上 -NoClone 重新执行：
  git clone $RepoUrl "$TargetDir"
  .\auto_install.ps1 -NoClone -InstallDir "$TargetDir"
如果本机无法访问代码托管站，可先在能联网的机器上下载源码包再拷过来。
"@
}
# ===========================================================================
# 第 3 步：Docker 模式
# ===========================================================================

# Docker 是否可用要分三层判断，缺一层都不算「能用」：
#   1) CLI 存在；2) daemon 在跑；3) compose 可用。
# 必须分开报错——只说「docker 不可用」用户不知道该装哪个、还是该启动它。
function Get-DockerStatus {
    $st = [pscustomobject]@{
        Cli         = (Test-CommandExists 'docker')
        Daemon      = $false
        Compose     = $false
        ComposeKind = ''
    }
    if (-not $st.Cli) { return $st }

    try {
        $null = docker info 2>&1
        $st.Daemon = ($LASTEXITCODE -eq 0)
    } catch {
        $st.Daemon = $false
    }
    if (-not $st.Daemon) { return $st }

    try {
        $null = docker compose version 2>&1
        if ($LASTEXITCODE -eq 0) {
            $st.Compose = $true
            $st.ComposeKind = 'docker compose'
        }
    } catch { }

    if (-not $st.Compose -and (Test-CommandExists 'docker-compose')) {
        try {
            $null = docker-compose version 2>&1
            if ($LASTEXITCODE -eq 0) {
                $st.Compose = $true
                $st.ComposeKind = 'docker-compose'
            }
        } catch { }
    }
    return $st
}

# 用 winget 安装 Docker Desktop。
# 为什么是 Desktop 而非 Engine：Windows 上没有原生 Engine，容器要靠 WSL2 后端，
# Desktop 是官方唯一受支持的组合。
function Install-DockerDesktop {
    Write-Info '准备安装 Docker Desktop…'
    if (-not (Test-CommandExists 'winget')) {
        Exit-WithError '当前系统没有 winget，无法自动安装 Docker Desktop' @"
请手动安装 Docker Desktop（需要 Windows 10 2004+ / Windows 11，并启用 WSL2）：
  https://www.docker.com/products/docker-desktop/
安装后启动它，等托盘图标显示 Running，再重新执行本脚本。
"@
    }

    $r = Invoke-Logged -What 'winget install Docker.DockerDesktop' -Command {
        winget install --id Docker.DockerDesktop -e --source winget `
            --accept-source-agreements --accept-package-agreements --silent
    }
    # winget 在「已安装但需重启」等场景也会返回非 0，因此不能只看退出码，
    # 还要再确认一次 CLI 是否可用。
    if ($r.Code -ne 0) {
        Write-Warn "winget 返回码 $($r.Code)，正在确认 Docker 是否已就位…"
    }

    # 让当前会话看到新装的 docker.exe（PATH 需要重新读取）
    try {
        $machinePath = [Environment]::GetEnvironmentVariable('Path', 'Machine')
        $userPath    = [Environment]::GetEnvironmentVariable('Path', 'User')
        $env:Path = "$machinePath;$userPath"
    } catch { }

    if (-not (Test-CommandExists 'docker')) {
        Exit-WithError 'Docker Desktop 安装未完成' @"
常见原因是需要重启系统，或需要开启 WSL2 / 虚拟化。请依次确认：
  1) 重启电脑；
  2) 启动 Docker Desktop，等状态变为 Running；
  3) 重新执行本脚本（可加 -Mode docker）。
手动下载：https://www.docker.com/products/docker-desktop/
"@
    }
    Write-Ok 'Docker CLI 已就位'
}

# 启动 Docker Desktop 并等 daemon 真正可用。
# 只 Start-Process 不够：进程起来到 daemon 能响应通常要 20~60 秒，
# 期间任何 docker 命令都失败。必须轮询到 docker info 成功为止。
function Start-DockerDaemon {
    param([int]$TimeoutSec = 180)

    $exe = $null
    $candidates = @(
        (Join-Path $env:ProgramFiles 'Docker\Docker\Docker Desktop.exe')
    )
    if (${env:ProgramFiles(x86)}) {
        $candidates += (Join-Path ${env:ProgramFiles(x86)} 'Docker\Docker\Docker Desktop.exe')
    }
    foreach ($cand in $candidates) {
        if ($cand -and (Test-Path $cand)) { $exe = $cand; break }
    }

    if (-not $exe) {
        Write-Warn '未找到 Docker Desktop 可执行文件，请手动启动它'
        return $false
    }

    Write-Info '正在启动 Docker Desktop（首次启动可能需要 1 分钟）…'
    try {
        Start-Process -FilePath $exe -ErrorAction Stop | Out-Null
    } catch {
        Write-Warn "启动失败：$($_.Exception.Message)"
        return $false
    }

    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $null = docker info 2>&1
        if ($LASTEXITCODE -eq 0) {
            Write-Ok 'Docker daemon 已就绪'
            return $true
        }
        Write-Host '.' -NoNewline
        Start-Sleep -Seconds 5
    }
    Write-Host ''
    Write-Warn "等待 $TimeoutSec 秒后 Docker 仍未就绪"
    return $false
}

# 确保 Docker + Compose 可用，必要时自动安装。
function Assert-DockerReady {
    $st = Get-DockerStatus

    if (-not $st.Cli) {
        Write-Warn '未检测到 Docker，开始安装'
        Install-DockerDesktop
        $st = Get-DockerStatus
    }

    if (-not $st.Daemon) {
        Write-Warn 'Docker 已安装但 daemon 未运行，尝试启动'
        if (-not (Start-DockerDaemon)) {
            Exit-WithError 'Docker daemon 无法启动' @"
请手动启动 Docker Desktop 并确认它处于 Running 状态，然后重新执行：
  .\auto_install.ps1 -Mode docker
若提示 WSL2 相关错误，在管理员 PowerShell 中执行：
  wsl --install
  wsl --update
"@
        }
        $st = Get-DockerStatus
    }

    if (-not $st.Compose) {
        Write-Warn '未检测到 compose，尝试安装'
        if (Test-CommandExists 'winget') {
            $null = Invoke-Logged -What 'winget install docker-compose' -Command {
                winget install --id Docker.DockerCompose -e --source winget `
                    --accept-source-agreements --accept-package-agreements --silent
            }
            try {
                $machinePath = [Environment]::GetEnvironmentVariable('Path', 'Machine')
                $userPath    = [Environment]::GetEnvironmentVariable('Path', 'User')
                $env:Path = "$machinePath;$userPath"
            } catch { }
        }
        $st = Get-DockerStatus
        if (-not $st.Compose) {
            Exit-WithError '缺少 docker compose' @"
Docker Desktop 通常自带 compose。请升级到较新版本，或手动安装 compose 插件：
  https://docs.docker.com/compose/install/
"@
        }
    }

    Write-Ok "Docker 就绪（$($st.ComposeKind)）"
    return $st
}

# ---------------------------------------------------------------------------
# .env 读写
#
# compose 用 ${MYSQL_ROOT_PASSWORD:?} 强制要求该变量，没有 .env 直接拒绝启动。
# 已存在的 .env 一律不覆盖：用户可能已经填过真实密钥。
# ---------------------------------------------------------------------------
function Read-EnvValue {
    param([string]$Path, [string]$Key)
    if (-not (Test-Path $Path)) { return '' }
    $m = Select-String -Path $Path -Pattern "^$Key=(.*)$" -ErrorAction SilentlyContinue |
         Select-Object -First 1
    if ($m) { return $m.Matches[0].Groups[1].Value.Trim() }
    return ''
}

function Set-EnvValue {
    param([string]$Path, [string]$Key, [string]$Value)
    $content = [IO.File]::ReadAllText($Path)
    if ($content -match "(?m)^$Key=.*$") {
        $content = $content -replace "(?m)^$Key=.*$", "$Key=$Value"
    } else {
        $content = $content.TrimEnd() + "`r`n$Key=$Value`r`n"
    }
    [IO.File]::WriteAllText($Path, $content, (New-Object Text.UTF8Encoding($false)))
}

function New-RandomSecret {
    param([int]$Bytes = 16)
    $buf = New-Object byte[] $Bytes
    $rng = [Security.Cryptography.RandomNumberGenerator]::Create()
    try {
        $rng.GetBytes($buf)
    } finally {
        $rng.Dispose()
    }
    return (($buf | ForEach-Object { $_.ToString('x2') }) -join '')
}

# 镜像源探测。
#
# 为什么必须探测：.env 里的 DOCKERHUB_MIRROR 一旦指向已失效的镜像站
# （如 docker.m.daocloud.io 曾开始返回 denied），后续每次 pull 都报
# 一个看不懂的 registry 错误。这里主动试拉并自动改回可用源，
# 而不是让用户去手改 .env。
function Test-Mirror {
    param([string]$Mirror, [int]$TimeoutSec = 60)
    $job = Start-Job -ScriptBlock {
        param($m)
        & docker pull "$m/redis:7-alpine" *> $null
        $LASTEXITCODE
    } -ArgumentList $Mirror
    $null = Wait-Job $job -Timeout $TimeoutSec
    $completed = ($job.State -eq 'Completed')
    if (-not $completed) {
        Stop-Job $job -ErrorAction SilentlyContinue
        Remove-Job $job -Force -ErrorAction SilentlyContinue
        return $false
    }
    $code = Receive-Job $job
    Remove-Job $job -Force -ErrorAction SilentlyContinue
    return ($code -eq 0)
}

function Resolve-ImageMirror {
    param([string]$EnvPath)

    $candidates = @(
        (Read-EnvValue $EnvPath 'DOCKERHUB_MIRROR'),
        'docker.1ms.run/library',
        'docker.m.daocloud.io/library',
        'dockerproxy.net/library',
        'docker.io/library'
    ) | Where-Object { $_ } | Select-Object -Unique

    $chosen = $null
    foreach ($mirror in $candidates) {
        Write-Host "  探测镜像源 $mirror ... " -NoNewline
        if (Test-Mirror $mirror) {
            Write-Host '可用' -ForegroundColor Green
            $chosen = $mirror
            break
        }
        Write-Host '不可用' -ForegroundColor DarkYellow
    }

    if (-not $chosen) {
        Exit-WithError '所有镜像源都不可达' @"
请检查本机网络 / 代理设置，或手动在 .env 里把 DOCKERHUB_MIRROR 改成你能访问的镜像站。
可选项：docker.1ms.run/library 、dockerproxy.net/library 、docker.io/library（能直连 Docker Hub 时）
"@
    }

    $current = Read-EnvValue $EnvPath 'DOCKERHUB_MIRROR'
    if ($current -ne $chosen) {
        Write-Warn "更新 .env 中的 DOCKERHUB_MIRROR：'$current' -> '$chosen'"
        Set-EnvValue $EnvPath 'DOCKERHUB_MIRROR' $chosen
    }
    $env:DOCKERHUB_MIRROR = $chosen
    return $chosen
}

# 首次运行准备 .env：模板拷贝 + 补齐必填项（口令缺失时随机生成）
function Initialize-EnvFile {
    param([string]$Root)

    $envPath = Join-Path $Root '.env'
    $examplePath = Join-Path $Root '.env.example'

    if (-not (Test-Path $envPath)) {
        if (-not (Test-Path $examplePath)) {
            Exit-WithError '找不到 .env.example，无法生成配置文件' @"
项目目录可能不完整（下载中断或被清理）。请删掉目录后重新运行本脚本，让它重新下载。
"@
        }
        Copy-Item $examplePath $envPath
        Write-Ok '已根据模板生成 .env'
    } else {
        Write-Info '.env 已存在，保留原有配置'
    }

    # MYSQL_ROOT_PASSWORD 是 compose 的硬性要求（:? 语法），空值会直接拒绝启动
    $pwd = Read-EnvValue $envPath 'MYSQL_ROOT_PASSWORD'
    if ([string]::IsNullOrWhiteSpace($pwd) -or $pwd -eq 'change-me-please') {
        if ($Yes) {
            $pwd = New-RandomSecret 12
        } else {
            Write-Host ''
            Write-Info '数据库 root 口令（首次初始化时写入数据库，之后改动不会同步到库里）'
            $pwd = Read-Value -Prompt '请输入 MySQL root 口令' -Default (New-RandomSecret 12) -Secret
        }
        Set-EnvValue $envPath 'MYSQL_ROOT_PASSWORD' $pwd
        Write-Ok '已写入 MYSQL_ROOT_PASSWORD'
    }

    # 访问端口 / 绑定地址：以命令行参数为准
    if ($FrontendPort -gt 0) { Set-EnvValue $envPath 'FRONTEND_PORT' $FrontendPort }
    if ($BindIp)            { Set-EnvValue $envPath 'HOST_BIND_IP'   $BindIp }

    # 对外暴露时必须有访问令牌，否则等于把文件读写与命令执行接口公开
    if ($BindIp -and $BindIp -ne '127.0.0.1' -and $BindIp -ne 'localhost') {
        $token = Read-EnvValue $envPath 'HARNESS_TOKEN'
        if ([string]::IsNullOrWhiteSpace($token)) {
            $token = New-RandomSecret 32
            Set-EnvValue $envPath 'HARNESS_TOKEN' $token
            Write-Warn '已监听非本机地址，自动生成访问令牌 HARNESS_TOKEN（Nginx 会代为注入，浏览器端无感）'
        }
    }

    # 模型密钥：可留空，之后在设置中心里配
    if ($ApiKey) {
        Set-EnvValue $envPath 'DEEPSEEK_API_KEY' $ApiKey
        Write-Ok '已写入 DEEPSEEK_API_KEY'
    } else {
        $existing = Read-EnvValue $envPath 'DEEPSEEK_API_KEY'
        if ([string]::IsNullOrWhiteSpace($existing) -and -not $Yes) {
            Write-Host ''
            Write-Info '模型 API Key 可以现在填，也可以稍后在页面「设置中心 → 模型提供商」里配'
            $key = Read-Value -Prompt '请输入 DeepSeek API Key（直接回车跳过）' -AllowEmpty
            if ($key) { Set-EnvValue $envPath 'DEEPSEEK_API_KEY' $key }
        }
    }

    return $envPath
}
# ---------------------------------------------------------------------------
# Docker 启动
# ---------------------------------------------------------------------------

# 用 Docker 模式部署。
#
# 与 scripts/docker-default.ps1 的关系：
#   那个脚本是「开发者已经在仓库里，想快速起一套」的入口，参数是开关；
#   本函数面向「刚拿到一台空白机器」的场景：要先装 Docker、准备 .env、
#   探测镜像源，最后才调用同样的 compose 组合。两者不冲突，
#   这里也没有复制它的镜像源探测逻辑，而是共用同一套做法。
function Invoke-DockerDeploy {
    param([string]$Root)

    Push-Location $Root
    try {
        # 默认用 MySQL + Redis（与 .env.example 的默认组合一致）。
        # 这里不做 H2 / memory 的分支交互：那是「想省资源」的高级选项，
        # 交给 scripts/docker-default.ps1 -h2 / -memory 更合适，
        # 一键安装脚本保持「一条大路」以免选项过多把人绕晕。
        $files = @('docker-compose.yml')
        $modeName = 'MySQL + Redis'

        $composeArgs = @()
        foreach ($f in $files) { $composeArgs += @('-f', $f) }

        Write-Info "部署方式：Docker（$modeName）"
        Write-Info "编排文件：$($files -join ', ')"

        Assert-DockerReady | Out-Null
        if ($CheckOnly) {
            Write-Ok '环境检查通过（-CheckOnly 模式，未实际启动）'
            return
        }

        $envPath = Initialize-EnvFile -Root $Root
        Resolve-ImageMirror -EnvPath $envPath | Out-Null

        Write-Info '开始构建并启动容器（首次需要下载依赖，通常 5~15 分钟）…'
        Write-Info '下面会实时显示构建输出；长时间没有新内容时会显示已运行时长。'

        # 用 --build 保证代码改动后镜像不过期；
        # -ForceBuild 额外加 --no-cache，强制不复用旧层
        $upArgs = @('up', '-d', '--build')
        if ($ForceBuild) { $upArgs += '--no-cache' }

        # 流式执行：构建输出逐行实时显示 + 空闲心跳，
        # 避免用户盯着白屏 5~15 分钟不知道是不是卡死了。
        #
        # 注意参数顺序：必须是 `docker compose -f <file> up ...`。
        # 这里一开始漏掉了 'compose' 子命令，拼成 `docker -f <file> up`，
        # docker 把 -f 当成自己的全局参数，直接报
        # "unknown shorthand flag: 'f' in -f" —— 一次很典型的拼接漏项。
        $fullArgs = @('compose') + @($composeArgs) + $upArgs
        $r = Invoke-Streaming -FilePath 'docker' -Arguments $fullArgs `
            -What '构建镜像并启动容器' -HeartbeatSec 5 -WorkingDirectory $Root
        if ($r.Code -ne 0) {
            # 输出是直接流到控制台的（本函数不重定向），因此这里没有可回放的
            # 尾部日志；把最后一行特别指出来，方便用户一眼看到失败原因。
            Write-Host ''
            Write-Host '  构建/启动失败，请查看上方输出的最后几行（错误原因通常在那）。' -ForegroundColor DarkGray
            Exit-WithError 'docker compose up 失败' @"
常见原因与处理：
  1) 端口被占用：改 .env 里的 FRONTEND_PORT（当前 $FrontendPort）后重试；
  2) 镜像拉取失败：脚本会自动换源，若仍失败请检查网络/代理；
  3) 构建内存不足：Docker Desktop 里把内存调到 4GB 以上。
只需重跑本脚本即可，已构建的层会被复用。
"@
        }

        # 等页面真正可用再报成功：容器 Up 不等于应用起来了
        $bindHost = if ($BindIp -and $BindIp -ne '0.0.0.0') { $BindIp } else { '127.0.0.1' }
        $url = "http://${bindHost}:$FrontendPort"
        Write-Info '容器已启动，正在等待应用就绪…'
        $ready = Wait-AppReady -Url $url -TimeoutSec 180

        Show-DeployResult -Url $url -Ready $ready -ComposeArgs $composeArgs -Mode 'docker'
    } finally {
        Pop-Location
    }
}

# 轮询页面可用性。
#
# 为什么值得等：compose up -d 一返回容器就是 Up 状态，但 Spring Boot 还要
# 初始化数据源、跑 schema、建管理员账号，这段时间页面是 502。
# 直接报「部署完成」会让用户点开一个打不开的页面，以为装坏了。
function Wait-AppReady {
    param([string]$Url, [int]$TimeoutSec = 180)
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $dots = 0
    while ((Get-Date) -lt $deadline) {
        if (Test-HttpOk -Url $Url -TimeoutSec 5) {
            Write-Host ''
            return $true
        }
        Write-Host '.' -NoNewline
        $dots++
        if ($dots % 20 -eq 0) {
            Write-Host ''
            Write-Info '仍在等待（后端首次启动要初始化数据库，可能需要 1~2 分钟）'
        }
        Start-Sleep -Seconds 3
    }
    Write-Host ''
    return $false
}

# 输出部署结果与常用命令。
function Show-DeployResult {
    param(
        [string]$Url,
        [bool]$Ready,
        [string[]]$ComposeArgs,
        [string]$Mode
    )

    $composeStr = ''
    if ($ComposeArgs -and $ComposeArgs.Count -gt 0) {
        $composeStr = ($ComposeArgs -join ' ')
    }

    Write-Host ''
    if ($Ready) {
        Write-Host ('=' * 74) -ForegroundColor Green
        Write-Host '  部署完成，服务已可访问' -ForegroundColor Green
        Write-Host ('=' * 74) -ForegroundColor Green
    } else {
        Write-Host ('=' * 74) -ForegroundColor Yellow
        Write-Host '  容器已启动，但页面暂时还没响应' -ForegroundColor Yellow
        Write-Host ('=' * 74) -ForegroundColor Yellow
        Write-Host ''
        Write-Host '  首次启动后端要初始化数据库，通常再等 1~2 分钟即可。'
        Write-Host '  如果一直打不开，用下面的命令看后端日志。'
    }

    Write-Host ''
    Write-Host "  访问地址：$Url" -ForegroundColor Cyan
    Write-Host ''
    Write-Host '  初始管理员：admin / admin123' -ForegroundColor Yellow
    Write-Host '  （首次登录后请立即在「个人中心 → 修改口令」里改掉）' -ForegroundColor DarkYellow

    Write-Host ''
    Write-Host '  常用命令：'
    if ($Mode -eq 'docker') {
        Write-Host "    查看日志  docker compose $composeStr logs -f" -ForegroundColor DarkGray
        Write-Host "    停止服务  docker compose $composeStr down" -ForegroundColor DarkGray
        Write-Host "    重启服务  docker compose $composeStr restart" -ForegroundColor DarkGray
        Write-Host "    彻底重置  docker compose $composeStr down -v   (会删除数据库数据)" -ForegroundColor DarkGray
    } else {
        Write-Host '    查看日志  见安装目录下的 logs\ 文件夹' -ForegroundColor DarkGray
        Write-Host '    停止服务  install\auto_install.ps1 -Mode native 会复用已有进程，' -ForegroundColor DarkGray
        Write-Host '              如需停止请关闭对应的 java.exe / node.exe 进程' -ForegroundColor DarkGray
    }
    Write-Host ''
}
# ===========================================================================
# 第 4 步：本机直装模式（不使用 Docker）
# ===========================================================================

# ---------------------------------------------------------------------------
# 中间件探测
# ---------------------------------------------------------------------------

# 判断 MySQL 是否「可用」：端口能连通才算。
# 只查命令存在是不够的 —— 装了但没启动的情况太常见，那时打包完启动会失败，
# 用户还以为是安装脚本的问题。
function Test-MysqlAvailable {
    param([string]$TargetHost, [int]$Port)
    return (Test-PortOpen -TargetHost $TargetHost -Port $Port -TimeoutMs 2000)
}

function Test-RedisAvailable {
    param([string]$TargetHost, [int]$Port)
    return (Test-PortOpen -TargetHost $TargetHost -Port $Port -TimeoutMs 2000)
}

# 用 winget 装 MySQL Server。
# 装完不保证服务已启动（需要初始化 data 目录），因此装完还要跑一次
# 服务启动与端口探测，成功才算过。
function Install-MySqlServer {
    # 已装过就不要再走一遍 winget：端口没通更可能是服务没起来，
    # 直接尝试启动服务即可（重复安装会失败或装出第二份实例）。
    if ((Test-ProcessRunning @('mysqld')) -or (Test-ServicePresent @('MySQL80','MySQL','MySQL57'))) {
        Write-Info '检测到 MySQL 已安装，尝试启动服务而不是重新安装'
        Start-MySqlService | Out-Null
        if (Test-MysqlAvailable -TargetHost $DbHost -Port $DbPort) { return $true }
    }

    Write-Info '准备安装 MySQL Server…'
    if (-not (Test-CommandExists 'winget')) {
        Exit-WithError '本机没有 winget，无法自动安装 MySQL' @"
请任选其一：
  a) 手动安装 MySQL 8（https://dev.mysql.com/downloads/mysql/）；
  b) 改用内置 H2 数据库（无需安装任何数据库）：
     .\auto_install.ps1 -Mode native -Database h2
"@
    }

    $r = Invoke-Logged -What 'winget install MySQL.Server' -Command {
        winget install --id Oracle.MySQL -e --source winget `
            --accept-source-agreements --accept-package-agreements --silent
    }
    if ($r.Code -ne 0) {
        Write-Warn "winget 返回码 $($r.Code)，继续尝试启动服务"
    }

    Refresh-Path
    Start-MySqlService
    return (Test-MysqlAvailable -TargetHost $DbHost -Port $DbPort)
}

function Start-MySqlService {
    # MySQL 官方安装包的服务名通常是 MySQL80
    foreach ($svcName in @('MySQL80', 'MySQL', 'MySQL57')) {
        $svc = Get-Service -Name $svcName -ErrorAction SilentlyContinue
        if ($svc) {
            if ($svc.Status -ne 'Running') {
                Write-Info "启动 Windows 服务 $svcName …"
                try {
                    Start-Service -Name $svcName -ErrorAction Stop
                } catch {
                    Write-Warn "启动 $svcName 失败：$($_.Exception.Message)"
                }
            } else {
                Write-Info "服务 $svcName 已在运行"
            }
            return $true
        }
    }
    Write-Warn '未找到 MySQL 服务（可能还在安装中，或需要重启）'
    return $false
}

# 用 winget 装 Redis。
# Windows 上能用的 Redis 都是第三方移植版（Memurai / tporadowski），
# winget 里可用的包名不一定稳定，因此这里做失败兜底提示。
function Install-RedisServer {
    if ((Test-ProcessRunning @('redis-server','memurai')) -or (Test-ServicePresent @('Redis','Memurai'))) {
        Write-Info '检测到 Redis 已安装，尝试启动服务而不是重新安装'
        foreach ($svcName in @('Redis','Memurai')) {
            $svc = Get-Service -Name $svcName -ErrorAction SilentlyContinue
            if ($svc -and $svc.Status -ne 'Running') {
                try { Start-Service -Name $svcName -ErrorAction Stop } catch { }
            }
        }
        if (Test-RedisAvailable -TargetHost $RedisHost -Port $RedisPort) { return $true }
    }

    Write-Info '准备安装 Redis…'
    if (-not (Test-CommandExists 'winget')) {
        Write-Warn '本机没有 winget，无法自动安装 Redis'
        return $false
    }

    $ids = @('tporadowski.Redis', 'Memurai.MemuraiDeveloper')
    foreach ($id in $ids) {
        Write-Info "尝试安装 $id …"
        $r = Invoke-Logged -What "winget install $id" -Command {
            winget install --id $id -e --source winget `
                --accept-source-agreements --accept-package-agreements --silent
        }
        if ($r.Code -eq 0) {
            Refresh-Path
            return $true
        }
    }
    Write-Warn 'Redis 自动安装未成功'
    return $false
}

# 装完软件后刷新当前会话的 PATH（winget 改的是注册表，当前进程看不到）
function Refresh-Path {
    try {
        $machinePath = [Environment]::GetEnvironmentVariable('Path', 'Machine')
        $userPath    = [Environment]::GetEnvironmentVariable('Path', 'User')
        $env:Path = "$machinePath;$userPath"
    } catch { }
}

# ---------------------------------------------------------------------------
# 构建工具链（JDK / Node / Maven）检测
# ---------------------------------------------------------------------------

function Get-JavaMajorVersion {
    if (-not (Test-CommandExists 'java')) { return 0 }

    # java -version 把版本信息写到 stderr，在 $ErrorActionPreference='Stop' 下
    # 用 2>&1 会被当成「NativeCommandError」异常抛出，函数直接走进 catch 返回 0 ——
    # 表现就是「明明装了 JDK 17 却报未检测到」。
    # 因此这里临时把 ErrorActionPreference 放回 Continue，只取输出文本。
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $out = (& java -version 2>&1 | Out-String)
    } catch {
        $out = ''
    } finally {
        $ErrorActionPreference = $prevEap
    }

    $m = [regex]::Match($out, 'version "(?:1\.)?(\d+)')
    if ($m.Success) { return [int]$m.Groups[1].Value }
    return 0
}

# 确保 JDK 17+ 可用。低于 17 直接报错而不是尝试原地升级：
# 改 JAVA_HOME 会影响机器上其它项目，安装脚本不该做这种侵入性操作。
function Assert-Jdk17 {
    $major = Get-JavaMajorVersion
    if ($major -ge 17) {
        Write-Ok "JDK 版本满足要求（Java $major）"
        return $true
    }
    if ($major -eq 0) {
        Write-Warn '未检测到 JDK 17+，准备安装'
        if (Test-CommandExists 'winget') {
            $null = Invoke-Logged -What 'winget install Microsoft.OpenJDK.17' -Command {
                winget install --id Microsoft.OpenJDK.17 -e --source winget `
                    --accept-source-agreements --accept-package-agreements --silent
            }
            Refresh-Path
            $major = Get-JavaMajorVersion
            if ($major -ge 17) {
                Write-Ok "JDK 安装完成（Java $major）"
                return $true
            }
        }
        Exit-WithError '本项目需要 JDK 17 或更高版本' @"
请安装 JDK 17+ 后重新运行：
  winget install Microsoft.OpenJDK.17
或从 https://adoptium.net/ 下载安装，确保 java 在 PATH 中。
"@
    }
    Exit-WithError "检测到 Java $major，本项目需要 JDK 17+" @"
机器上已有低版本 JDK。请安装 JDK 17 并让它成为默认版本：
  winget install Microsoft.OpenJDK.17
装好后新开一个终端再跑本脚本（PATH 需要重新加载）。
"@
}

function Assert-Node {
    if (-not (Test-CommandExists 'node')) {
        Write-Warn '未检测到 Node.js，准备安装'
        if (Test-CommandExists 'winget') {
            $null = Invoke-Logged -What 'winget install OpenJS.NodeJS.LTS' -Command {
                winget install --id OpenJS.NodeJS.LTS -e --source winget `
                    --accept-source-agreements --accept-package-agreements --silent
            }
            Refresh-Path
        }
        if (-not (Test-CommandExists 'node')) {
            Exit-WithError '本项目前端构建需要 Node.js 18+' @"
请安装 Node.js 后重新运行：
  winget install OpenJS.NodeJS.LTS
或从 https://nodejs.org/ 下载 LTS 版本。
"@
        }
    }
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = 'Continue'
    try {
        $nodeVer = (& node --version 2>&1) -join ''
    } finally {
        $ErrorActionPreference = $prevEap
    }
    Write-Ok "Node.js $nodeVer"
}

function Assert-Maven {
    if (Test-CommandExists 'mvn') {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            $mvnVer = ((& mvn -version 2>&1) | Select-Object -First 1) -join ''
        } finally {
            $ErrorActionPreference = $prevEap
        }
        Write-Ok "Maven 就绪：$mvnVer"
        return
    }
    Write-Warn '未检测到 Maven，准备安装'
    if (Test-CommandExists 'winget') {
        $null = Invoke-Logged -What 'winget install Apache.Maven' -Command {
            winget install --id Apache.Maven -e --source winget `
                --accept-source-agreements --accept-package-agreements --silent
        }
        Refresh-Path
    }
    if (-not (Test-CommandExists 'mvn')) {
        Exit-WithError '本项目后端构建需要 Maven 3.6+' @"
请安装 Maven 后重新运行：
  winget install Apache.Maven
装好后新开一个终端再跑（PATH 需要重新加载）。
"@
    }
    Write-Ok 'Maven 安装完成'
}

# ---------------------------------------------------------------------------
# 中间件选择与配置收集
# ---------------------------------------------------------------------------

# 选择数据库：MySQL（外部/本机）或 H2（内置，零依赖）
function Resolve-DatabaseChoice {
    if ($Database) {
        Write-Info "数据库：$Database（来自命令行参数）"
        return $Database
    }
    $idx = Read-Choice -Prompt '数据库选择' -Default 1 -Options @(
        'MySQL（数据持久化到 MySQL，适合长期使用；未安装会自动装）',
        'H2 内置数据库（零依赖，数据存本地文件，适合快速试用）'
    )
    if ($idx -eq 1) { return 'mysql' }
    return 'h2'
}

# 选择缓存：Redis 或进程内
function Resolve-CacheChoice {
    if ($Cache) {
        Write-Info "缓存：$Cache（来自命令行参数）"
        return $Cache
    }
    $idx = Read-Choice -Prompt '缓存选择' -Default 1 -Options @(
        'Redis（限流与会话走 Redis，支持重启后不掉登录；未安装会自动装）',
        '进程内缓存（零依赖，重启后需重新登录，仅适合单实例试用）'
    )
    if ($idx -eq 1) { return 'redis' }
    return 'memory'
}

# 配置 MySQL：优先复用本机/外部已有实例，没有则安装。
#
# 交互顺序很关键：先探测端口，通了就问用户要账号密码（复用），
# 不通才提议安装。反过来会让「本来就有库」的用户白装一遍。
function Resolve-MySqlConfig {
    param([string]$Root)

    Write-Host ''
    Write-Info "正在检测 MySQL（$DbHost`:$DbPort）…"

    if (-not (Test-MysqlAvailable -TargetHost $DbHost -Port $DbPort)) {
        Write-Warn "未检测到可用的 MySQL（$DbHost`:$DbPort）"
        $choice = Read-Choice -Prompt '如何处理' -Default 1 -Options @(
            '自动安装 MySQL Server（需要管理员权限，耗时几分钟）',
            '我改用 H2 内置数据库（跳过 MySQL，零依赖）',
            '稍后手动安装，现在退出'
        )
        switch ($choice) {
            1 {
                if (-not (Install-MySqlServer)) {
                    Exit-WithError 'MySQL 安装后仍无法连接' @"
请确认：
  1) 服务已启动：Get-Service MySQL80
  2) 端口可连通：Test-NetConnection $DbHost -Port $DbPort
仍不行可改用 H2（无需任何数据库）：
  .\auto_install.ps1 -Mode native -Database h2
"@
                }
                Write-Ok 'MySQL 已可用'
                if (-not $DbPassword) {
                    Write-Host ''
                    Write-Info '刚安装的 MySQL 需要 root 口令（安装时设置的那个）'
                    $script:DbPassword = Read-Value -Prompt 'MySQL root 口令' -Secret
                }
            }
            2 {
                Write-Info '改用 H2 内置数据库'
                return 'h2'
            }
            default {
                Exit-WithError '用户选择退出' '安装已完成的部分不会回滚，可随时重新运行本脚本继续。'
            }
        }
    } else {
        Write-Ok "检测到 MySQL 已在 $DbHost`:$DbPort 运行"
        Write-Info '将复用这个已有实例（不需要重新安装）'
    }

    # 复用已有实例：账号信息让用户确认，不猜默认值
    if (-not $script:DbPassword) {
        if (-not $Yes) {
            Write-Host ''
            Write-Info '请提供连接这个 MySQL 的账号信息（脚本会用它在库里建表）'
            $script:DbUser = Read-Value -Prompt 'MySQL 用户名' -Default $DbUser
            $script:DbPassword = Read-Value -Prompt 'MySQL 口令' -Secret
            $script:DbName = Read-Value -Prompt '数据库名（不存在会自动创建）' -Default $DbName
        }
    }

    # 真正验一次登录：口令错了要在这里就说清楚，
    # 而不是等到打包完、启动后端时才在日志里报 Access denied。
    if (Test-CommandExists 'mysql') {
        Write-Info '正在验证数据库账号…'
        $verify = Invoke-Logged -What 'mysql 登录验证' -Command {
            & mysql -h $DbHost -P $DbPort -u $DbUser "-p$($script:DbPassword)" -e "SELECT 1;" 2>&1
        }
        if ($verify.Code -ne 0) {
            Write-Warn '用该账号登录 MySQL 失败'
            if (-not $Yes) {
                Write-Info '可以重新输入，或先确认 MySQL 已启动、口令正确'
                $script:DbUser = Read-Value -Prompt 'MySQL 用户名' -Default $DbUser
                $script:DbPassword = Read-Value -Prompt 'MySQL 口令' -Secret
            } else {
                Exit-WithError '数据库账号验证失败' @"
请确认 .env / 参数里的 MySQL 账号口令正确，或先在本机启动 MySQL 服务：
  Get-Service MySQL80 | Start-Service
"@
            }
        } else {
            Write-Ok '数据库账号验证通过'
        }
    } else {
        Write-Info '未安装 mysql 客户端，跳过登录验证（构建后由后端连接时再校验）'
    }

    return 'mysql'
}

# 配置 Redis：同样先探测、再决定装还是问口令。
function Resolve-RedisConfig {
    Write-Host ''
    Write-Info "正在检测 Redis（$RedisHost`:$RedisPort）…"

    if (-not (Test-RedisAvailable -TargetHost $RedisHost -Port $RedisPort)) {
        Write-Warn "未检测到可用的 Redis（$RedisHost`:$RedisPort）"
        $choice = Read-Choice -Prompt '如何处理' -Default 1 -Options @(
            '自动安装 Redis（需要管理员权限）',
            '改用进程内缓存（跳过 Redis，重启后需重新登录）',
            '稍后手动安装，现在退出'
        )
        switch ($choice) {
            1 {
                if (Install-RedisServer -and (Test-RedisAvailable -TargetHost $RedisHost -Port $RedisPort)) {
                    Write-Ok 'Redis 已可用'
                } else {
                    Write-Warn 'Redis 未能自动就绪'
                    $fallback = Read-Choice -Prompt '要改用进程内缓存吗' -Default 1 -Options @(
                        '是，改用进程内缓存（无需 Redis）',
                        '否，我自己装好 Redis 后再重新运行脚本'
                    )
                    if ($fallback -eq 1) { return 'memory' }
                    Exit-WithError 'Redis 不可用' '安装好 Redis 并启动后重新运行本脚本即可。'
                }
            }
            2 { return 'memory' }
            default {
                Exit-WithError '用户选择退出' '可随时重新运行本脚本继续。'
            }
        }
    } else {
        Write-Ok "检测到 Redis 已在 $RedisHost`:$RedisPort 运行"
    }

    # 复用已有 Redis：可能有口令
    if (-not $script:RedisPassword -and -not $Yes) {
        Write-Host ''
        Write-Info '如果这个 Redis 设置了访问口令请填写，没有就直接回车'
        $pwd = Read-Value -Prompt 'Redis 口令（无则回车跳过）' -AllowEmpty
        $script:RedisPassword = $pwd
    }

    return 'redis'
}
# ---------------------------------------------------------------------------
# 应用配置：生成本机直装用的环境变量
# ---------------------------------------------------------------------------

# 直装模式不能像 Docker 那样靠 compose 注入环境变量，
# 所以这里写一份 install\.env.native：既是运行时的环境来源，
# 也让用户事后能看懂「这次是用什么参数跑的」。
function Write-NativeEnvFile {
    param(
        [string]$Root,
        [string]$DbType,
        [string]$CacheType
    )

    $envPath = Join-Path $Root 'install\.env.native'
    $lines = New-Object System.Collections.Generic.List[string]
    $lines.Add('# 由 auto_install.ps1 生成：本机直装模式的运行配置')
    $lines.Add('# 想改端口/数据库，重跑脚本并带上对应参数即可，不要手改本文件后被覆盖')
    $lines.Add('')
    $lines.Add("HARNESS_DB_TYPE=$DbType")
    $lines.Add("HARNESS_CACHE_TYPE=$CacheType")
    $lines.Add("HARNESS_HTTP_PORT=$FrontendPort")
    $lines.Add("HARNESS_ADDRESS=127.0.0.1")
    $lines.Add('')
    if ($DbType -eq 'mysql') {
        $lines.Add("DB_HOST=$DbHost")
        $lines.Add("DB_PORT=$DbPort")
        $lines.Add("DB_USERNAME=$DbUser")
        $lines.Add("DB_PASSWORD=$($script:DbPassword)")
        $lines.Add("DB_NAME=$DbName")
    }
    $lines.Add('')
    if ($CacheType -eq 'redis') {
        $lines.Add("REDIS_HOST=$RedisHost")
        $lines.Add("REDIS_PORT=$RedisPort")
        $lines.Add("REDIS_PASSWORD=$($script:RedisPassword)")
    }
    $lines.Add('')
    if ($ApiKey) { $lines.Add("DEEPSEEK_API_KEY=$ApiKey") }

    # 与 Docker 部署保持同一套变量名，避免两套配置口径漂移
    [IO.File]::WriteAllLines($envPath, $lines, (New-Object Text.UTF8Encoding($false)))
    Write-Ok "已写入运行配置：$envPath"
    return $envPath
}

# 把 .env.native 读成哈希表，供启动子进程时注入环境变量
function Read-EnvFileToMap {
    param([string]$Path)
    $map = @{}
    if (-not (Test-Path $Path)) { return $map }
    foreach ($line in Get-Content -Path $Path -Encoding UTF8) {
        $t = $line.Trim()
        if (-not $t -or $t.StartsWith('#')) { continue }
        $i = $t.IndexOf('=')
        if ($i -le 0) { continue }
        $k = $t.Substring(0, $i).Trim()
        $v = $t.Substring($i + 1).Trim()
        if ($k) { $map[$k] = $v }
    }
    return $map
}

# ---------------------------------------------------------------------------
# 打包
# ---------------------------------------------------------------------------

# 构建后端 jar。
#
# 为什么跳过测试：安装场景关心的是「能不能跑起来」，
# 跑一遍全量测试会给装机流程凭空加上好几分钟，而且测试失败与部署无关，
# 却会让人误以为环境装坏了。需要严格验证请用 -RunTests 或手工 mvn test。
function Build-Backend {
    param([string]$Root)

    $backendDir = Join-Path $Root 'backend'
    if (-not (Test-Path $backendDir)) {
        Exit-WithError "找不到后端目录：$backendDir" '项目源码可能不完整，请删掉安装目录后重新运行本脚本。'
    }

        Push-Location $backendDir
        try {
            # ---- 先格式化，再打包 ----
            #
            # 为什么必须先跑 spotless:apply：pom 把 spotless:check 绑在 validate
            # 阶段，check 不通过就直接 BUILD FAILURE，根本走不到 compile。
            # 而 spotless 的 Java 格式包含「行尾符」判定：在 Windows 上要求 CRLF，
            # 而我们从 Gitee 下的 zip 包是 LF —— 于是 359 个源文件全部被判「需改动」，
            # 一份代码没动也会构建失败。
            #
            # 两种处理方式，项目里都有先例：
            #   · Docker 镜像构建用 -Dspotless.check.skip=true（容器内不改源码）；
            #   · 本机跑（bash/start_backend.sh）用 mvn spotless:apply 先格式化。
            # 直装模式用的是宿主机源码，按后者的做法更合适：既通过校验，
            # 又让后续如果在 IDE 里打开这份代码不会满屏格式差异。
            Write-Info '正在格式化后端源码（spotless:apply，首次约 1~2 分钟）…'
            Write-Info '这一步必须做：pom 在 validate 阶段就跑格式校验，不通过会直接构建失败。'
            $fmt = Invoke-Streaming -FilePath 'mvn' -Arguments @('-B', 'spotless:apply') `
                -What '格式化后端源码' -HeartbeatSec 5 -WorkingDirectory $backendDir
            if ($fmt.Code -ne 0) {
                # 格式化失败通常意味着源码本身无法解析（如 JDK 版本不符），
                # 这时继续打包也一定失败，直接报错更有指向性。
                Exit-WithError '后端源码格式化失败' @"
常见原因：
  1) JDK 版本不足 17 —— spotless 用运行 Maven 的那个 JDK 解析源码，
     低于 17 时 Java 14+ 的新语法会被判成语法错误；确认 java -version。
  2) 源码不完整 —— 删掉安装目录重新下载源码后再试。
完整日志见上面的日志文件路径。
"@
            }

            Write-Info '正在构建后端（mvn package，首次需要下载依赖，约 3~8 分钟）…'
            Write-Info '下面会实时显示 Maven 输出；长时间没有新内容时会显示已运行时长。'
            # 去掉 -q：静默模式下 Maven 只输出错误，用户看不到任何进展，
            # 与「让用户知道还在跑」的目标相悖。
            # -WorkingDirectory 必须显式传：子进程不继承 Push-Location。
            $r = Invoke-Streaming -FilePath 'mvn' -Arguments @('-B', 'package', '-DskipTests') `
                -What '编译打包后端' -HeartbeatSec 5 -WorkingDirectory $backendDir
            if ($r.Code -ne 0) {
                Exit-WithError '后端构建失败' @"
常见原因：
  1) JDK 版本不足 17（当前 java -version 确认一下）；
  2) 依赖下载失败：检查网络，或配置 Maven 镜像；
  3) 内存不足：Maven 默认堆可能不够，可设 MAVEN_OPTS=-Xmx1g。
错误原因通常就在上方输出的最后几行；完整日志见上面的日志文件路径。
"@
            }
        } finally {
            Pop-Location
        }

    $jar = Get-ChildItem -Path (Join-Path $backendDir 'target') -Filter '*.jar' -ErrorAction SilentlyContinue |
           Where-Object { $_.Name -notmatch '\.original$' } |
           Sort-Object LastWriteTime -Descending |
           Select-Object -First 1
    if (-not $jar) {
        Exit-WithError '后端构建完成但找不到 jar 包' "请检查 $backendDir\target 目录。"
    }
    Write-Ok "后端构建完成：$($jar.Name)"
    return $jar.FullName
}

# 构建前端静态资源（vite build → dist/）
function Build-Frontend {
    param([string]$Root)

    $frontendDir = Join-Path $Root 'frontend'
    if (-not (Test-Path $frontendDir)) {
        Exit-WithError "找不到前端目录：$frontendDir" '项目源码可能不完整，请删掉安装目录后重新运行本脚本。'
    }

    Push-Location $frontendDir
    try {
        if (-not (Test-Path 'node_modules')) {
            Write-Info '正在安装前端依赖（npm install，约 1~3 分钟）…'
            Write-Info '下面会实时显示 npm 输出。'
            # 用国内镜像，否则干净机器上会卡在 registry.npmjs.org
            $r = Invoke-Streaming -FilePath 'npm' `
                -Arguments @('install', '--registry=https://registry.npmmirror.com', '--no-audit', '--no-fund') `
                -What '安装前端依赖' -HeartbeatSec 5 -WorkingDirectory $frontendDir
            if ($r.Code -ne 0) {
                Exit-WithError '前端依赖安装失败' @"
常见原因：网络无法访问 npm 镜像。可手动执行看详细报错：
  cd "$frontendDir"
  npm install --registry=https://registry.npmmirror.com
"@
            }
        } else {
            Write-Info '前端依赖已存在，跳过 npm install'
        }

        Write-Info '正在构建前端（vite build）…'
        Write-Info '下面会实时显示构建输出。'
        $r2 = Invoke-Streaming -FilePath 'npm' -Arguments @('run', 'build') `
            -What '构建前端' -HeartbeatSec 5 -WorkingDirectory $frontendDir
        if ($r2.Code -ne 0) {
            Write-Host ''
            @($r2.Output | Where-Object { $_ -and $_.Trim() } | Select-Object -Last 40) |
                ForEach-Object { Write-Host "  $_" -ForegroundColor DarkGray }
            Exit-WithError '前端构建失败' '完整日志见上面的日志文件路径。'
        }
    } finally {
        Pop-Location
    }

    $dist = Join-Path $frontendDir 'dist'
    if (-not (Test-Path (Join-Path $dist 'index.html'))) {
        Exit-WithError '前端构建完成但找不到 dist/index.html' "请检查 $dist 目录。"
    }
    Write-Ok '前端构建完成'
    return $dist
}
# ---------------------------------------------------------------------------
# 数据库初始化
# ---------------------------------------------------------------------------

# 建库 + 导入 schema.sql。
#
# 为什么后端已经有了 spring.sql.init（启动时自动建表）还要在这里再导一次：
#   1) 建库这一步必须在连接之前完成（JDBC 连一个不存在的库会直接失败）；
#   2) 提前导一次能让「表结构有问题」这类错误在这里就暴露，
#      而不是等后端启动到一半才炸，那时的日志对普通用户毫无可读性。
#   两步都是幂等的（CREATE DATABASE IF NOT EXISTS / CREATE TABLE IF NOT EXISTS）。
function Initialize-Database {
    param([string]$Root, [string]$DbType)

    if ($DbType -ne 'mysql') {
        Write-Info '使用 H2 内置数据库，无需初始化（后端首次启动会自动建表）'
        return
    }

    if (-not (Test-CommandExists 'mysql')) {
        Write-Warn '未找到 mysql 客户端，跳过手动初始化（后端启动时会自动建库建表）'
        return
    }

    $schemaPath = Join-Path $Root 'backend\doc\schema.sql'
    if (-not (Test-Path $schemaPath)) {
        Write-Warn "找不到 schema.sql（$schemaPath），跳过手动初始化"
        return
    }

    Write-Info "正在创建数据库 $DbName（若不存在）…"
    $createSql = "CREATE DATABASE IF NOT EXISTS ``$DbName`` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
    $r1 = Invoke-Logged -What 'create database' -Command {
        & mysql -h $DbHost -P $DbPort -u $DbUser "-p$($script:DbPassword)" -e $createSql 2>&1
    }
    if ($r1.Code -ne 0) {
        Write-Warn '创建数据库失败（后端启动时会用 createDatabaseIfNotExist 再试一次）'
    } else {
        Write-Ok "数据库 $DbName 已就绪"
    }

    Write-Info '正在导入表结构…'
    # 用 cmd 重定向而不是 Get-Content | mysql：大文件管道会慢一个数量级
    $r2 = Invoke-Logged -What 'import schema' -Command {
        cmd /c "mysql -h $DbHost -P $DbPort -u $DbUser -p$($script:DbPassword) $DbName < `"$schemaPath`" 2>&1"
    }
    if ($r2.Code -eq 0) {
        Write-Ok '表结构导入完成'
    } else {
        Write-Warn '表结构导入未成功（若是权限问题，后端启动时仍会自动建表）'
        if ($script:LogFile) {
            @($r2.Output | Select-Object -Last 10) | ForEach-Object {
                Write-Host "    $_" -ForegroundColor DarkGray
            }
        }
    }
}

# ---------------------------------------------------------------------------
# 启动服务
# ---------------------------------------------------------------------------

# 起后端 jar。
#
# 用 Start-Process 而不是 Start-Job：Start-Job 的子进程会随 PowerShell
# 会话退出而结束，用户关掉窗口服务就没了；Start-Process 才是真正脱离。
function Start-BackendProcess {
    param(
        [string]$JarPath,
        [string]$Root,
        [hashtable]$EnvMap,
        [int]$BackendPort
    )

    $logDir = Join-Path $Root 'install\logs'
    if (-not (Test-Path $logDir)) { New-Item -ItemType Directory -Path $logDir -Force | Out-Null }
    $logPath = Join-Path $logDir 'backend.log'

    # 数据目录：主密钥 .secret.key 与临时会话都放这里，必须固定，
    # 不能随工作目录变化 —— 否则重启后已保存的服务器密码会解不开。
    $dataDir = Join-Path $Root 'install\data'
    if (-not (Test-Path $dataDir)) { New-Item -ItemType Directory -Path $dataDir -Force | Out-Null }

    $envLines = @()
    foreach ($k in $EnvMap.Keys) {
        if ($EnvMap[$k] -ne $null -and $EnvMap[$k] -ne '') {
            $envLines += "`$env:$k = '$($EnvMap[$k])'"
        }
    }
    # 数据目录要同时设这两个变量，它们服务于不同用途、名字并不统一：
    #   · HARNESS_DATA_DIR          —— application-h2.yml 用它拼 H2 库文件路径
    #                                  （jdbc:h2:file:${HARNESS_DATA_DIR}/db/harness）；
    #   · DEEPSEEK_HARNESS_DATA_DIR —— 应用自身用它放 .secret.key 与临时会话目录。
    # 只设后者会让 H2 库落到默认的 ~/.deepseek-harness，用户按安装目录找不到数据。
    $envLines += "`$env:HARNESS_DATA_DIR = '$dataDir'"
    $envLines += "`$env:DEEPSEEK_HARNESS_DATA_DIR = '$dataDir'"
    $envLines += "`$env:HARNESS_ADDRESS = '127.0.0.1'"
    $envLines += "`$env:HARNESS_HTTP_PORT = '$FrontendPort'"

    # 用一个小的包装脚本注入环境变量后启动 java：
    # Start-Process 的 -Environment 参数只有 PS 7+ 才有，PS 5.1 只能这样绕。
    #
    # 【工作目录必须是一个「干净的」目录，不能用项目根目录】
    # Spring Boot 会自动加载 <工作目录>/config/ 下的外置配置文件，且优先级
    # 高于 jar 内的 classpath 配置。而本项目自带 config/backend/application.yml
    # （给 bash/start_backend.sh 那套生产部署用的，里面写死了 MySQL 数据源）。
    # 于是只要工作目录是项目根，外置配置就会把 application-h2.yml 的 H2 数据源
    # 整个覆盖掉 —— 表现就是「明明选了 H2，启动却去连 MySQL 并报
    # Access denied for user 'root'@'localhost'」。
    # 这里改用安装目录下的 data/ 作为工作目录：它只用来放 H2 库与密钥，
    # 下面没有 config/，不会误加载任何外置配置。
    $workDir = $dataDir
    $wrapperPath = Join-Path $logDir 'start-backend.ps1'
    $wrapper = @"
$($envLines -join "`r`n")
Set-Location '$workDir'
& java -jar '$JarPath' '--server.port=$BackendPort' *>&1 | Tee-Object -FilePath '$logPath' -Append
"@
    [IO.File]::WriteAllText($wrapperPath, $wrapper, (New-Object Text.UTF8Encoding($true)))

    Write-Info "正在启动后端（日志：$logPath）…"
    $p = Start-Process -FilePath 'powershell.exe' `
        -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $wrapperPath) `
        -WindowStyle Hidden -PassThru
    Write-Ok "后端进程已启动（PID $($p.Id)）"
    return $p
}

# 起前端。
#
# 直装模式不引入 Nginx：用 vite preview 托管 dist 并把 /api 反代到后端。
# 这样零额外依赖，代价是 preview 服务器不是生产级网关，
# 因此脚本会明确提示「长期使用建议改用 Docker 部署」。
function Start-FrontendProcess {
    param(
        [string]$Root,
        [string]$DistDir,
        [int]$BackendPort
    )

    $frontendDir = Join-Path $Root 'frontend'
    $logDir = Join-Path $Root 'install\logs'
    if (-not (Test-Path $logDir)) { New-Item -ItemType Directory -Path $logDir -Force | Out-Null }
    $logPath = Join-Path $logDir 'frontend.log'

    # vite preview 需要配置文件才能反代 /api，否则前端请求会 404
    $previewConfig = Join-Path $frontendDir 'vite.preview.config.mjs'
    # 反代目标必须跟着后端实际端口走。原来这里硬编码 8080，
    # 而后端 server.port 也是 8080，两者会和「前端自己的监听端口」撞在一起；
    # 端口一改就彻底连不上，排查起来还很绕。
    $backendUrl = "http://127.0.0.1:$BackendPort"
    $config = @"
// 由 auto_install.ps1 生成：vite preview 托管 dist 并把 /api 反代到后端。
// 直装模式不引入 Nginx，用这个文件替代生产网关的最小职责。
import { defineConfig } from 'vite'

export default defineConfig({
  preview: {
    host: '127.0.0.1',
    port: $FrontendPort,
    strictPort: true,
    proxy: {
      '/api': {
        target: '$backendUrl',
        changeOrigin: true,
      },
    },
  },
})
"@
    [IO.File]::WriteAllText($previewConfig, $config, (New-Object Text.UTF8Encoding($false)))

    $wrapperPath = Join-Path $logDir 'start-frontend.ps1'
    $wrapper = @"
Set-Location '$frontendDir'
& npx vite preview --config '$previewConfig' *>&1 | Tee-Object -FilePath '$logPath' -Append
"@
    [IO.File]::WriteAllText($wrapperPath, $wrapper, (New-Object Text.UTF8Encoding($true)))

    Write-Info "正在启动前端（日志：$logPath）…"
    $p = Start-Process -FilePath 'powershell.exe' `
        -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $wrapperPath) `
        -WindowStyle Hidden -PassThru
    Write-Ok "前端进程已启动（PID $($p.Id)）"
    return $p
}

# 本机直装总流程
function Invoke-NativeDeploy {
    param([string]$Root)

    Push-Location $Root
    try {
        # ---- 1. 构建工具链 ----
        Write-Info '检查构建工具链…'
        Assert-Jdk17 | Out-Null
        Assert-Maven
        Assert-Node

        # ---- 2. 中间件选择与配置 ----
        # 注意：-CheckOnly 也要走到这里。只检查构建工具链是不够的 ——
        # 真正最容易出问题、也最需要提前发现的是「数据库/缓存到底通不通」。
        $dbType = Resolve-DatabaseChoice
        $cacheType = Resolve-CacheChoice

        if ($CheckOnly) {
            # 预检模式只探测端口，绝不安装、绝不提问：
            # 用户跑 -CheckOnly 的意图就是「先看看环境行不行」，
            # 这时候替他装 MySQL / 问他口令都是越界。
            Write-Host ''
            if ($dbType -eq 'mysql') {
                if (Test-MysqlAvailable -TargetHost $DbHost -Port $DbPort) {
                    Write-Ok "MySQL 可用（$DbHost`:$DbPort）"
                } else {
                    Write-Warn "MySQL 不可用（$DbHost`:$DbPort 未监听）—— 实际部署时可自动安装，或改用 -Database h2"
                }
            } else {
                Write-Ok '数据库选择：H2 内置（零依赖）'
            }
            if ($cacheType -eq 'redis') {
                if (Test-RedisAvailable -TargetHost $RedisHost -Port $RedisPort) {
                    Write-Ok "Redis 可用（$RedisHost`:$RedisPort）"
                } else {
                    Write-Warn "Redis 不可用（$RedisHost`:$RedisPort 未监听）—— 实际部署时可自动安装，或改用 -Cache memory"
                }
            } else {
                Write-Ok '缓存选择：进程内（无需 Redis）'
            }
            Write-Host ''
            Write-Ok "环境预检结束：数据库=$dbType，缓存=$cacheType（未做任何改动）"
            return
        }

        if ($dbType -eq 'mysql') {
            $dbType = Resolve-MySqlConfig -Root $Root
        } else {
            Write-Info '数据库：H2 内置（零依赖）'
        }
        if ($cacheType -eq 'redis') {
            $cacheType = Resolve-CacheChoice
        } else {
            Write-Info '缓存：进程内（无需 Redis）'
        }

        # ---- 3. 写运行配置 ----
        $nativeEnv = Write-NativeEnvFile -Root $Root -DbType $dbType -CacheType $cacheType

        # ---- 4. 打包 ----
        Write-Info '开始构建项目（后端 + 前端）…'
        $jarPath = Build-Backend -Root $Root
        $distDir = Build-Frontend -Root $Root

        # ---- 5. 初始化数据库 ----
        Initialize-Database -Root $Root -DbType $dbType

        # ---- 6. 启动 ----
        #
        # 【两个进程必须用不同端口】
        # 后端 jar 内置 server.port=8080，而直装模式的前端（vite preview）
        # 也要监听一个端口。若两者都用 8080 就会抢同一个端口：
        # 后起的一方直接失败，或起来后把 API 反代到自己身上形成死循环。
        # 这里让后端固定用 前端端口+1，前端监听用户指定的端口，
        # 由前端把 /api 反代给后端 —— 与 Docker 方案（nginx → backend）一致。
        $backendPort = $FrontendPort + 1
        Write-Info "后端监听端口：$backendPort（前端 $FrontendPort 会把 /api 反代过去）"

        $envMap = Read-EnvFileToMap -Path $nativeEnv
        $backendProc = Start-BackendProcess -JarPath $jarPath -Root $Root -EnvMap $envMap `
            -BackendPort $backendPort

        $url = "http://127.0.0.1:$FrontendPort"
        # 后端要先起来，前端代理才有目标；先等后端健康检查通过
        Write-Info '等待后端就绪…'
        $backendUrl = "http://127.0.0.1:$backendPort/api/v1/auth/health"
        $backendReady = Wait-AppReady -Url $backendUrl -TimeoutSec 180
        if (-not $backendReady) {
            Write-Warn '后端启动较慢，继续启动前端（稍后可用）'
        } else {
            Write-Ok '后端已就绪'
        }

        $frontendProc = Start-FrontendProcess -Root $Root -DistDir $distDir `
            -BackendPort $backendPort

        Write-Info '等待页面可访问…'
        $ready = Wait-AppReady -Url $url -TimeoutSec 120

        # 进程号落盘：方便用户事后停服务
        $pidFile = Join-Path $Root 'install\logs\pids.txt'
        "backend_pid=$($backendProc.Id)`r`nfrontend_pid=$($frontendProc.Id)" |
            Out-File -FilePath $pidFile -Encoding utf8

        Show-DeployResult -Url $url -Ready $ready -ComposeArgs @() -Mode 'native'
        Write-Host "  进程号已记录：$pidFile" -ForegroundColor DarkGray
        Write-Host '  停止服务：Stop-Process -Id (Get-Content 该文件里的 PID)' -ForegroundColor DarkGray
        Write-Host ''
        Write-Host '  提示：直装模式用的是 vite preview，适合试用与内网验证。' -ForegroundColor DarkYellow
        Write-Host '        长期运行建议改用 Docker 部署（自带 Nginx 与进程守护）。' -ForegroundColor DarkYellow
        Write-Host ''
    } finally {
        Pop-Location
    }
}
# ===========================================================================
# 主流程
# ===========================================================================

function Invoke-Main {
    Write-Banner 'DeepSeek Harness 自动安装向导'

    Write-Host ''
    Write-Host '  本脚本会依次完成：'
    Write-Host '    1) 检测当前系统环境'
    Write-Host '    2) 下载项目源码到指定目录'
    Write-Host '    3) 按你选择的方式部署并启动'
    Write-Host '    4) 输出访问地址'
    Write-Host ''
    Write-Host "  安装日志：$script:LogFile" -ForegroundColor DarkGray

    # ---- 第 1 步：环境检测 ----
    Write-Step '检测系统环境'
    $sysInfo = Show-SystemInfo

    # ---- 第 2 步：获取源码 ----
    Write-Step '获取项目源码'
    $root = Get-ProjectSource -TargetDir $InstallDir
    if (-not $root) {
        Exit-WithError '项目源码路径为空' '请用 -InstallDir 指定一个可写目录后重试。'
    }

    # ---- 第 3 步：选择部署方式 ----
    Write-Step '选择部署方式'
    $deployMode = $Mode
    if (-not $deployMode) {
        $idx = Read-Choice -Prompt '请选择部署方式' -Default 1 -Options @(
            'Docker 部署（推荐：环境隔离、自带 Nginx、可一条命令停启）',
            '本机直接安装（不使用 Docker：自行选择 MySQL / Redis，直接用 JDK + Node 运行）'
        )
        if ($idx -eq 1) { $deployMode = 'docker' } else { $deployMode = 'native' }
    }
    Write-Ok "部署方式：$(if ($deployMode -eq 'docker') { 'Docker' } else { '本机直装' })"

    # ---- 第 4~6 步：按方式分支执行 ----
    if ($deployMode -eq 'docker') {
        Write-Step '检查 Docker 环境'
        if ($CheckOnly) {
            $st = Get-DockerStatus
            if ($st.Cli -and $st.Daemon -and $st.Compose) {
                Write-Ok 'Docker 环境完好'
            } else {
                Write-Warn "Docker 状态：CLI=$($st.Cli) daemon=$($st.Daemon) compose=$($st.Compose)"
                Write-Info '实际部署时脚本会自动安装/启动缺失的部分'
            }
            Write-Host ''
            Write-Ok '环境检查结束（-CheckOnly 模式，未做任何改动）'
            return
        }
        Write-Step '部署并启动（Docker）'
        Invoke-DockerDeploy -Root $root
    } else {
        Write-Step '检查本机运行环境'
        Write-Step '部署并启动（本机直装）'
        Invoke-NativeDeploy -Root $root
    }

    # ---- 收尾 ----
    Write-Host ''
    Write-Host ('=' * 74) -ForegroundColor DarkCyan
    Write-Host '  安装流程结束' -ForegroundColor Cyan
    Write-Host ('=' * 74) -ForegroundColor DarkCyan
    if ($script:LogFile -and (Test-Path $script:LogFile)) {
        Write-Host "  完整日志：$script:LogFile" -ForegroundColor DarkGray
    }
    Write-Host ''
}

# 脚本入口：统一兜住未预期异常，给出可读的失败信息而不是一屏堆栈
try {
    Invoke-Main
} catch {
    Write-Host ''
    Write-Host ('-' * 74) -ForegroundColor Red
    Write-Host "  未预期的错误：$($_.Exception.Message)" -ForegroundColor Red
    Write-Host ''
    if ($_.InvocationInfo -and $_.InvocationInfo.ScriptLineNumber) {
        Write-Host "  出错位置：第 $($_.InvocationInfo.ScriptLineNumber) 行" -ForegroundColor DarkGray
    }
    if ($script:LogFile -and (Test-Path $script:LogFile)) {
        Write-Host "  完整日志：$script:LogFile" -ForegroundColor DarkGray
    }
    Write-Host ('-' * 74) -ForegroundColor Red
    Write-Host ''
    Write-Host '  如果这是脚本的 bug，请把上面的日志文件一起反馈。' -ForegroundColor Yellow
    Write-Host ''
    exit 1
}