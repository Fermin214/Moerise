from io import BytesIO
from pathlib import Path
import subprocess
import tarfile
from tempfile import TemporaryDirectory
import unittest


ROOT = Path(__file__).resolve().parents[2]
LICENSES = (
    'LICENSE',
    'MEMOS-LICENSE',
    'THIRD-PARTY-NOTICES.md',
    'third-party-licenses/Go/LICENSE',
    'third-party-licenses/Go/modules/modernc.org/sqlite/LICENSE',
    'third-party-licenses/Go/modules/github.com/modelcontextprotocol/go-sdk/LICENSE',
)


class CoreNoticesTests(unittest.TestCase):
    def test_linux_archive_requires_third_party_notices_and_key_licenses(self):
        with TemporaryDirectory() as directory:
            name = 'moerise_0.5.2_linux_amd64'
            package = Path(directory) / f'{name}.tar.gz'
            for missing in (None, *LICENSES):
                with self.subTest(missing=missing):
                    with tarfile.open(package, 'w:gz') as archive:
                        for path in LICENSES:
                            if path != missing:
                                file = tarfile.TarInfo(f'{name}/{path}')
                                file.size = 1
                                archive.addfile(file, BytesIO(b'x'))
                    result = subprocess.run(
                        ['bash', 'scripts/release/smoke-core.sh', '--archive', str(package)],
                        cwd=ROOT, capture_output=True, text=True,
                    )
                    if missing:
                        self.assertEqual(result.returncode, 1)
                        self.assertIn(missing, result.stderr)
                    else:
                        self.assertEqual(result.returncode, 0, result.stderr)
