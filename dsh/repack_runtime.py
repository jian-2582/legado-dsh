#!/usr/bin/env python3
"""Repackage a verified DSH release runtime with the pinned Android engine sources.

This preserves the release's Linux system and npm layout (including symlinks and
Unix modes). It only supports unchanged Node/Ubuntu/DSH/pnpm inputs. Use upstream
build-runtime.sh for a different base or dependency lock. Outputs are staged;
review and validate them before copying into src/main.
"""
import argparse
import copy
import hashlib
import importlib.util
import io
import json
import lzma
import os
from pathlib import Path, PurePosixPath
import re
import shutil
import subprocess
import tarfile
import tempfile
from types import SimpleNamespace
import zipfile

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / 'third_party/dsh-go/runtime'


def digest(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def load_module(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def lf(path):
    return Path(path).read_bytes().replace(b'\r\n', b'\n')


def fetch(url, destination, expected):
    destination.parent.mkdir(parents=True, exist_ok=True)
    if not destination.exists() or digest(destination) != expected:
        partial = destination.with_suffix('.part')
        subprocess.run(['curl.exe' if os.name == 'nt' else 'curl', '--fail', '--location',
                        '--silent', '--show-error', '--retry', '3', '--connect-timeout', '15',
                        '--max-time', '180', '--output', str(partial), url], check=True)
        if digest(partial) != expected:
            raise ValueError('Download SHA-256 mismatch: ' + url)
        os.replace(partial, destination)
    return destination


def safe_name(name):
    path = PurePosixPath(name)
    if path.is_absolute() or not path.parts or any(p in ('.', '..') for p in path.parts) or '\\' in name:
        raise ValueError('Unsafe archive member: ' + name)
    return path.as_posix()


def read_base(archive, directory, rt):
    entries = {}
    with tarfile.open(archive, 'r|xz') as source:
        for member in source:
            name = safe_name(member.name)
            if name in entries:
                raise ValueError('Duplicate archive member: ' + name)
            if member.isdir():
                entry = rt.Entry('dir', member.mode, origin='release-base')
            elif member.issym():
                entry = rt.Entry('symlink', member.mode, link=member.linkname, origin='release-base')
            elif member.isfile():
                target = directory / name
                target.parent.mkdir(parents=True, exist_ok=True)
                with source.extractfile(member) as stream, target.open('wb') as output:
                    shutil.copyfileobj(stream, output)
                entry = rt.Entry('file', member.mode, path=str(target), origin='release-base')
            else:
                raise ValueError('Unsupported base archive member: ' + name)
            entries[name] = entry
    return entries


def validate_tree(entries):
    import posixpath
    for name in list(entries):
        parent = posixpath.dirname(name)
        while parent:
            if parent not in entries or entries[parent].kind != 'dir':
                raise ValueError('Non-directory archive ancestor: ' + name)
            parent = posixpath.dirname(parent)
        entry = entries[name]
        if entry.kind == 'symlink':
            resolved = posixpath.normpath(posixpath.join(posixpath.dirname(name), entry.link))
            if entry.link.startswith('/') or resolved == '..' or resolved.startswith('../'):
                raise ValueError('Symlink escapes runtime: ' + name)
        if entry.mode & 0o6000:
            raise ValueError('Unexpected setuid/setgid member: ' + name)


def write_archive(entries, output, epoch, rt):
    counts = dict(dir=0, file=0, symlink=0)
    size = 0
    partial = output.with_suffix(output.suffix + '.tmp')
    with lzma.open(partial, 'wb', preset=6, check=lzma.CHECK_CRC64) as compressed:
        stream = rt.HashingWriter(compressed)
        with tarfile.open(fileobj=stream, mode='w|', format=tarfile.GNU_FORMAT) as archive:
            for name in sorted(entries, key=lambda p: p.split('/')):
                entry = entries[name]
                member = tarfile.TarInfo(name)
                member.mode, member.mtime = entry.mode, epoch
                member.uid = member.gid = 0
                member.uname = member.gname = 'root'
                counts[entry.kind] += 1
                if entry.kind == 'dir':
                    member.type = tarfile.DIRTYPE
                    archive.addfile(member)
                elif entry.kind == 'symlink':
                    member.type, member.linkname = tarfile.SYMTYPE, entry.link
                    archive.addfile(member)
                else:
                    data = entry.read()
                    member.size = len(data)
                    size += len(data)
                    archive.addfile(member, io.BytesIO(data))
    os.replace(partial, output)
    return dict(archive=output.name, archiveBytes=output.stat().st_size,
                archiveSha256=digest(output), tarBytes=stream.n, tarSha256=stream.h.hexdigest(),
                uncompressedBytes=size, counts=counts)


def build(args):
    rt = load_module('dsh_rtbuild', RUNTIME / 'lib/rtbuild.py')
    upstream = json.loads((ROOT / 'dsh/upstream.json').read_text(encoding='utf-8'))
    if digest(args.apk) != upstream['runtimeBase']['apkSha256']:
        raise ValueError('APK differs from upstream.json runtimeBase pin')
    if args.out.exists():
        raise ValueError('Output directory already exists: ' + str(args.out))
    recipe = (RUNTIME / 'build-runtime.sh').read_text(encoding='utf-8')
    pins = dict(re.findall(r'^  \[([^\]]+)\]=([0-9a-f]{64})$', recipe, re.M))
    proot_version = re.search(r'^PROOT_VERSION="([^"]+)"', recipe, re.M).group(1)
    patch_pins = json.loads((RUNTIME / 'patches/pins.json').read_text(encoding='utf-8'))
    patches, _ = rt.select_dsh_patches(patch_pins, str(RUNTIME / 'patches'), 'android')
    names = set()
    for patch in patches:
        names.update(patch_pins['patches'][patch]['0.2.2-rc.1'])
    print('Validating pinned engine and bridge', flush=True)
    rt.cmd_patch_dsh(SimpleNamespace(prefix=str(args.engine_prefix), dsh_version='0.2.2-rc.1',
                                    target='android', patches=str(RUNTIME / 'patches'), record=False,
                                    out=None, target_report=None))
    bridge_dependencies = load_module('dsh_bridge_dependencies', RUNTIME / 'lib/bridge_dependencies.py')
    bridge_dependencies.pdf_files(args.bridge_prefix)
    with tempfile.TemporaryDirectory(prefix='dsh-runtime-', dir=ROOT / 'build') as temporary:
        work = Path(temporary)
        with zipfile.ZipFile(args.apk) as apk:
            base = json.loads(apk.read('assets/runtime/manifest.json'))
            if base['abi'] != 'arm64-v8a' or base['schema'] != 1 or base['rootfsFormat'] != 'tar.xz':
                raise ValueError('Expected the pinned arm64 single-archive runtime')
            for key in ('DSH', 'NODE', 'UBUNTU', 'PNPM'):
                version = re.search(r'^' + key + r'_VERSION="\$\{' + key + r'_VERSION:-([^}]+)\}"', recipe, re.M).group(1)
                if base[key.lower() + 'Version'] != version:
                    raise ValueError('Base ' + key + ' changed; use upstream full runtime build')
            for name, key in [('ubuntu-base-24.04.5-base-arm64.tar.gz', 'ubuntuBaseSha256'),
                              ('node-v24.22.1-linux-arm64.tar.xz', 'nodeSha256')]:
                if pins[name] != base['build'][key]:
                    raise ValueError('Base input changed: ' + name)
            lock = RUNTIME / ('locks/dsh-' + base['dshVersion']) / 'package-lock.json'
            if hashlib.sha256(lf(lock)).hexdigest() != base['build']['dshLockSha256'] or lf(lock) != lf(args.engine_prefix / 'package-lock.json'):
                raise ValueError('DSH lock changed; use upstream full runtime build')
            archive = work / safe_name(base['rootfs'])
            with apk.open('assets/runtime/' + base['rootfs']) as source, archive.open('wb') as output:
                shutil.copyfileobj(source, output)
            if digest(archive) != base['rootfsSha256']:
                raise ValueError('Base rootfs SHA-256 mismatch')
            print('Reading verified base tree', flush=True)
            entries = read_base(archive, work / 'tree', rt)
            output_assets = args.out / 'assets/runtime'
            output_assets.mkdir(parents=True)
            jni_dir = args.out / 'jniLibs/arm64-v8a'
            jni_dir.mkdir(parents=True)
            for name, record in base['jniLibs'].items():
                data = apk.read('lib/arm64-v8a/' + safe_name(name))
                if hashlib.sha256(data).hexdigest() != record['sha256']:
                    raise ValueError('Base JNI mismatch: ' + name)
                (jni_dir / name).write_bytes(data)
            for name in apk.namelist():
                if name.startswith('assets/runtime/licenses/') and not name.endswith('/'):
                    target = args.out / safe_name(name)
                    target.parent.mkdir(parents=True, exist_ok=True)
                    target.write_bytes(apk.read(name))
        print('Updating pinned PRoot ' + proot_version, flush=True)
        deb_name = 'proot_' + proot_version + '_aarch64.deb'
        deb = fetch('https://packages.termux.dev/apt/termux-main/pool/main/p/proot/' + deb_name,
                    args.cache / deb_name, pins[deb_name])
        _, data_tar = rt.read_deb(str(deb))
        with tarfile.open(fileobj=io.BytesIO(data_tar)) as package:
            for name, inner in [('libproot.so', 'bin/proot'), ('libproot-loader.so', 'libexec/proot/loader')]:
                member = next(m for m in package if m.name.removeprefix('./') == 'data/data/com.termux/files/usr/' + inner)
                (jni_dir / name).write_bytes(package.extractfile(member).read())
        original_proot = digest(jni_dir / 'libproot.so')
        rt.cmd_patch_dynstr(SimpleNamespace(file=str(jni_dir / 'libproot.so'), old='libtalloc.so.2', new='libtalloc.so'))
        source_name = 'proot-v' + proot_version + '.zip'
        source = fetch('https://github.com/termux/proot/archive/v' + proot_version + '.zip',
                       args.cache / source_name, pins[source_name])
        with zipfile.ZipFile(source) as package:
            name = next(n for n in package.namelist() if n.endswith('/COPYING') and n.count('/') == 1)
            (output_assets / 'licenses/proot-COPYING.txt').write_bytes(package.read(name))
        for name in names:
            path = 'opt/dsh/' + safe_name(name)
            if path not in entries and rt.dsh_drop_reason(name, 'arm64-v8a', True):
                continue
            if path not in entries or entries[path].kind != 'file':
                raise ValueError('Patch target absent from base: ' + path)
            entries[path] = rt.Entry('file', entries[path].mode, path=str(args.engine_prefix / name), origin='dsh')
        companion = 'node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/dsh-go-deletion.mjs'
        entries['opt/dsh/' + companion] = rt.Entry('file', 0o644, path=str(args.engine_prefix / companion), origin='dsh')
        bridge = work / 'bridge'
        subprocess.run([shutil.which('python') or 'python3', str(RUNTIME / 'lib/bridge_dependencies.py'),
                        '--prefix', str(args.bridge_prefix), '--out', str(bridge)], check=True)
        bridge_root = 'opt/dsh-go/dsh-go-bridge'
        entries = {p: e for p, e in entries.items() if p != bridge_root and not p.startswith(bridge_root + '/')}
        for file in sorted(bridge.rglob('*')):
            name = bridge_root + '/' + file.relative_to(bridge).as_posix()
            entries[name] = rt.Entry('dir', 0o755, origin='bridge') if file.is_dir() else rt.Entry('file', 0o644, path=str(file), origin='bridge')
        entries[bridge_root] = rt.Entry('dir', 0o755, origin='bridge')
        identity = hashlib.sha256()
        identity.update(lf(__file__))
        identity.update(upstream['revision'].encode())
        identity.update(base['rootfsSha256'].encode())
        identity.update(pins[deb_name].encode())
        for source in sorted(RUNTIME.rglob('*')):
            relative = source.relative_to(RUNTIME)
            if source.is_file() and relative.parts[0] in ('lib', 'boot', 'direct', 'session-deletion') and '__pycache__' not in relative.parts:
                identity.update(relative.as_posix().encode()); identity.update(lf(source))
        for path in sorted(names):
            identity.update(path.encode()); identity.update((args.engine_prefix / path).read_bytes())
        for file in sorted(bridge.rglob('*')):
            if file.is_file():
                identity.update(file.relative_to(bridge).as_posix().encode()); identity.update(file.read_bytes())
        runtime_info = {key: base[key] for key in ('abi', 'dshVersion', 'nodeVersion', 'pnpmVersion', 'ubuntuVersion')}
        runtime_info.update(runtimeVersion=base['runtimeVersion'].rsplit('-', 1)[0] + '-legado-' + identity.hexdigest()[:12],
                            prootVersion=proot_version, dshPatches=patches,
                            dshGoBridge=json.loads((bridge / 'package.json').read_text())['version'],
                            upgrade=base['upgrade'])
        entries.update(rt.overlay_entries(runtime_info, with_python=True, with_pnpm=True, with_bridge=True))
        entries['opt/dsh-go/direct/native-addons.json'] = rt.Entry('file', 0o644, data=(json.dumps(rt.direct_native_inventory(entries), sort_keys=True) + '\n').encode(), origin='overlay')
        validate_tree(entries)
        print('Writing updated rootfs archive', flush=True)
        stats = write_archive(entries, output_assets / 'rootfs-arm64-v8a.tar.xz', base['build']['sourceDateEpoch'], rt)
        stats['upgrade'] = base['upgrade']
        report = args.out / 'build-report.json'
        report.write_text(json.dumps(stats, indent=2) + '\n')
        jni = copy.deepcopy(base['jniLibs'])
        for name in ('libproot.so', 'libproot-loader.so'):
            path = jni_dir / name
            info = rt.elf_summary(path.read_bytes())
            if info['machine'] != 'aarch64':
                raise ValueError('Wrong PRoot architecture')
            jni[name].update(sha256=digest(path), bytes=path.stat().st_size,
                             source='termux-main proot ' + proot_version + ' (' + deb_name + ')',
                             originalSha256=original_proot if name == 'libproot.so' else None,
                             **{k: info.get(k) for k in ('machine', 'type', 'needed', 'soname', 'minLoadAlign')})
        jni_path = args.out / 'jnilibs.json'
        jni_path.write_text(json.dumps(jni, indent=2) + '\n')
        versions = copy.deepcopy(base)
        versions.update(runtime_info)
        versions['build'].update(baseInputsSha256_12=base['build']['inputsSha256_12'],
                                 inputsSha256_12=identity.hexdigest()[:12],
                                 repackagedFromApkSha256=digest(args.apk), upstreamRevision=upstream['revision'],
                                 repackRecipeSha256=digest(__file__), prootDebSha256=pins[deb_name])
        rt.cmd_manifest(SimpleNamespace(report=str(report), jnilibs=str(jni_path), versions=json.dumps(versions),
                                        abi='arm64-v8a', out=str(output_assets / 'manifest.json')))
        print('Staged runtime: ' + runtime_info['runtimeVersion'], flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', required=True, type=Path)
    parser.add_argument('--engine-prefix', required=True, type=Path)
    parser.add_argument('--bridge-prefix', required=True, type=Path)
    parser.add_argument('--out', required=True, type=Path)
    parser.add_argument('--cache', type=Path, default=ROOT / 'build/dsh-runtime-cache')
    build(parser.parse_args())


if __name__ == '__main__':
    main()
