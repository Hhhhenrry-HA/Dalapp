package com.henry.dalapp.env

/**
 * Constant SSH exec argument. No untrusted text is interpolated into this program or the shell.
 * Each invocation owns one process group; the external stop request names a random operation,
 * never a PID supplied by the remote application. This is not a sandbox for third-party code.
 */
internal val mcpSshProgram = """
import sys, os, json, re, signal, time, shutil, subprocess, platform, http.client, urllib.parse
from pathlib import Path

class Fault(Exception): pass

def check(ok, reason):
    if not ok: raise Fault(reason)

def input_json():
    data = sys.stdin.buffer.read(262145)
    check(len(data) <= 262144, 'input')
    return json.loads(data)

def child(argv, cwd, **kw):
    return subprocess.Popen(argv, cwd=str(cwd), env=clean, start_new_session=True, stderr=subprocess.DEVNULL, **kw)

def finish(p):
    if p.returncode is not None: return
    try: os.killpg(p.pid, signal.SIGKILL)
    except ProcessLookupError: pass
    p.wait(timeout=3)

def version(argv, kind, minimum):
    try:
        result = subprocess.run(argv, cwd='/', env=clean, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, timeout=5, check=True).stdout.decode().strip().lstrip('v')
        check(int(result.split('.')[0]) >= minimum, kind)
        return result
    except Exception: raise Fault(kind)

def entries(meta):
    bins = meta.get('bin')
    if isinstance(bins, str): bins = {pkg.split('/')[-1]: bins}
    check(isinstance(bins, dict) and 0 < len(bins) <= 32, 'bin')
    check(all(re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9._-]{0,127}', k) and isinstance(v, str) and v for k, v in bins.items()), 'bin')
    return bins

def metadata():
    try:
        conn = http.client.HTTPSConnection('registry.npmjs.org', timeout=12)
        try:
            conn.request('GET', '/' + urllib.parse.quote(pkg, safe='@') + '/' + rev, headers={'Accept':'application/json'})
            response = conn.getresponse()
            check(response.status != 404, 'notFound')
            check(response.status == 200, 'registry')
            raw = response.read(1048577)
            check(len(raw) <= 1048576, 'registry')
            meta = json.loads(raw)
        finally: conn.close()
    except Fault: raise
    except Exception: raise Fault('network')
    check(meta['name'] == pkg and (rev == 'latest' or meta['version'] == rev), 'registry')
    integrity = meta['dist']['integrity']
    check(re.fullmatch(r'sha512-[A-Za-z0-9+/=]{88}', integrity), 'registry')
    return {'version':meta['version'], 'integrity':integrity, 'entries':sorted(entries(meta)),
            'engine':str((meta.get('engines') or {}).get('node', ''))[:100]}

def check_dir(path):
    check(path.is_dir() and not path.is_symlink() and path.resolve() == path and path.stat().st_uid == os.getuid(), 'folder')

def lock_directory(directory):
    import fcntl
    descriptor = os.open(directory, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try: fcntl.flock(descriptor, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except BlockingIOError: raise Fault('busy')
    # Open for this one process only. Python closes non-inheritable descriptors at exit.
    check(os.path.samestat(os.fstat(descriptor), os.stat(directory)), 'folder')

def package_entry(directory):
    module = directory / 'node_modules' / pkg
    check_dir(module)
    info = json.loads((module / 'package.json').read_text())
    check(info['name'] == pkg and info['version'] == rev, 'changed')
    path = (module / entries(info)[q['entry']]).resolve()
    check(module in path.parents and path.is_file(), 'bin')
    return str(path)

def install(directory):
    details = metadata()
    check(details['integrity'] == q['integrity'] and q['entry'] in details['entries'], 'changed')
    directory.mkdir(mode=0o700)
    lock_directory(directory)
    marker.write_text(key)
    (directory / 'package.json').write_text('{"private":true}')
    clean.update({'HOME':str(directory), 'npm_config_userconfig':str(directory / '.mcp-npm-user'), 'npm_config_globalconfig':'/dev/null',
        'npm_config_cache':str(directory / '.npm-cache'), 'npm_config_git':'/bin/false'})
    p = child([npm, 'install', '--prefix', str(directory), '--workspaces=false', '--ignore-scripts', '--engine-strict', '--no-audit', '--no-fund',
        '--save-exact', '--omit=dev', '--registry=https://registry.npmjs.org/', '--fetch-retries=0', '--fetch-timeout=25000',
        '--', pkg + '@' + rev], directory, stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL)
    try: check(p.wait() == 0, 'npmInstall')
    finally: finish(p)
    lock = json.loads((directory / 'package-lock.json').read_text())
    check(lock['packages']['node_modules/' + pkg]['integrity'] == q['integrity'], 'changed')
    package_entry(directory)
    return {'installed':True}

def rpc(directory):
    path = package_entry(directory)
    p = child([node, '--', path] + q['args'], directory, stdin=subprocess.PIPE, stdout=subprocess.PIPE)
    def send(value):
        p.stdin.write((json.dumps(dict(value, jsonrpc='2.0'), separators=(',', ':')) + '\n').encode())
        p.stdin.flush()
    def request(n, method, params):
        send({'id':n, 'method':method, 'params':params})
        budget = 1048576
        for _ in range(128):
            line = p.stdout.readline(budget + 1)
            budget -= len(line)
            check(budget >= 0 and line.endswith(b'\n'), 'protocol')
            msg = json.loads(line)
            check(msg.get('jsonrpc') == '2.0', 'protocol')
            if 'method' in msg:
                if 'id' in msg:
                    if msg['method'] == 'ping': send({'id':msg['id'], 'result':{}})
                    else: send({'id':msg['id'], 'error':{'code':-32601, 'message':'Method not found'}})
                continue
            check(type(msg.get('id')) is int and msg.get('id') == n and 'error' not in msg and isinstance(msg.get('result'), dict), 'protocol')
            return msg['result']
        raise Fault('protocol')
    try:
        info = request(1, 'initialize', {'protocolVersion':'2025-03-26','capabilities':{},'clientInfo':{'name':'Dalapp','version':'0.2.0'}})
        check(info.get('protocolVersion') in ('2024-11-05','2025-03-26','2025-06-18','2025-11-25'), 'protocol')
        send({'method':'notifications/initialized'})
        page = request(2, 'tools/list', {})
        tools = page['tools']
        check(isinstance(tools, list) and 0 < len(tools) <= 64 and not page.get('nextCursor'), 'tools')
        if action == 'list': return {'tools':tools}
        current = [t for t in tools if t['name'] == q['tool']]
        check(len(current) == 1 and current[0].get('inputSchema') == q['schema'] and current[0].get('description','') == q['description'], 'changed')
        return request(3, 'tools/call', {'name':q['tool'], 'arguments':q['arguments']})
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        finish(p)

def main():
    global q, pkg, rev, action, clean, node, npm, marker, key
    q = input_json()
    action, pkg, rev = q['action'], q['package'], q['revision']
    check(sys.platform == 'linux', 'linux')
    check(sys.version_info >= (3,8), 'python')
    check(re.fullmatch(r'(?:@[a-z0-9][a-z0-9._-]*/)?[a-z0-9][a-z0-9._-]*', pkg), 'input')
    check((action == 'inspect' and rev == 'latest') or re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?', rev), 'input')
    os.umask(0o077)
    home = Path.home().resolve()
    root = home / '.dalapp-mcp'
    clean = {'PATH':'/usr/local/bin:/usr/bin:/bin', 'HOME':str(home), 'LANG':'C.UTF-8'}
    node = shutil.which('node', path=clean['PATH'])
    npm = shutil.which('npm', path=clean['PATH'])
    check(home.is_dir() and os.access(str(home), os.W_OK), 'folder')
    if action == 'inspect':
        node_v = version([node, '--version'], 'node', 18)
        npm_v = version([npm, '--version'], 'npm', 8)
        return dict(metadata(), node=node_v, npm=npm_v, arch=platform.machine())
    key = q['id']
    check(re.fullmatch('[a-f0-9]{32}', key), 'input')
    directory = root / key
    marker = directory / '.owner'
    if action == 'install': root.mkdir(mode=0o700, exist_ok=True)
    if action == 'remove' and not os.path.lexists(root): return {'removed':True}
    check_dir(root)
    if action == 'install':
        check(node and npm and not os.path.lexists(directory), 'folder')
        return install(directory)
    if action == 'remove' and not os.path.lexists(directory): return {'removed':True}
    check_dir(directory)
    if action != 'stop': lock_directory(directory)
    check(marker.is_file() and not marker.is_symlink() and marker.read_text() == key, 'folder')
    if action == 'remove':
        check(shutil.rmtree.avoids_symlink_attacks, 'folder')
        shutil.rmtree(directory)
        return {'removed':True}
    run = q['run']
    check(re.fullmatch('[a-f0-9]{32}', run), 'input')
    stop = directory / ('.stop-' + run)
    if action == 'stop':
        with stop.open('x'): pass
        return {'requested':True}
    check(action in ('list', 'call') and node, 'node')
    end = time.monotonic() + 55
    def tick(*_):
        check(not os.path.lexists(stop), 'stopped')
        check(time.monotonic() < end, 'timeout')
    tick()
    signal.signal(signal.SIGALRM, tick)
    signal.setitimer(signal.ITIMER_REAL, 0.5, 0.5)
    try: return rpc(directory)
    finally:
        signal.setitimer(signal.ITIMER_REAL, 0)
        if os.path.lexists(stop): stop.unlink()

def interrupt(*_): raise Fault('interrupted')
signal.signal(signal.SIGALRM, interrupt)
signal.signal(signal.SIGHUP, interrupt)
signal.alarm(115)
try: answer = {'ok':True, 'data':main()}
except Fault as e: answer = {'ok':False, 'code':str(e)}
except Exception: answer = {'ok':False, 'code':'operation'}
print(json.dumps(answer, ensure_ascii=False, separators=(',',':')))
""".trimIndent()
