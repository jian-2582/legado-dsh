#!/usr/bin/env python3
"""Prepare locked engine patch inputs and bridge dependencies for repack_runtime.py.

Only patch source files are restored from SRI-verified npm archives. This is not
an executable engine installation; repack_runtime.py keeps the verified release's
complete dependency tree, symlinks, binaries and Unix modes.
"""
import argparse
import base64
from concurrent.futures import ThreadPoolExecutor
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tarfile
import tempfile

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / 'third_party/dsh-go/runtime'


def prepare(args):
    if args.out.exists():
        raise ValueError('Output directory already exists: ' + str(args.out))
    args.out.mkdir(parents=True)
    engine = args.out / 'engine'
    bridge = args.out / 'bridge'
    engine.mkdir(); bridge.mkdir()
    lock_dir = RUNTIME / ('locks/dsh-' + args.dsh_version)
    lock = json.loads((lock_dir / 'package-lock.json').read_text(encoding='utf-8'))
    pins = json.loads((RUNTIME / 'patches/pins.json').read_text(encoding='utf-8'))
    paths = set()
    for versions in pins['patches'].values():
        paths.update(versions.get(args.dsh_version, {}))
    packages = lock['packages']
    plan = {}
    for relative in sorted(paths):
        candidates = [p for p in packages if p and relative.startswith(p + '/')]
        if not candidates:
            raise ValueError('Patch target absent from dependency lock: ' + relative)
        package = max(candidates, key=len)
        plan.setdefault(package, []).append(relative[len(package) + 1:])
    args.cache.mkdir(parents=True, exist_ok=True)

    def restore(item):
        package, files = item
        meta = packages[package]
        algorithm, expected = meta['integrity'].split('-', 1)
        cached = args.cache / (hashlib.sha256(meta['integrity'].encode()).hexdigest() + '.tgz')
        if not cached.exists():
            fd, temporary = tempfile.mkstemp(prefix=cached.stem + '-', suffix='.part', dir=args.cache)
            os.close(fd)
            partial = Path(temporary)
            url = meta['resolved'].replace('https://registry.npmmirror.com/', 'https://registry.npmjs.org/')
            try:
                subprocess.run(['curl.exe' if os.name == 'nt' else 'curl', '--fail', '--location',
                                '--silent', '--show-error', '--retry', '3', '--connect-timeout', '15',
                                '--max-time', '180', '--output', str(partial), url], check=True)
                data = partial.read_bytes()
                if base64.b64encode(hashlib.new(algorithm, data).digest()).decode() != expected:
                    raise ValueError('Npm integrity mismatch: ' + package)
                os.replace(partial, cached)
            finally:
                partial.unlink(missing_ok=True)
        data = cached.read_bytes()
        if base64.b64encode(hashlib.new(algorithm, data).digest()).decode() != expected:
            raise ValueError('Cached npm integrity mismatch: ' + package)
        with tarfile.open(fileobj=io.BytesIO(data), mode='r:gz') as archive:
            for relative in files:
                if '..' in Path(relative).parts or Path(relative).is_absolute():
                    raise ValueError('Unsafe package member: ' + relative)
                member = archive.getmember('package/' + relative)
                if not member.isfile():
                    raise ValueError('Patch input must be a regular file: ' + relative)
                target = engine / package / relative
                target.resolve().relative_to(engine.resolve())
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(archive.extractfile(member).read())
        return package

    with ThreadPoolExecutor(max_workers=2) as pool:
        for package in pool.map(restore, plan.items()):
            print('Verified npm source: ' + package, flush=True)
    for name in ('package.json', 'package-lock.json'):
        shutil.copyfile(lock_dir / name, engine / name)
        shutil.copyfile(RUNTIME / 'bridge/dsh-go-bridge' / name, bridge / name)
    subprocess.run([sys.executable, str(RUNTIME / 'lib/rtbuild.py'), 'patch-dsh', '--prefix', str(engine),
                    '--dsh-version', args.dsh_version, '--target', 'android', '--patches', str(RUNTIME / 'patches')], check=True)
    user_config = args.out / 'empty-user.npmrc'
    global_config = args.out / 'empty-global.npmrc'
    user_config.write_text('', encoding='utf-8'); global_config.write_text('', encoding='utf-8')
    npm = shutil.which('npm.cmd' if os.name == 'nt' else 'npm')
    if not npm:
        raise ValueError('npm is required for locked bridge dependency installation')
    subprocess.run([npm, 'ci', '--prefix', str(bridge.resolve()), '--ignore-scripts', '--omit=optional',
                    '--no-audit', '--no-fund', '--userconfig', str(user_config.resolve()),
                    '--globalconfig', str(global_config.resolve())], check=True)
    spec = importlib.util.spec_from_file_location('dsh_bridge_dependencies', RUNTIME / 'lib/bridge_dependencies.py')
    module = importlib.util.module_from_spec(spec); spec.loader.exec_module(module)
    module.pdf_files(bridge)
    print('Prepared engine=' + str(engine) + ' bridge=' + str(bridge), flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--out', required=True, type=Path)
    parser.add_argument('--cache', type=Path, default=ROOT / 'build/dsh-runtime-package-cache')
    parser.add_argument('--dsh-version', default='0.2.2-rc.1')
    prepare(parser.parse_args())


if __name__ == '__main__':
    main()
