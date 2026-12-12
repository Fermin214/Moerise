from io import BytesIO
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tarfile
from tempfile import TemporaryDirectory
import unittest
from unittest.mock import call, patch
from zipfile import ZipFile

import publish
from publish_source import release_sha
from windows_package import ARTIFACT, BINARIES, PACKAGE_FILES, archive_name, linker_flags


SHA = 'a' * 40
REPO = 'owner/project'
RUN = '123'
ROOT = Path(__file__).resolve().parents[2]
RELEASES = f'repos/{REPO}/releases'
RELEASE_PATH = f'{RELEASES}/99'
UPLOAD_URL = f'https://uploads.github.com/{RELEASE_PATH}/assets'
LIST_ASSETS = call('gh', 'api', '--paginate', f'{RELEASE_PATH}/assets', '--jq', '.[] | @json', stderr=subprocess.PIPE)


def write_android_artifact(root, sha, version='0.2.0'):
    apk_dir = root / 'android/android-release' / f'v{version}-code123-{sha[:7]}'
    apk_dir.mkdir(parents=True)
    apk = apk_dir / f'moerise-android-v{version}.apk'
    apk.write_bytes(b'APK')
    digest = publish.checksum(apk)
    apk.with_suffix('.apk.sha256').write_text(f'{digest}  {apk.name}\n')
    properties = publish.output('git', '-C', str(ROOT), 'show', f'{sha}:mobile/gradle.properties')
    min_sdk = int(re.search(r'^moerise\.minSdk=(\d+)$', properties, re.M)[1])
    metadata = apk.with_suffix('.apk.json')
    info = dict(version_name=version, signed=True, commit=sha, min_sdk=min_sdk,
                version_code=123, sha256=digest, apk=apk.name)
    metadata.write_text(json.dumps(info))
    for name in (f'{apk.stem}-notices.zip', 'INSTALL.md', 'mapping.txt'):
        (apk_dir / name).write_bytes(name.encode())
    return metadata, info


def write_core_artifacts(root, sha, version):
    for arch in publish.ARCHES:
        artifact = root / f'linux-{arch}'
        artifact.mkdir(exist_ok=True)
        (artifact / f'version-{arch}.txt').write_text(version)
        (artifact / f'moerise_{version}_linux_{arch}.tar.gz').write_bytes(arch.encode())
        (artifact / f'core-{arch}.txt').write_text(f'ghcr.io/{REPO}@sha256:' + 'a' * 64)
    if publish.source_has_macos(sha):
        return write_macos_artifacts(root, sha, version)
    return []


def write_macos_artifacts(root, sha, version):
    artifact = root / 'macos-cli'
    artifact.mkdir(exist_ok=True)
    (artifact / 'version-darwin.txt').write_text(version)
    (artifact / 'commit-darwin.txt').write_text(sha)
    archives = []
    for arch in publish.ARCHES:
        name = f'moerise_{version}_darwin_{arch}'
        archive = artifact / f'{name}.tar.gz'
        with tarfile.open(archive, 'w:gz') as package:
            for file in ('moerise', 'config.example.json', '.env.example', 'LICENSE', 'MEMOS-LICENSE', 'docs/OPERATIONS.md'):
                contents = file.encode()
                entry = tarfile.TarInfo(f'{name}/{file}')
                entry.size = len(contents)
                entry.mode = 0o755 if file == 'moerise' else 0o644
                package.addfile(entry, BytesIO(contents))
        archives.append(archive)
    return archives


def source_web_version(sha):
    return json.loads(publish.output('git', '-C', str(ROOT), 'show', f'{sha}:web/package.json'))['version']


def write_windows_artifact(root, sha, version):
    folder = root / ARTIFACT
    folder.mkdir(exist_ok=True)
    archive = folder / archive_name(version)
    metadata = archive.with_suffix('.zip.json')
    with ZipFile(archive, 'w') as zipped:
        for binary in BINARIES:
            zipped.writestr(binary, f'MZ {binary}')
        for file in PACKAGE_FILES:
            zipped.writestr(file, file if file != 'THIRD-PARTY-NOTICES.txt' else
                           'github.com/wailsapp/wails/v3 v3.1.0\n'
                           'github.com/wailsapp/go-webview2\n@codemirror/view')
    metadata.write_text(json.dumps(dict(commit=sha, version=version, archive=archive.name,
                                        sha256=publish.checksum(archive))))
    return archive, metadata


