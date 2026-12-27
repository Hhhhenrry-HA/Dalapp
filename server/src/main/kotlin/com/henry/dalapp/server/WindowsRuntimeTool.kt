package com.henry.dalapp.server

import com.henry.dalapp.agent.AgentTool
import java.util.Base64

internal const val WINDOWS_SHELL_NOTE = "Runs Windows PowerShell 5.1 without a profile or interactive input. " +
    "The initial PATH contains Windows system directories; use the executable path from workspace_runtime for installed runtimes. " +
    "In a project workspace, PATH starts with the tool directories the user registered for that project, such as Git or a JDK. " +
    "Stderr is captured separately from stdout. Redirecting a native program's stderr with 2>&1 turns its first stderr line into a terminating error, so leave stderr unredirected."

internal fun windowsRuntimeTool(command: AgentTool): AgentTool = RuntimeCommandTool(command, """
        Inspect script runtimes installed in standard locations on this Windows computer. Stdout lists executable paths, versions, Python import checks and missing requirements.
        $PREPARE needs a stable Python 3.11+ with venv. After confirmation it creates or checks the assistant's private Office environment using pinned binary wheels from PyPI. Use the reported Python executable with shell. System Python and PATH stay unchanged.
    """.trimIndent(), command = ::windowsRuntimeCommand, summary = { install ->
        if (install) "在此电脑为当前助手准备办公环境（$OFFICE_HOME）。不修改系统 Python。下载来源：$INDEX\n${wheels.joinToString("、")}"
        else "检查此电脑的 Python、Node.js、办公依赖和可用命令，不安装软件。"
    })

private fun windowsRuntimeCommand(action: String) = """
    ${'$'}workspace = (Get-Location).ProviderPath
    Set-Location -LiteralPath ${'$'}env:SystemRoot
    [Environment]::CurrentDirectory = ${'$'}env:SystemRoot
    ${'$'}programFiles = ${'$'}env:ProgramFiles
    if (${'$'}env:ProgramW6432) { ${'$'}programFiles = ${'$'}env:ProgramW6432 }
    if ('$action' -eq '$INSPECT' -and ${'$'}programFiles) {
        ${'$'}node = Join-Path ${'$'}programFiles 'nodejs\node.exe'
        ${'$'}npm = Join-Path ${'$'}programFiles 'nodejs\node_modules\npm\bin\npm-cli.js'
        ${'$'}office = Join-Path ${'$'}programFiles 'LibreOffice\program\soffice.com'
        if (Test-Path -LiteralPath ${'$'}node -PathType Leaf) {
            Write-Output "Node.js: ${'$'}node"
            & ${'$'}node --version
            if (Test-Path -LiteralPath ${'$'}npm -PathType Leaf) {
                Write-Output "npm: ${'$'}npm"
                & ${'$'}node ${'$'}npm --version
            } else { Write-Output 'npm: not found in the Node.js installation' }
        } else { Write-Output 'Node.js and npm: not found in Program Files' }
        if (Test-Path -LiteralPath ${'$'}office -PathType Leaf) {
            Write-Output "LibreOffice: ${'$'}office"
            & ${'$'}office --version
        } else { Write-Output 'LibreOffice: not found in Program Files (for PDF export and formula recalculation)' }
    }
    ${'$'}python = ${'$'}null
    ${'$'}bases = @(${'$'}programFiles)
    if (${'$'}env:LOCALAPPDATA) { ${'$'}bases += Join-Path ${'$'}env:LOCALAPPDATA 'Programs\Python' }
    foreach (${'$'}base in ${'$'}bases) {
        if (!${'$'}base -or !(Test-Path -LiteralPath ${'$'}base -PathType Container)) { continue }
        foreach (${'$'}install in (Get-ChildItem -LiteralPath ${'$'}base -Directory -Filter 'Python3*' | Sort-Object Name -Descending)) {
            ${'$'}candidate = Join-Path ${'$'}install.FullName 'python.exe'
            if (!(Test-Path -LiteralPath ${'$'}candidate -PathType Leaf)) { continue }
            & ${'$'}candidate -I -B -X utf8 -c 'import sys; print(sys.executable, sys.version.split()[0]); sys.exit(not (sys.version_info >= (3, 11) and sys.version_info.releaselevel == ''final''))'
            if (${'$'}LASTEXITCODE -eq 0) { ${'$'}python = ${'$'}candidate; break }
        }
        if (${'$'}python) { break }
    }
    if (!${'$'}python) {
        Write-Output 'Stable Python 3.11+ not found in standard locations. Ask the owner to install Python with venv and ensurepip.'
        if ('$action' -eq '$INSPECT') { exit 0 }
        exit 1
    }
    & ${'$'}python -I -B -X utf8 -c "exec(__import__('base64').b64decode('$windowsRuntimePython'))" '$action' ${'$'}workspace '$INDEX' ${wheels.joinToString(" ")}
    exit ${'$'}LASTEXITCODE
""".trimIndent()

