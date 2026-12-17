"""Build a range-aware feed and a v1 feed from verified Dalapp distribution archives."""
import argparse
import gzip
import hashlib
import io
import json
from pathlib import Path
import tarfile

RANGE = '>=0.3.0-rc.1 <0.4.0-0'
# One-time migrations from the published rc.1-only packages. Never silently
# relax a new package's own engine constraints.
MIGRATIONS = {
    ('dalapp-mobile', '0.1.0-alpha.3'): '0.1.0-alpha.5',
    ('workspace', '0.1.0-alpha.1'): '0.1.0-alpha.3',
    ('regenerate', '0.2.0-rc.1'): '0.2.0-rc.3',
}


def encode(data):
    return (json.dumps(data, ensure_ascii=False, indent=2) + '\n').encode()


def migrate(p, raw):
    if hashlib.sha256(raw).hexdigest() != p['sha256']:
        raise ValueError('Bad checksum for ' + p['name'])
    with tarfile.open(fileobj=io.BytesIO(raw), mode='r:gz') as src:
        manifest = json.load(src.extractfile('package/package.json'))
        if (manifest['name'], manifest['version']) != (p['name'], p['version']):
            raise ValueError('Manifest mismatch')
        slug = p['name'].removeprefix('@hhhhenrry/dsh-plugin-')
        version = MIGRATIONS.get((slug, p['version']))
        engine = manifest['engines']['dsh']
        if not version:
            if engine not in (RANGE, '>=0.3.0-alpha.1'):
                raise ValueError(f'Check {slug} engine before publishing: {engine}')
            return raw
        if engine != '0.3.0-rc.1':
            raise ValueError('Unexpected original engine')
        manifest['engines']['dsh'] = RANGE
        manifest['version'] = p['version'] = version
        buf = io.BytesIO()
        with tarfile.open(fileobj=buf, mode='w') as dst:
            for item in src:
                if item.isdir():
                    continue
                if not item.isfile():
                    raise ValueError(item.name)
                body = encode(manifest) if item.name == 'package/package.json' else src.extractfile(item).read()
                info = tarfile.TarInfo(item.name)
                info.size, info.mode = len(body), item.mode
                dst.addfile(info, io.BytesIO(body))
        return gzip.compress(buf.getvalue(), mtime=0)


def build(source, output):
    catalog = json.loads((source / 'catalog.json').read_bytes())
    if catalog['format'] != 1 or source.resolve() == output.resolve():
        raise ValueError('Use a v1 input and a separate output directory')
    output.mkdir(parents=True, exist_ok=True)
    for p in catalog['plugins']:
        prefix = p['name'][1:].replace('/', '-')
        filename = f"{prefix}-{p['version']}-{p['sha256']}.tgz"
        if filename != p['file'] or Path(filename).name != filename:
            raise ValueError('Invalid archive name')
        data = migrate(p, (source / filename).read_bytes())
        p['sha256'] = hashlib.sha256(data).hexdigest()
        p['file'] = f"{prefix}-{p['version']}-{p['sha256']}.tgz"
        (output / p['file']).write_bytes(data)
        p['dsh'] = ['0.3.0-rc.1', '0.3.0-rc.3']
    (output / 'catalog.json').write_bytes(encode(catalog))
    for p in catalog['plugins']:
        p['dsh'] = [RANGE]
    catalog['format'] = 2
    (output / 'catalog-v2.json').write_bytes(encode(catalog))


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    build(args.source, args.output)
