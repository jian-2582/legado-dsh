#!/usr/bin/env python3
"""Verify a DSH runtime or its final APK against the pinned source and manifest."""
import argparse
import contextlib
import hashlib
import importlib.util
import json
import lzma
from pathlib import Path
import posixpath
import re
import tarfile
import zipfile

ROOT = Path(__file__).resolve().parents[1]
RUNTIME = ROOT / 'third_party/dsh-go/runtime'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def verify_provenance(manifest, upstream):
    build = manifest.get('build', {})
    if build.get('upstreamRevision') != upstream['revision']:
        raise ValueError('Runtime was not built for the pinned upstream revision')
    if build.get('repackagedFromApkSha256') != upstream['runtimeBase']['apkSha256']:
        raise ValueError('Runtime base APK differs from upstream.json')
    if build.get('repackRecipeSha256') != sha((ROOT / 'dsh/repack_runtime.py').read_bytes()):
        raise ValueError('Runtime was built with a different repack recipe')
    recipe = (RUNTIME / 'build-runtime.sh').read_text(encoding='utf-8')
    version = re.search(r'^PROOT_VERSION="([^"]+)"', recipe, re.M)
    if version is None or manifest.get('prootVersion') != version.group(1):
        raise ValueError('Runtime PRoot version differs from pinned source')
    architecture = {'arm64-v8a': 'aarch64', 'x86_64': 'x86_64'}.get(manifest.get('abi'))
    pins = dict(re.findall(r'^  \[([^\]]+)\]=([0-9a-f]{64})$', recipe, re.M))
    package = f'proot_{version.group(1)}_{architecture}.deb'
    if package not in pins or build.get('prootDebSha256') != pins[package]:
        raise ValueError('Runtime PRoot package differs from pinned source')


class HashingReader:
    def __init__(self, stream):
        self.stream = stream
        self.digest = hashlib.sha256()
        self.count = 0

    def read(self, size=-1):
        data = self.stream.read(size)
        self.digest.update(data)
        self.count += len(data)
        return data