def verify_release(root, sha, component):
    return subprocess.run(
        [sys.executable, '-B', str(ROOT / 'scripts/release/publish.py'), str(root), sha, component, '--verify-only'],
        cwd=ROOT, env=dict(os.environ, GH_REPO=REPO), capture_output=True, text=True,
    )


class WindowsPackageTests(unittest.TestCase):
    def test_telemetry_linker_flags_keep_the_gui_subsystem(self):
        receiver = 'https://telemetry.example/receive'
        telemetry = f'-X moerise/internal.telemetryReceiverURL={receiver}'
        self.assertEqual(linker_flags(receiver, gui=True), f'-H=windowsgui {telemetry}')
        self.assertEqual(linker_flags(receiver), telemetry)
        self.assertEqual(linker_flags('', gui=True), '-H=windowsgui')
        self.assertEqual(linker_flags(None), '')


class PublishTests(unittest.TestCase):
    def test_only_successful_main_push_run_can_supply_packages(self):
        run = dict(id=123, workflow_id=45, head_repository={'full_name': REPO},
                   head_branch='main', event='push', status='completed', conclusion='success', head_sha=SHA)
        self.assertEqual(release_sha(run, REPO, '45', RUN), SHA)
        for changes in ({'conclusion': 'cancelled'}, {'conclusion': 'failure'}, {'status': 'in_progress'},
                        {'event': 'pull_request'}, {'head_branch': 'topic'}, {'head_repository': {'full_name': 'fork/project'}},
                        {'workflow_id': 56}, {'id': 124}):
            with self.subTest(changes=changes), self.assertRaises(SystemExit):
                release_sha(run | changes, REPO, '45', RUN)

    def test_verify_only_requires_downloaded_android_artifact_layout(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            sha = publish.output('git', '-C', str(ROOT), 'rev-parse', 'HEAD')
            version = source_web_version(sha)
            metadata, _ = write_android_artifact(root, sha, version)
            write_core_artifacts(root, sha, version)
            _, android_files, _, _ = publish.release_package(root, REPO, sha, 'android')
            self.assertEqual(android_files, [metadata.with_suffix('')])
            write_windows_artifact(root, sha, version)
            for component in ('android', 'both'):
                with self.subTest(component=component):
                    result = verify_release(root, sha, component)
                    self.assertEqual(result.returncode, 0, result.stderr)
                    for asset in sorted(metadata.parent.iterdir()):
                        with self.subTest(missing=asset.name):
                            moved = asset.rename(root / asset.name)
                            try:
                                result = verify_release(root, sha, component)
                                self.assertEqual(result.returncode, 1, result.stderr)
                                expected = 'Android APK metadata file' if asset == metadata else asset.name
                                self.assertIn(expected, result.stderr)
                            finally:
                                moved.rename(asset)
                    shallow = metadata.parent.rename(root / 'android' / metadata.parent.name)
                    try:
                        result = verify_release(root, sha, component)
                        self.assertEqual(result.returncode, 1, result.stderr)
                        self.assertIn('Android APK metadata file', result.stderr)
                    finally:
                        shallow.rename(metadata.parent)

    def test_core_release_requires_same_commit_windows_zip_and_notices(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            sha = publish.output('git', '-C', str(ROOT), 'rev-parse', 'HEAD')
            version = source_web_version(sha)
            write_core_artifacts(root, sha, version)
            with self.assertRaisesRegex(SystemExit, 'Invalid Windows release artifact'):
                publish.release_package(root, REPO, sha, 'core-web')
            archive, metadata = write_windows_artifact(root, sha, version)
            result = verify_release(root, sha, 'core-web')
            self.assertEqual(result.returncode, 0, result.stderr)
            _, assets, _, _ = publish.release_package(root, REPO, sha, 'core-web')
            sidecar = archive.with_suffix('.zip.sha256')
            self.assertIn(sidecar, assets)
            self.assertEqual(sidecar.read_bytes(), f'{publish.checksum(archive)}  {archive.name}\n'.encode('ascii'))
            record = json.loads(metadata.read_text())
            for changes in ({'commit': 'b' * 40}, {'sha256': '0' * 64}, {'version': '0.0.0'},
                            {'archive': 'unverified.zip'}):
                with self.subTest(changes=changes):
                    metadata.write_text(json.dumps(record | changes))
                    with self.assertRaisesRegex(SystemExit, 'metadata does not match'):
                        publish.release_package(root, REPO, sha, 'core-web')
            with ZipFile(archive, 'a') as zipped:
                zipped.writestr('moerise.exe', 'MZ duplicate')
            metadata.write_text(json.dumps(record | {'sha256': publish.checksum(archive)}))
            with self.assertRaisesRegex(SystemExit, 'duplicate names'):
                publish.release_package(root, REPO, sha, 'core-web')
            archive, metadata = write_windows_artifact(root, sha, version)
            with ZipFile(archive, 'w') as zipped:
                zipped.writestr('Moerise.exe', 'MZ')
            metadata.write_text(json.dumps(record | {'sha256': publish.checksum(archive)}))
            with self.assertRaisesRegex(SystemExit, 'missing required files'):
                publish.release_package(root, REPO, sha, 'core-web')

    def test_macos_release_requires_same_commit_and_both_complete_archives(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            version = '0.7.0'
            archives = write_macos_artifacts(root, SHA, version)
            self.assertEqual(publish.macos_release(root, SHA, version), archives)
            with self.assertRaisesRegex(SystemExit, 'commit does not match'):
                publish.macos_release(root, 'b' * 40, version)
            with self.assertRaisesRegex(SystemExit, 'version does not match'):
                publish.macos_release(root, SHA, '0.6.2')
            archives[-1].unlink()
            with self.assertRaisesRegex(SystemExit, 'Invalid macOS release artifact'):
                publish.macos_release(root, SHA, version)
            with tarfile.open(archives[-1], 'w:gz'):
                pass
            with self.assertRaisesRegex(SystemExit, 'Unexpected or empty files'):
                publish.macos_release(root, SHA, version)

    def test_signed_android_metadata_must_match_package(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            sha = publish.output('git', '-C', str(ROOT), 'rev-parse', 'HEAD')
            metadata, info = write_android_artifact(root, sha)
            for changes in (
                {'min_sdk': info['min_sdk'] + 1}, {'signed': False}, {'signed': 1},
                {'commit': 'b' * 40}, {'sha256': '0' * 64}, {'apk': 'other.apk'},
                {'version_code': 0}, {'version_code': -1}, {'version_code': True},
                {'version_code': '123'}, {'version_code': 123.0},
            ):
                with self.subTest(changes=changes), self.assertRaises(SystemExit):
                    metadata.write_text(json.dumps(info | changes))
                    publish.android_release(root, sha)
            metadata.write_text(json.dumps(info))
            metadata.with_suffix('.sha256').write_text('wrong checksum')
            with self.assertRaisesRegex(SystemExit, 'checksum file'):
                publish.android_release(root, sha)

    def test_reject_existing_version_on_another_commit_before_upload(self):
        tag = 'android-v0.1.0'
        old = 'b' * 40
        for draft in (True, False):
            release = json.dumps(dict(id=99, draft=draft, target_commitish=old, assets=[]))
            for tag_exists in (True, False):
                tag_output = f'{old}\trefs/tags/{tag}' if tag_exists else ''
                with self.subTest(draft=draft, tag_exists=tag_exists), self.assertRaises(SystemExit), \
                        patch.object(publish, 'output', side_effect=[release, tag_output, old]):
                    publish.prepare(REPO, SHA, tag, [])
        with patch.object(publish, 'output', side_effect=['', f'{old}\trefs/tags/{tag}']), self.assertRaises(SystemExit):
            publish.prepare(REPO, SHA, tag, [])

    def test_joint_release_prepares_one_tag_with_both_platforms(self):
        with TemporaryDirectory() as directory:
            root = Path(directory)
            sha = publish.output('git', '-C', str(ROOT), 'rev-parse', 'HEAD')
            version = source_web_version(sha)
            metadata, _ = write_android_artifact(root, sha, version)
            archive, _ = write_windows_artifact(root, sha, version)
            with patch.dict('os.environ', GH_REPO=REPO), \
                    patch('sys.argv', ['publish.py', directory, sha, 'both', '--dry-run']), \
                    patch.object(publish, 'prepare', return_value=(None, {}, {})) as prepare:
                write_core_artifacts(root, sha, '0.1.0')
                with self.assertRaisesRegex(SystemExit, 'versions differ'):
                    publish.main()
                prepare.assert_not_called()
                macos = write_core_artifacts(root, sha, version)
                publish.main()
                prepare.assert_called_once_with(REPO, sha, f'v{version}', [
                    root / f'linux-amd64/moerise_{version}_linux_amd64.tar.gz',
                    root / f'linux-arm64/moerise_{version}_linux_arm64.tar.gz', archive, archive.with_suffix('.zip.sha256'),
                    *macos, metadata.with_suffix('')])

    def test_release_notes_skip_author_attribution_and_pr_suffix(self):
        tags = '\n'.join(['v0.3.0', 'android-v0.1.0', 'v0.2.0', 'v0.1.2'])
        log = '\n'.join([
            '修复 Android 离线发现 (#22)',
            '内嵌 Web 与统一通知渠道 (#20)',
        ])
        with patch.object(publish, 'output', side_effect=[tags, log]):
            notes = publish.release_notes(REPO, SHA, 'v0.3.0')
        self.assertNotIn('by @', notes)
        self.assertEqual(
            notes,
            '- 修复 Android 离线发现\n'
            '- 内嵌 Web 与统一通知渠道\n\n'
            f'完整提交对比：https://github.com/{REPO}/compare/v0.2.0...v0.3.0',
        )

    def test_upload_uses_created_draft_when_tag_lookup_cannot_see_it(self):
        tag = 'v0.3.0'
        draft = json.dumps(dict(id=99, draft=True, tag_name=tag, upload_url=UPLOAD_URL + '{?name,label}'))
        with TemporaryDirectory() as directory:
            package = Path(directory) / 'moerise_0.3.0_linux_amd64.tar.gz'
            package.write_bytes(b'package')
            asset = json.dumps(dict(id=101, name=package.name, digest='sha256:' + publish.checksum(package)))
            with patch.object(publish, 'release_notes', return_value='- 变更说明'), \
                    patch.object(publish, 'output', side_effect=['', '', draft, '', asset, draft, asset]) as output:
                release, digests, assets = publish.prepare(REPO, SHA, tag, [package])
                self.assertIsNone(release)
                self.assertEqual(
                    publish.upload(REPO, SHA, tag, [package], None, release, digests, assets),
                    (RELEASE_PATH, False),
                )
            self.assertEqual(output.call_args_list, [
                call('gh', 'api', '--paginate', RELEASES, '--jq', f'.[] | select(.tag_name == "{tag}") | @json'),
                call('git', 'ls-remote', '--tags', 'origin', f'refs/tags/{tag}', f'refs/tags/{tag}^{{}}'),
                call('gh', 'api', '--method', 'POST', RELEASES, '-F', 'draft=true',
                     '-f', f'tag_name={tag}', '-f', f'target_commitish={SHA}',
                     '-f', f'name=Moerise {tag}', '-f', 'body=- 变更说明'),
                LIST_ASSETS,
                call('gh', 'api', '--method', 'POST', f'{UPLOAD_URL}?name={package.name}',
                     '-H', 'Content-Type: application/octet-stream', '--input', str(package),
                     '--silent', '--include', stderr=subprocess.PIPE),
                call('gh', 'api', RELEASE_PATH),
                LIST_ASSETS,
            ])

    def test_resume_skips_matching_asset_and_replaces_mismatched_asset(self):
        tag = 'v0.3.0'
        draft = json.dumps(dict(id=99, draft=True, tag_name=tag, target_commitish=SHA,
                                upload_url=UPLOAD_URL + '{?name,label}', assets=[]))
        with TemporaryDirectory() as directory:
            same, changed = (Path(directory) / f'moerise_0.3.0_linux_{arch}.tar.gz' for arch in publish.ARCHES)
            same.write_bytes(b'unchanged')
            changed.write_bytes(b'updated')
            same_asset = dict(id=101, name=same.name, digest='sha256:' + publish.checksum(same))
            old_asset = dict(id=102, name=changed.name, digest='sha256:' + '0' * 64)
            new_asset = dict(id=103, name=changed.name, digest='sha256:' + publish.checksum(changed))
            before = '\n'.join(map(json.dumps, (same_asset, old_asset)))
            after = '\n'.join(map(json.dumps, (same_asset, new_asset)))
            with patch.object(publish, 'output', side_effect=[draft, '', before, '', '', draft, after]) as output:
                release, digests, assets = publish.prepare(REPO, SHA, tag, [same, changed])
                self.assertEqual(
                    publish.upload(REPO, SHA, tag, [same, changed], None, release, digests, assets),
                    (RELEASE_PATH, False),
                )
            self.assertEqual(output.call_args_list[2:], [
                LIST_ASSETS,
                call('gh', 'api', '--method', 'DELETE', f'{RELEASES}/assets/102'),
                call('gh', 'api', '--method', 'POST', f'{UPLOAD_URL}?name={changed.name}',
                     '-H', 'Content-Type: application/octet-stream', '--input', str(changed),
                     '--silent', '--include', stderr=subprocess.PIPE),
                call('gh', 'api', RELEASE_PATH),
                LIST_ASSETS,
            ])

    def test_upload_recovers_from_transient_error_after_replacing_asset(self):
        tag = 'v0.3.0'
        release = dict(id=99, draft=True, tag_name=tag, upload_url=UPLOAD_URL + '{?name,label}')
        with TemporaryDirectory() as directory:
            package = Path(directory) / 'moerise_0.3.0_linux_amd64.tar.gz'
            package.write_bytes(b'updated')
            digest = 'sha256:' + publish.checksum(package)
            old_asset = dict(id=101, name=package.name, digest='sha256:' + '0' * 64)
            starter = dict(id=102, name=package.name, state='starter')
            uploaded = dict(id=103, name=package.name, digest=digest)
            post = call('gh', 'api', '--method', 'POST', f'{UPLOAD_URL}?name={package.name}',
                        '-H', 'Content-Type: application/octet-stream', '--input', str(package),
                        '--silent', '--include', stderr=subprocess.PIPE)
            delete_starter = call('gh', 'api', '--method', 'DELETE', f'{RELEASES}/assets/102')
            bad_gateway = subprocess.CalledProcessError(
                1, post.args, output='HTTP/2.0 502 Bad Gateway\n\n', stderr='gh: HTTP 502\n',
            )
            lost_response = subprocess.CalledProcessError(
                1, post.args, output='', stderr=f'Post "{UPLOAD_URL}": EOF\n',
            )
            lost_query = subprocess.CalledProcessError(
                1, LIST_ASSETS.args, stderr=f'Get "https://api.github.com/{RELEASE_PATH}/assets": EOF\n',
            )
            truncated_response = subprocess.CalledProcessError(
                1, post.args, output='HTTP/2.0 201 Created\n\n', stderr='unexpected EOF\n',
            )
            for error, query_errors, current, recovery_calls in (
                (bad_gateway, [], json.dumps(starter), [delete_starter, post]),
                (bad_gateway, [], '', [post]),
                (lost_response, [], json.dumps(uploaded), []),
                (lost_response, [lost_query], '', [post]),
                (truncated_response, [], json.dumps(uploaded), []),
            ):
                with self.subTest(error=error.stderr, query_errors=len(query_errors), current=current), \
                        patch.object(publish, 'sleep'), \
                        patch.object(publish, 'output', side_effect=[
                            '', error, *query_errors, current, *([''] * len(recovery_calls)),
                            json.dumps(release), json.dumps(uploaded),
                        ]) as output:
                    result = publish.upload(
                        REPO, SHA, tag, [package], None, release, {package.name: digest}, {package.name: old_asset},
                    )
                    self.assertEqual(result, (RELEASE_PATH, False))
                    self.assertEqual(output.call_args_list, [
                        call('gh', 'api', '--method', 'DELETE', f'{RELEASES}/assets/101'),
                        post,
                        *([LIST_ASSETS] * len(query_errors)),
                        LIST_ASSETS,
                        *recovery_calls,
                        call('gh', 'api', RELEASE_PATH),
                        LIST_ASSETS,
                    ])
