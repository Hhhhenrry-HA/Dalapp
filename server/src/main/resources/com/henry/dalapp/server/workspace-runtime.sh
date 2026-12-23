# Invoked by the existing server shell, in the assistant's workspace. Positional arguments
# are constants from the signed server package; no code or paths are taken from the request.
set -eu
umask 077

# Only print host setup suggestions. Package management and its privileges belong to the owner.
if command -v apt-get >/dev/null; then
    python_setup='apt-get install python3 python3-venv'
    node_setup='apt-get install nodejs npm'
    office_setup='apt-get install libreoffice-writer libreoffice-calc libreoffice-impress'
elif command -v dnf >/dev/null; then
    python_setup='dnf install python3 python3-pip'
    node_setup='dnf install nodejs npm'
    office_setup='dnf install libreoffice-writer libreoffice-calc libreoffice-impress'
else
    python_setup='Install Python 3.11+ including venv and ensurepip using the system package manager.'
    node_setup='Install Node.js and npm using the system package manager.'
    office_setup='Install LibreOffice Writer, Calc and Impress using the system package manager.'
fi
if [ "$1" = inspect ]; then
    # Run version checks outside the workspace (e.g. npm reads local configuration).
    (
        cd /
        for tool in node npm libreoffice; do
            if path=$(command -v "$tool"); then
                if version=$("$path" --version); then
                    printf '%s: %s %s\n' "$tool" "$path" "$version"
                else
                    printf '%s: %s failed its version check\n' "$tool" "$path"
                fi
            else
                printf '%s: not found\n' "$tool"
            fi
        done
        if ! command -v node >/dev/null || ! command -v npm >/dev/null; then
            printf 'Node.js host setup (administrator): %s\n' "$node_setup"
        fi
        if ! command -v libreoffice >/dev/null; then
            printf 'LibreOffice for PDF export and formula recalculation (administrator): %s\n' "$office_setup"
        fi
    )
fi
# Versioned installs allow an older distribution to keep its system python3 unchanged.
python=''
for candidate in python3 python3.11 python3.12 python3.13 python3.14 python3.15; do
    if path=$(command -v "$candidate"); then
        if "$path" -I -B -c 'import sys; print("Python:", sys.executable, sys.version.split()[0]); sys.exit(not (sys.version_info >= (3, 11) and sys.version_info.releaselevel == "final"))'; then
            python=$path
            break
        fi
        printf '%s: incompatible or failed version check\n' "$path"
    fi
done
if [ -z "$python" ]; then
    printf 'Python 3.11+ required. Check the distribution version first. Host setup (administrator): %s\n' "$python_setup"
    printf 'If the default is older, install a supported stable Python 3.11–3.15 with venv alongside it in /usr/bin or /usr/local/bin, then inspect again.\n'
    [ "$1" = inspect ] && exit 0
    exit 1
fi

# Isolated mode omits the workspace, user site and PYTHON* settings from module lookup.
exec "$python" -I -B - "$python_setup" "$@" <<'PY'
import importlib.util
import os
from pathlib import Path
import shutil
import subprocess
import sys

setup, action, relative, index, *requirements = sys.argv[1:]
inspect = action == 'inspect'
can_create = all(importlib.util.find_spec(name) for name in ('venv', 'ensurepip'))
if not can_create:
    print('Missing venv or ensurepip. Host setup (administrator):', setup, flush=True)

# Inspect and verify in a fresh interpreter. The verification mode requires exact versions and
# loads the C extensions too: distribution metadata alone cannot establish a working wheel.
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
if inspect:
    subprocess.run([sys.executable, '-I', '-B', '-c', probe, 'system', *requirements], check=True)

# A sibling of workspace is private to this assistant and is removed with its home. Never
# install over an existing project directory or follow a symlink supplied in place of it.
workspace = Path.cwd()
root = Path(os.path.abspath(relative))
if workspace.name != 'workspace' or root.parent != workspace.parent or root.is_symlink():
    sys.exit('Unexpected Office runtime location.')
owner = root / '.dalapp-office-v1'
env = root / 'venv'
ready = root / '.ready'
interpreter = env / 'bin' / 'python'
if not root.exists():
    if inspect:
        print('Office runtime is not prepared.')
        sys.exit(0)
    if not can_create:
        sys.exit('Host setup required.')
    root.mkdir(mode=0o700)
    owner.touch(exist_ok=False)
if (not root.is_dir() or root.stat().st_uid != os.geteuid() or root.stat().st_mode & 0o077 or
        owner.is_symlink() or not owner.is_file() or env.is_symlink() or ready.is_symlink()):
    sys.exit('Office runtime path conflict. Inspect the assistant directory before proceeding.')

creating = not ready.exists()
if creating:
    if inspect:
        print('Office runtime is incomplete. Use prepare_office to rebuild it.')
        sys.exit(0)
    if not can_create:
        sys.exit('Host setup required.')
    if env.exists():
        # Only this marked, incomplete environment is disposable. rmtree does not follow links.
        shutil.rmtree(env)
    try:
        subprocess.run([sys.executable, '-I', '-B', '-m', 'venv', '--copies', str(env)], check=True)
    except subprocess.CalledProcessError:
        sys.exit('Cannot create the virtual environment. Check permissions, disk space and host setup: ' + setup)
elif not ready.is_file():
    sys.exit('Invalid Office runtime completion marker.')

config = env / 'pyvenv.cfg'
if (not interpreter.is_file() or interpreter.resolve() != interpreter or
        not config.is_file() or config.is_symlink() or (env / 'lib').is_symlink() or
        'include-system-site-packages = false' not in config.read_text(encoding='utf-8').splitlines()):
    sys.exit('Invalid Office environment. Inspect the runtime directory before proceeding.')
if creating:
    # Do not inherit pip configuration, credentials or alternate package indexes. Accept only
    # the enumerated binary distributions; a missing compatible wheel must fail the install.
    subprocess.run([str(interpreter), '-I', '-B', '-m', 'pip', '--isolated', '--disable-pip-version-check',
                    '--no-input', '--no-cache-dir', 'install', '--only-binary=:all:', '--no-deps',
                    '--index-url', index, *requirements], check=True, cwd='/',
                   env={'PATH': os.environ['PATH'], 'LANG': 'C.UTF-8', 'HOME': str(root),
                        'PIP_CONFIG_FILE': os.devnull})

print('Office import checks:', flush=True)
try:
    subprocess.run([str(interpreter), '-I', '-B', '-c', probe, 'verify', *requirements], check=True)
except subprocess.CalledProcessError:
    if not creating:
        sys.exit('Verification failed. Have the owner inspect and move aside ' + relative + ' before preparing again.')
    sys.exit('Installation failed its import checks; this environment has not been marked ready.')
if creating:
    ready.touch(exist_ok=False)
print('Office interpreter (from workspace root):', relative + '/venv/bin/python -I')
PY