def verify(args):
    spec = importlib.util.spec_from_file_location('dsh_rtbuild', RUNTIME / 'lib/rtbuild.py')
    rt = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(rt)
    pins = json.loads((RUNTIME / 'patches/pins.json').read_text(encoding='utf-8'))
    upstream = json.loads((ROOT / 'dsh/upstream.json').read_text(encoding='utf-8'))
    selected, _ = rt.select_dsh_patches(pins, str(RUNTIME / 'patches'), 'android')
    with contextlib.ExitStack() as stack:
        if args.apk:
            apk = stack.enter_context(zipfile.ZipFile(args.apk))
            names = apk.namelist()
            if len(names) != len(set(names)):
                raise ValueError('Duplicate APK ZIP entries')
            manifest = json.loads(apk.read('assets/runtime/manifest.json'))
            archive = stack.enter_context(apk.open('assets/runtime/' + manifest['rootfs']))
            read_jni = lambda name: apk.read('lib/' + manifest['abi'] + '/' + name)
        else:
            manifest = json.loads((args.assets / 'manifest.json').read_text(encoding='utf-8'))
            archive = stack.enter_context((args.assets / manifest['rootfs']).open('rb'))
            read_jni = lambda name: (args.jni / manifest['abi'] / name).read_bytes()
        if manifest['dshPatches'] != selected:
            raise ValueError('Manifest patch list differs from current Android source')
        verify_provenance(manifest, upstream)
        for name, record in manifest['jniLibs'].items():
            data = read_jni(name)
            if len(data) != record['bytes'] or sha(data) != record['sha256']:
                raise ValueError('JNI differs from manifest: ' + name)
        compressed_sha = hashlib.file_digest(archive, 'sha256').hexdigest()
        if compressed_sha != manifest['rootfsSha256']:
            raise ValueError('Rootfs SHA-256 mismatch')
        if archive.tell() != manifest['rootfsBytes']:
            raise ValueError('Rootfs size mismatch')
        archive.seek(0)
        expected = {}
        for patch in selected:
            for relative, record in pins['patches'][patch][manifest['dshVersion']].items():
                if not rt.dsh_drop_reason(relative, manifest['abi'], True):
                    expected['opt/dsh/' + relative] = record['after']
        companion = 'opt/dsh/node_modules/@deepseek-ai/dsh-session-persistence-jsonl/lib/dsh-go-deletion.mjs'
        expected[companion] = sha((RUNTIME / 'session-deletion/core.mjs').read_bytes())
        bridge = RUNTIME / 'bridge/dsh-go-bridge'
        for file in bridge.rglob('*'):
            relative = file.relative_to(bridge)
            if file.is_file() and 'node_modules' not in relative.parts:
                expected['opt/dsh-go/dsh-go-bridge/' + relative.as_posix()] = sha(file.read_bytes())
        seen, links, regular, file_hashes = {}, {}, {}, {}
        counts = dict(dir=0, file=0, symlink=0)
        file_bytes = 0
        runtime_info = None
        uncompressed = stack.enter_context(lzma.LZMAFile(archive, 'rb'))
        tar_stream = HashingReader(uncompressed)
        with tarfile.open(fileobj=tar_stream, mode='r|') as tree:
            for member in tree:
                name = member.name
                if name != rt.norm_member(name) or name in seen or name.startswith('/') or '\\' in name:
                    raise ValueError('Unsafe or duplicate member: ' + name)
                if member.mode & 0o6000 or member.uid or member.gid:
                    raise ValueError('Unsafe ownership or mode: ' + name)
                if member.isdir():
                    kind = 'dir'
                elif member.issym():
                    kind = 'symlink'
                    links[name] = member.linkname
                elif member.isfile():
                    kind = 'file'
                    file_bytes += member.size
                    data = tree.extractfile(member).read()
                    file_hashes[name] = sha(data)
                    if name in expected:
                        if sha(data) != expected.pop(name):
                            raise ValueError('Runtime content differs from source: ' + name)
                    if name == 'etc/dsh-app/runtime.json':
                        runtime_info = json.loads(data)
                    if name.startswith('opt/dsh-go/direct/') or name == 'opt/dsh-go/boot-cache.mjs' or name.endswith('.node') or name == 'opt/dsh-go/dsh-go-bridge/node_modules/pdfjs-dist/package.json':
                        regular[name] = data
                else:
                    raise ValueError('Unexpected tar member kind: ' + name)
                seen[name] = kind
                counts[kind] += 1
        while tar_stream.read(1024 * 1024):
            pass
        if tar_stream.count != manifest['tarBytes'] or tar_stream.digest.hexdigest() != manifest['tarSha256']:
            raise ValueError('Uncompressed tar digest or size mismatch')
        if expected:
            raise ValueError('Missing source files: ' + ', '.join(sorted(expected)))
        if counts != manifest['entries'] or file_bytes != manifest['uncompressedBytes']:
            raise ValueError('Tar statistics differ from manifest')
        for name in seen:
            parent = posixpath.dirname(name)
            while parent:
                if seen.get(parent) != 'dir':
                    raise ValueError('Member lies under non-directory: ' + name)
                parent = posixpath.dirname(parent)
        for name, target in links.items():
            resolved = posixpath.normpath(posixpath.join(posixpath.dirname(name), target))
            if target.startswith('/') or resolved == '..' or resolved.startswith('../'):
                raise ValueError('Symlink escapes rootfs: ' + name)
        if not runtime_info or runtime_info['runtimeVersion'] != manifest['runtimeVersion']:
            raise ValueError('Guest and installer runtime versions differ')
        for name, entry in rt.overlay_entries(runtime_info, True, True, True).items():
            if seen.get(name) != entry.kind:
                raise ValueError('Runtime overlay member missing: ' + name)
            if entry.kind == 'file' and file_hashes[name] != sha(entry.read()):
                raise ValueError('Runtime overlay differs from source: ' + name)
            if entry.kind == 'symlink' and links[name] != entry.link:
                raise ValueError('Runtime overlay link differs from source: ' + name)
        inventory = json.loads(regular['opt/dsh-go/direct/native-addons.json'])
        actual_addons = {'/' + name: sha(data) for name, data in regular.items() if name.startswith('opt/dsh/node_modules/') and name.endswith('.node')}
        if inventory != dict(schema=1, files=actual_addons):
            raise ValueError('Direct engine addon inventory differs from packaged files')
        pdf = json.loads(regular['opt/dsh-go/dsh-go-bridge/node_modules/pdfjs-dist/package.json'])
        pdf_paths = [p for p in file_hashes if p.startswith('opt/dsh-go/dsh-go-bridge/node_modules/pdfjs-dist/')]
        if len(pdf_paths) != 190:
            raise ValueError('PDF bridge resources incomplete')
        if pdf['version'] != '6.5.438':
            raise ValueError('Wrong PDF bridge dependency')
        result = dict(runtimeVersion=manifest['runtimeVersion'], prootVersion=manifest['prootVersion'],
                      sourceRevision=upstream['revision'], patches=len(selected), entries=counts,
                      nativeAddons=len(actual_addons), rootfsSha256=compressed_sha)
        print(json.dumps(result, indent=2))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--apk', type=Path)
    parser.add_argument('--assets', type=Path, default=ROOT / 'dsh/src/main/assets/runtime')
    parser.add_argument('--jni', type=Path, default=ROOT / 'dsh/src/main/jniLibs')
    verify(parser.parse_args())


if __name__ == '__main__':
    main()
