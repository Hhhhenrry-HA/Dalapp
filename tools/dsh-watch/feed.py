"""Check the published range feed, or the pinned migration candidate until rollout."""
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import sys
from urllib.error import HTTPError
from urllib.request import urlopen

root = Path(os.environ['RUNNER_TEMP'])
base = 'https://raw.githubusercontent.com/Hhhhenrry-HA/dsh-plugins/main/'
feed = root / 'feed'


def fetch(url):
    with urlopen(url, timeout=45) as response:
        return response.read(8 * 1024 * 1024 + 1)


try:
    catalog = json.loads(fetch(base + 'catalog-v2.json'))
except HTTPError as error:
    if error.code != 404:
        raise
    catalog = json.loads(fetch(base + 'catalog.json'))
    if catalog['format'] != 1:
        raise ValueError('Unexpected legacy feed')
    target = root / 'original'
    print('::notice::Testing the range migration candidate. Public v2 feed not yet available.')
else:
    if catalog['format'] != 2:
        raise ValueError('Expected v2 feed')
    target = feed
    print('Testing published range feed')

target.mkdir()
expected = {'workspace', 'regenerate', 'compaction-model', 'dalapp-mobile', 'exa-search', 'deliver-response'}
for p in catalog['plugins']:
    slug = p['name'].removeprefix('@hhhhenrry/dsh-plugin-')
    expected.remove(slug)
    name = p['file']
    if not re.fullmatch(r'hhhhenrry-dsh-plugin-[a-z0-9.-]+-[0-9a-f]{64}\.tgz', name):
        raise ValueError('Unexpected archive filename')
    data = fetch(base + name)
    if hashlib.sha256(data).hexdigest() != p['sha256']:
        raise ValueError('Checksum mismatch for ' + name)
    (target / name).write_bytes(data)
if expected:
    raise ValueError(f'Missing plugins: {expected}')
(target / ('catalog.json' if target != feed else 'catalog-v2.json')).write_text(json.dumps(catalog))
if target != feed:
    revision = '69f04ff702d60dedcd730b35648a1b5c09ca029b'
    script = fetch(f'https://raw.githubusercontent.com/Hhhhenrry-HA/Dalapp/{revision}/tools/dsh-verify/build-range-feed.py')
    if hashlib.sha256(script).hexdigest() != '1fe37a39180f6f30ac39a11d36cbfa9761c9e6941d495c7642bbf6582fb59ecd':
        raise ValueError('Migration script digest mismatch')
    subprocess.run([sys.executable, '-', target, feed], input=script, check=True)
