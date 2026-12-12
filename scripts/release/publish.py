"""Publish packages and registry digests from a verified main run."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
import tarfile
from time import sleep
from urllib.parse import urlencode
from zipfile import BadZipFile

from windows_package import verify_artifact

ARCHES = ('amd64', 'arm64')
ASSET_UPLOAD_ATTEMPTS = 4


def output(*args, stderr=None):
    return subprocess.check_output(args, text=True, stderr=stderr).strip()


def checksum(path):
    with path.open('rb') as file:
        return hashlib.file_digest(file, 'sha256').hexdigest()


def version(value):
    if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+', value):
        raise SystemExit(f'Invalid release version: {value}')
    return value


def linux_release(root, repo):
    value = version((root / 'linux-amd64/version-amd64.txt').read_text().strip())
    if (root / 'linux-arm64/version-arm64.txt').read_text().strip() != value:
        raise SystemExit('Linux package versions differ')
    files = [root / f'linux-{arch}/moerise_{value}_linux_{arch}.tar.gz' for arch in ARCHES]
    image = f'ghcr.io/{repo.lower()}'
    refs = []
    for arch in ARCHES:
        path = root / f'linux-{arch}/core-{arch}.txt'
        if not path.is_file():
            path = root / f'image-core-{arch}/core-{arch}.txt'
        refs.append(path.read_text().strip())
    if any(not re.fullmatch(re.escape(image) + r'@sha256:[0-9a-f]{64}', ref) for ref in refs):
        raise SystemExit(f'Invalid image digest for {image}')
    return f'v{value}', files, {f'{image}:{value}': refs}, None


def source_has_macos(sha):
    return subprocess.run(['git', 'cat-file', '-e', f'{sha}:.github/workflows/macos-release.yml'],
                          stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL).returncode == 0


def macos_release(root, sha, value):
    artifact = root / 'macos-cli'
    try:
        if (artifact / 'version-darwin.txt').read_text().strip() != value:
            raise ValueError('macOS package version does not match the source version')
        if (artifact / 'commit-darwin.txt').read_text().strip() != sha:
            raise ValueError('macOS package commit does not match the source commit')
        files = []
        for arch in ARCHES:
            name = f'moerise_{value}_darwin_{arch}'
            archive = artifact / f'{name}.tar.gz'
            with tarfile.open(archive, 'r:gz') as package:
                expected = {f'{name}/{path}' for path in
                            ('moerise', 'config.example.json', '.env.example', 'LICENSE', 'MEMOS-LICENSE', 'docs/OPERATIONS.md')}
                members = [member for member in package if not member.isdir()]
                if set(member.name for member in members) != expected or len(members) != len(expected) or any(
                        not member.isfile() or member.size == 0 for member in members):
                    raise ValueError(f'Unexpected or empty files in {archive.name}')
                binary = package.getmember(f'{name}/moerise')
                if not binary.mode & 0o111:
                    raise ValueError(f'Missing execute permission in {archive.name}')
            files.append(archive)
        return files
    except (OSError, ValueError, tarfile.TarError) as error:
        raise SystemExit(f'Invalid macOS release artifact: {error}') from error


def previous_release_tag(sha, tag):
    tags = output('git', 'tag', '--merged', sha, '--sort=-v:refname').splitlines()
    for candidate in tags:
        if candidate != tag and re.fullmatch(r'v[0-9]+\.[0-9]+\.[0-9]+', candidate):
            return candidate
    return None


def release_notes(repo, sha, tag):
    previous = previous_release_tag(sha, tag)
    rev = f'{previous}..{sha}' if previous else sha
    args = ['git', 'log', '--first-parent', '--format=%s']
    if not previous:
        args.extend(['-n', '20'])
    args.append(rev)
    subjects = [re.sub(r'\s*\(#\d+\)$', '', line.strip()) for line in output(*args).splitlines() if line.strip()]
    lines = [f'- {subject}' for subject in subjects]
    if previous:
        if lines:
            lines.append('')
        lines.append(f'完整提交对比：https://github.com/{repo}/compare/{previous}...{tag}')
    return '\n'.join(lines) or f'Moerise {tag}'


def android_release(root, sha):
    artifact = root / 'android/android-release'
    manifests = list(artifact.glob('*/moerise-android-*.apk.json'))
    if len(manifests) != 1:
        raise SystemExit(f'Expected one Android APK metadata file under {artifact}, found {len(manifests)}')
    metadata, = manifests
    info = json.loads(metadata.read_text())
    value = version(info['version_name'])
    base = f'moerise-android-v{value}'
    apk, digest_file, expected_metadata, notices = (
        metadata.with_name(base + suffix) for suffix in ('.apk', '.apk.sha256', '.apk.json', '-notices.zip')
    )
    guide = metadata.with_name('INSTALL.md')
    for path in [apk, digest_file, expected_metadata, notices, guide, metadata.with_name('mapping.txt')]:
        if not path.is_file() or not path.stat().st_size:
            raise SystemExit(f'Missing or empty Android release file: {path}')
    digest = checksum(apk)
    properties = output('git', 'show', f'{sha}:mobile/gradle.properties')
    min_sdk, = re.findall(r'^moerise\.minSdk=(\d+)$', properties, re.M)
    expected_info = dict(commit=sha, sha256=digest, apk=apk.name, min_sdk=int(min_sdk))
    code = info.get('version_code')
    if type(code) is not int or code <= 0:
        raise SystemExit('Android APK version_code must be a positive integer')
    if info.get('signed') is not True or any(info.get(key) != expected for key, expected in expected_info.items()):
        raise SystemExit('Android APK metadata does not match the signed package and source commit')
    if digest_file.read_text().split() != [digest, apk.name]:
        raise SystemExit('Android APK checksum file does not match the package')
    return f'android-v{value}', [apk], {}, guide


def release_package(root, repo, sha, component):
    if component == 'android':
        return android_release(root, sha)
    tag, files, images, notes = linux_release(root, repo)
    if component == 'both':
        android_tag, android_files, _, _ = android_release(root, sha)
        if android_tag != f'android-{tag}':
            raise SystemExit(f'Linux and Android versions differ: {tag}, {android_tag}')
    value = tag.removeprefix('v')
    windows_version = version(json.loads(output('git', 'show', f'{sha}:web/package.json'))['version'])
    if windows_version != value:
        raise SystemExit(f'Linux package and source Web versions differ: {value}, {windows_version}')
    try:
        archive, digest = verify_artifact(root, sha, windows_version)
    except (OSError, ValueError, BadZipFile) as error:
        raise SystemExit(f'Invalid Windows release artifact: {error}') from error
    digest_file = archive.with_suffix('.zip.sha256')
    digest_file.write_bytes(f'{digest}  {archive.name}\n'.encode('ascii'))
    files.extend((archive, digest_file))
    if source_has_macos(sha):
        files.extend(macos_release(root, sha, value))
    if component == 'both':
        files.extend(android_files)
    return tag, files, images, notes


def retryable_asset_request(error):
    detail = (error.stderr or '').strip()
    status = re.match(r'HTTP/\S+ (\d{3})\b', error.stdout or '') or re.search(r'\bHTTP (\d{3})\b', detail)
    if status:
        return status[1].startswith(('2', '5'))
    return detail.startswith(('Get "', 'Post "', 'error connecting to ')) or detail in ('EOF', 'unexpected EOF')


def release_assets(release_path, *, attempts=1):
    for attempt in range(1, attempts + 1):
        try:
            records = output('gh', 'api', '--paginate', f'{release_path}/assets', '--jq', '.[] | @json',
                             stderr=subprocess.PIPE)
            return {asset['name']: asset for asset in map(json.loads, records.splitlines())}
        except subprocess.CalledProcessError as error:
            if attempt == attempts or not retryable_asset_request(error):
                raise SystemExit(f'Could not list assets for {release_path}: {error.stderr.strip() or error}') from error
            sleep(0.2)


def asset_digest(repo, asset):
    if asset.get('state') == 'starter':
        return None
    if digest := asset.get('digest'):
        return digest
    endpoint = f"repos/{repo}/releases/assets/{asset['id']}"
    with subprocess.Popen(['gh', 'api', '-H', 'Accept: application/octet-stream', endpoint],
                          stdout=subprocess.PIPE) as download:
        digest = 'sha256:' + hashlib.file_digest(download.stdout, 'sha256').hexdigest()
        if download.wait():
            raise SystemExit(f"Could not verify {asset['name']}")
    return digest


def asset_digests(repo, assets):
    return {name: asset_digest(repo, asset) for name, asset in assets.items()}


def delete_asset(repo, asset):
    output('gh', 'api', '--method', 'DELETE', f"repos/{repo}/releases/assets/{asset['id']}")


def upload_asset(repo, release_path, upload_url, file, digest):
    query = urlencode({'name': file.name})
    for attempt in range(1, ASSET_UPLOAD_ATTEMPTS + 1):
        try:
            output('gh', 'api', '--method', 'POST', f'{upload_url}?{query}',
                   '-H', 'Content-Type: application/octet-stream', '--input', str(file),
                   '--silent', '--include', stderr=subprocess.PIPE)
            return
        except subprocess.CalledProcessError as error:
            if retryable_asset_request(error):
                sleep(0.2)
                asset = release_assets(release_path, attempts=ASSET_UPLOAD_ATTEMPTS).get(file.name)
                if asset and asset_digest(repo, asset) == digest:
                    return
                if attempt < ASSET_UPLOAD_ATTEMPTS:
                    if not asset:
                        continue
                    if asset.get('state') == 'starter':
                        delete_asset(repo, asset)
                        continue
            raise SystemExit(f'Could not upload {file.name}: {error.stderr.strip() or error}') from error


def tag_target(tag):
    ref = f'refs/tags/{tag}'
    ref_lines = output('git', 'ls-remote', '--tags', 'origin', ref, ref + '^{}').splitlines()
    targets = {name: commit for commit, name in (line.split('\t') for line in ref_lines)}
    return targets.get(ref + '^{}', targets.get(ref))


def prepare(repo, sha, tag, files):
    endpoint = f'repos/{repo}/releases'
    records = output('gh', 'api', '--paginate', endpoint, '--jq',
                     f'.[] | select(.tag_name == "{tag}") | @json').splitlines()
    if len(records) > 1:
        raise SystemExit(f'Multiple releases use {tag}')
    release = json.loads(records[0]) if records else None
    target = tag_target(tag)
    if target and target != sha:
        raise SystemExit(f'{tag} already points to {target}')
    if release and release['draft']:
        draft_target = release['target_commitish']
        if draft_target != sha:
            resolved = output('gh', 'api', f'repos/{repo}/commits/{draft_target}', '--jq', '.sha')
            if resolved != sha:
                raise SystemExit(f'Draft {tag} targets {draft_target}, expected {sha}')
    digests = {file.name: 'sha256:' + checksum(file) for file in files}
    assets = {}
    if release:
        release_path = f"{endpoint}/{release['id']}"
        if release['draft']:
            assets = release_assets(release_path)
        elif target != sha or asset_digests(repo, release_assets(release_path)) != digests:
            raise SystemExit(f'{tag} is already published with different packages')
    if assets.keys() - digests.keys():
        raise SystemExit(f'{tag} contains assets outside the verified release')
    return release, digests, assets


def upload(repo, sha, tag, files, notes_file, release, digests, assets):
    android = tag.startswith('android-')
    endpoint = f'repos/{repo}/releases'
    created = release is None
    if created:
        title = f'Moerise Android {tag.removeprefix("android-v")}' if android else f'Moerise {tag}'
        body = ['-F', f'body=@{notes_file}'] if notes_file else ['-f', f'body={release_notes(repo, sha, tag)}']
        release = json.loads(output('gh', 'api', '--method', 'POST', endpoint, '-F', 'draft=true',
                                    '-f', f'tag_name={tag}', '-f', f'target_commitish={sha}',
                                    '-f', f'name={title}', *body))
    release_path = f"{endpoint}/{release['id']}"
    if created:
        assets = release_assets(release_path)
        if assets.keys() - digests.keys():
            raise SystemExit(f'{tag} contains assets outside the verified release')
    upload_url = release['upload_url'].split('{', 1)[0]
    for file in files:
        asset = assets.get(file.name)
        if asset:
            if asset_digest(repo, asset) == digests[file.name]:
                continue
            delete_asset(repo, asset)
        upload_asset(repo, release_path, upload_url, file, digests[file.name])
    confirmed = json.loads(output('gh', 'api', release_path))
    if (not confirmed['draft'] or confirmed['tag_name'] != tag
            or asset_digests(repo, release_assets(release_path)) != digests):
        raise SystemExit(f'Draft assets changed while preparing {tag}')
    return release_path, android


def promote_image(tag, refs):
    inspected = subprocess.run(['docker', 'buildx', 'imagetools', 'inspect', tag, '--raw'],
                               capture_output=True, text=True)
    if inspected.returncode == 0:
        actual = {item['digest'] for item in json.loads(inspected.stdout).get('manifests', [])}
        if actual != {ref.split('@')[1] for ref in refs}:
            raise SystemExit(f'{tag} is already published with different image digests')
        return
    if not re.search(r'not found|manifest unknown', inspected.stderr, re.I):
        raise SystemExit(inspected.stderr.strip())
    subprocess.run(['docker', 'buildx', 'imagetools', 'create', '--tag', tag, *refs], check=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path)
    parser.add_argument('sha')
    parser.add_argument('component', choices=['core-web', 'android', 'both'])
    parser.add_argument('--notes-file', type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument('--dry-run', action='store_true')
    mode.add_argument('--verify-only', action='store_true')
    args = parser.parse_args()
    repo = os.environ.get('GH_REPO') or os.environ.get('GITHUB_REPOSITORY')
    if not repo and (not args.verify_only or args.component != 'android'):
        parser.error('Set GH_REPO or GITHUB_REPOSITORY')
    tag, files, images, notes_file = release_package(args.root, repo, args.sha, args.component)
    notes_file = args.notes_file or notes_file
    required = files + ([notes_file] if notes_file else [])
    if any(not path.is_file() or not path.stat().st_size for path in required):
        raise SystemExit(f'Incomplete release files for {tag}')
    if args.verify_only:
        return
    release, digests, assets = prepare(repo, args.sha, tag, files)
    print(f'{tag} from {args.sha}', flush=True)
    if args.dry_run or (release and not release['draft']):
        return
    endpoint, android = upload(repo, args.sha, tag, files, notes_file, release, digests, assets)
    for image, refs in images.items():
        promote_image(image, refs)
    target = tag_target(tag)
    if not target:
        output('gh', 'api', '--method', 'POST', f'repos/{repo}/git/refs',
               '-f', f'ref=refs/tags/{tag}', '-f', f'sha={args.sha}')
    elif target != args.sha:
        raise SystemExit(f'{tag} already points to {target}')
    published = json.loads(output('gh', 'api', '--method', 'PATCH', endpoint, '-F', 'draft=false',
                                  '-f', f'target_commitish={args.sha}',
                                  '-f', f'make_latest={str(not android).lower()}'))
    print(published['html_url'], flush=True)


if __name__ == '__main__':
    main()