// Encoded to give the Win32 native argument parser a Python program with no embedded double quotes.
private val windowsRuntimePython = Base64.getEncoder().encodeToString("""
    import importlib.util, os, stat, subprocess, sys
    from pathlib import Path

    action, workspace, index, *requirements = sys.argv[1:]
    inspect = action == '$INSPECT'
    python_options = ['-I', '-B', '-X', 'utf8']
    can_create = all(importlib.util.find_spec(name) for name in ('venv', 'ensurepip'))
    if not can_create:
        print('Python setup requires venv and ensurepip.', flush=True)

    probe = '''
    import importlib, importlib.metadata, sys
    modules = {'python-pptx':'pptx', 'python-docx':'docx', 'Pillow':'PIL.Image', 'lxml':'lxml.etree'}
    bad = False
    for item in sys.argv[2:]:
        name, version = item.split('==')
        try:
            importlib.import_module(modules.get(name, name.lower().replace('-', '_')))
            found = importlib.metadata.version(name)
            print(name, found)
            if sys.argv[1] == 'verify' and found != version:
                print('Expected', item, file=sys.stderr)
                bad = True
        except Exception as exc:
            print(name, type(exc).__name__, str(exc))
            bad = True
    if bad and sys.argv[1] == 'verify':
        sys.exit('Office dependency verification failed.')
    '''

    def checked(path, kind):
        try:
            info = path.lstat()
        except FileNotFoundError:
            return False
        valid = stat.S_ISDIR if kind == 'directory' else stat.S_ISREG
        if (info.st_file_attributes & stat.FILE_ATTRIBUTE_REPARSE_POINT or not valid(info.st_mode)
                or (kind == 'file' and info.st_nlink != 1)):
            sys.exit('Office runtime path conflict: ' + str(path))
        return True

    if inspect:
        print('System Python import checks:', flush=True)
        subprocess.run([sys.executable, *python_options, '-c', probe, 'system', *requirements], check=True)

    workspace = Path(workspace)
    if workspace.name.lower() != 'workspace' or not workspace.is_absolute():
        sys.exit('Unexpected workspace location for Office runtime.')
    root = workspace.parent / 'office-runtime'
    owner = root / '.dalapp-office-v1'
    env = root / 'venv'
    ready = root / '.ready'
    interpreter = env / 'Scripts' / 'python.exe'
    creating = not checked(root, 'directory')
    if creating:
        if inspect:
            print('Office runtime is not prepared.')
            sys.exit(0)
        if not can_create:
            sys.exit('Python host setup required.')
        root.mkdir()
        with owner.open('x', encoding='utf-8') as marker:
            marker.write('dalapp-office-v1')
        subprocess.run([sys.executable, *python_options, '-m', 'venv', '--copies', str(env)], check=True)
    elif not checked(owner, 'file') or owner.read_text(encoding='utf-8') != 'dalapp-office-v1':
        sys.exit('Office runtime path is not owned by this setup. Ask the owner to inspect it.')
    elif not checked(ready, 'file'):
        print('Office runtime is incomplete. Ask the owner to check and move aside ' + str(root) + ' before preparing again.')
        sys.exit(0 if inspect else 1)

    if not all(checked(path, 'directory') for path in (env, env / 'Scripts', env / 'Lib', env / 'Lib' / 'site-packages')):
        sys.exit('Office runtime directories are incomplete.')
    config = env / 'pyvenv.cfg'
    if (not checked(interpreter, 'file') or not checked(config, 'file') or
            'include-system-site-packages = false' not in config.read_text(encoding='utf-8').lower()):
        sys.exit('Office runtime interpreter could not be verified.')
    if creating:
        pip_env = dict(os.environ, PIP_CONFIG_FILE=os.devnull, PYTHONUTF8='1')
        subprocess.run([str(interpreter), *python_options, '-m', 'pip', '--isolated', '--disable-pip-version-check',
                        '--no-input', '--no-cache-dir', 'install', '--only-binary=:all:', '--no-deps',
                        '--index-url', index, *requirements], env=pip_env, check=True)

    print('Office runtime import checks:', flush=True)
    subprocess.run([str(interpreter), *python_options, '-c', probe, 'verify', *requirements], check=True)
    if creating:
        ready.touch(exist_ok=False)
    print('Office interpreter:', interpreter)
""".trimIndent().encodeToByteArray())
