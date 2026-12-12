import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from tempfile import TemporaryDirectory
import zipfile

ROOT = Path(__file__).resolve().parents[2]
ARTIFACT = 'windows-amd64'
BINARIES = ('Moerise.exe', 'moerise-cli.exe')
PACKAGE_FILES = ('LICENSE', 'MEMOS-LICENSE', 'WINDOWS.md', 'THIRD-PARTY-NOTICES.txt')
NOTICE_NAME = re.compile(r'(?:licen[cs]e|notice|copying|unlicense|copyright|patents)(?:[-._].*)?', re.I)


def archive_name(version):
    if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', version):
        raise ValueError(f'Invalid Windows package version: {version}')
    return f'moerise_{version}_windows_amd64.zip'


def package_digest(path):
    with path.open('rb') as file:
        return hashlib.file_digest(file, 'sha256').hexdigest()


def check_archive(archive):
    entries = archive.infolist()
    names = [entry.filename for entry in entries]
    if len(names) != len(set(name.casefold() for name in names)):
        raise ValueError('Windows ZIP contains duplicate names on a case-insensitive filesystem')
    if set(names) != set(BINARIES + PACKAGE_FILES) or any(not entry.file_size for entry in entries):
        raise ValueError('Windows ZIP is missing required files or contains unexpected entries')
    for binary in BINARIES:
        with archive.open(binary) as file:
            if file.read(2) != b'MZ':
                raise ValueError(f'{binary} is not a Windows executable')
    if archive.getinfo(BINARIES[0]).CRC == archive.getinfo(BINARIES[1]).CRC:
        raise ValueError('Windows desktop and CLI executables must be distinct')
    notices = archive.read('THIRD-PARTY-NOTICES.txt').decode('utf-8')
    for required in ('github.com/wailsapp/wails/v3 v3.1.0', 'github.com/wailsapp/go-webview2', '@codemirror/view'):
        if required not in notices:
            raise ValueError(f'Windows third-party notices lack {required}')


def verify_artifact(root, sha, version):
    name = archive_name(version)
    folder = root / ARTIFACT
    archive = folder / name
    metadata = json.loads((folder / (name + '.json')).read_text(encoding='utf-8'))
    expected = dict(commit=sha, version=version, archive=name, sha256=package_digest(archive))
    if metadata != expected:
        raise ValueError('Windows ZIP metadata does not match the package, source commit and version')
    with zipfile.ZipFile(archive) as zipped:
        check_archive(zipped)
        bad_entry = zipped.testzip()
        if bad_entry is not None:
            raise ValueError(f'Windows ZIP contains a corrupted file: {bad_entry}')
    return archive, expected['sha256']


def go_command(*args, env):
    return subprocess.check_output(['go', *args], cwd=ROOT, env=env, encoding='utf-8').strip()


def notices_for(directory):
    return sorted(path for path in directory.iterdir() if path.is_file() and NOTICE_NAME.fullmatch(path.name))


def third_party_notices(env):
    entries = {}
    module_fields = '{{with .Module}}{{if not .Main}}{{.Path}}\t{{.Version}}\t{{.Dir}}{{end}}{{end}}'
    for module in set(go_command('list', '-deps', '-tags=production', '-f', module_fields,
                                 '.', './cmd/moerise-desktop', env=env).splitlines()):
        if not module:
            continue
        name, version, directory = module.split('\t')
        directory = Path(directory)
        key = f'{name} {version}'
        entries[key] = notices_for(directory)
        if name == 'github.com/wailsapp/wails/v3':
            for library in ('internal/webview2/webviewloader', 'internal/go-common-file-dialog'):
                entries[f'{key} / {library}'] = notices_for(directory / library)
    entries['Go standard library'] = notices_for(Path(go_command('env', 'GOROOT', env=env)))
    lock = json.loads((ROOT / 'web/package-lock.json').read_text(encoding='utf-8'))
    for package, info in lock['packages'].items():
        directory = ROOT / 'web' / package
        if package and not info.get('dev') and directory.is_dir():
            licenses = notices_for(directory)
            if package == 'node_modules/qrcode-generator' and not licenses:
                licenses = [ROOT / 'web/src/QR-CODE-LICENSE']
            if licenses or not info.get('optional'):
                entries[f'{package.rsplit("node_modules/", 1)[1]} {info["version"]}'] = licenses
    missing = sorted(name for name, paths in entries.items() if not paths or not all(path.is_file() for path in paths))
    if missing:
        raise ValueError(f'Cannot locate third-party notices for {", ".join(missing)}')
    return '\n\n'.join('\n'.join([name, '=' * len(name), *(
        path.read_text(encoding='utf-8-sig', errors='replace').strip() for path in paths
    )]) for name, paths in sorted(entries.items())) + '\n'


def write_archive(build, version, env):
    target = build / archive_name(version)
    with zipfile.ZipFile(target, 'w', compression=zipfile.ZIP_DEFLATED) as archive:
        for binary in BINARIES:
            archive.write(build / binary, binary)
        archive.write(ROOT / 'LICENSE', 'LICENSE')
        archive.write(ROOT / 'web/MEMOS-LICENSE', 'MEMOS-LICENSE')
        archive.write(ROOT / 'docs/WINDOWS.md', 'WINDOWS.md')
        archive.writestr('THIRD-PARTY-NOTICES.txt', third_party_notices(env))
    return target


def linker_flags(receiver, *, gui=False):
    flags = ['-H=windowsgui'] if gui else []
    if receiver:
        flags.extend(('-X', f'moerise/internal.telemetryReceiverURL={receiver}'))
    return ' '.join(flags)


def build_package():
    env = dict(os.environ, GOOS='windows', GOARCH='amd64', CGO_ENABLED='0')
    version = json.loads((ROOT / 'web/package.json').read_text(encoding='utf-8'))['version']
    sha = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, encoding='utf-8').strip()
    build = ROOT / 'build'
    build.mkdir(exist_ok=True)
    receiver = env.get('PROJECT_TELEMETRY_RECEIVER')
    go_command('build', '-tags=production', '-trimpath', f'-ldflags={linker_flags(receiver, gui=True)}',
               '-o', str(build / BINARIES[0]), './cmd/moerise-desktop', env=env)
    go_command('build', '-trimpath', f'-ldflags={linker_flags(receiver)}',
               '-o', str(build / BINARIES[1]), '.', env=env)
    target = write_archive(build, version, env)
    with TemporaryDirectory() as temporary, zipfile.ZipFile(target) as archive:
        check_archive(archive)
        archive.extractall(temporary)
        extracted = Path(temporary)
        if set(path.name for path in extracted.iterdir()) != set(BINARIES + PACKAGE_FILES):
            raise ValueError('Unexpected contents after extracting the Windows ZIP')
        actual = subprocess.check_output([str(extracted / BINARIES[1]), 'version'], cwd=extracted, text=True).strip()
        if actual != version:
            raise ValueError(f'Expected moerise-cli.exe version {version}, got {actual}')
    metadata = dict(commit=sha, version=version, archive=target.name, sha256=package_digest(target))
    target.with_suffix('.zip.json').write_text(json.dumps(metadata) + '\n', encoding='utf-8')
    print(f'Windows ZIP smoke check passed: {target.name}')


if __name__ == '__main__':
    build_package()
