#!/usr/bin/env python3
"""Host tests for the installer and sibling-process PTY transport."""
import os
from pathlib import Path
import shutil
import socket
import subprocess
import tarfile
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
INSTALLER = ROOT / 'manager/src/main/assets/comput_distro'
SOURCE = Path(__file__).with_name('distro.c')


class InstallerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.storage = self.base / 'storage'
        self.tools = self.base / 'tools'
        self.tools.mkdir()
        self.env = dict(os.environ, SHEVERY_DISTRO_STORAGE=str(self.storage),
                        SHEVERY_DISTRO_ARCH='aarch64', PATH=f'{self.tools}:{os.environ["PATH"]}')
        root = self.base / 'fixture'
        for folder in ['bin', 'usr/bin', 'etc/apt/apt.conf.d', 'dev', 'proc', 'sys', 'tmp', 'root']:
            (root / folder).mkdir(parents=True, exist_ok=True)
        (root / 'bin/bash').write_text('#!/bin/sh\n')
        (root / 'bin/bash').chmod(0o755)
        (root / 'etc/os-release').write_text('ID=ubuntu\n')
        for source, alias in [('perl', 'perl5.38.2'), ('gunzip', 'uncompress')]:
            original = root / 'usr/bin' / source
            original.write_text('#!/bin/sh\n# ' + source + '\n')
            original.chmod(0o755)
            os.link(original, root / 'usr/bin' / alias)
        image = self.base / 'fixture.tar.gz'
        with tarfile.open(image, 'w:gz') as tar:
            tar.add(root, arcname='.')
        self.env['FIXTURE'] = str(image)
        # Mock network only; SHA check success/failure is controlled explicitly.
        self.fake('curl', '''#!/bin/sh
while [ "$#" -gt 0 ]; do
  if [ "$1" = --output ]; then cp "$FIXTURE" "$2"; exit; fi
  shift
done
exit 1
''')
        self.fake('sha256sum', '#!/bin/sh\ncat >/dev/null\nexit "${CHECKSUM_EXIT:-0}"\n')

    def fake(self, name, script):
        p = self.tools / name
        p.write_text(script)
        p.chmod(0o755)

    def run_cli(self, *args):
        return subprocess.run(['sh', str(INSTALLER), *args], env=self.env,
                              text=True, capture_output=True, timeout=10)

    def test_install_is_atomic_and_idempotent(self):
        self.assertIn('available', self.run_cli('list').stdout)
        result = self.run_cli('install', 'ubuntu')
        self.assertEqual(0, result.returncode, result.stderr)
        self.assertIn('installed', self.run_cli('list').stdout)
        self.assertEqual('ID=ubuntu\n', (self.storage / 'ubuntu/etc/os-release').read_text())
        self.assertIn('already installed', self.run_cli('install', 'ubuntu').stdout)
        self.assertEqual(['ubuntu'], [p.name for p in self.storage.iterdir()])
        for source, alias in [('perl', 'perl5.38.2'), ('gunzip', 'uncompress')]:
            original = self.storage / 'ubuntu/usr/bin' / source
            copy = original.with_name(alias)
            self.assertEqual(original.read_bytes(), copy.read_bytes())
            self.assertTrue(os.access(copy, os.X_OK))
            self.assertNotEqual(original.stat().st_ino, copy.stat().st_ino)

    def test_checksum_failure_leaves_no_install(self):
        self.env['CHECKSUM_EXIT'] = '1'
        result = self.run_cli('install', 'ubuntu')
        self.assertNotEqual(0, result.returncode)
        self.assertIn('checksum mismatch', result.stderr)
        self.assertFalse((self.storage / 'ubuntu').exists())
        self.assertEqual([], list(self.storage.iterdir()))

    def test_refuses_missing_unsupported_and_unknown(self):
        self.assertNotEqual(0, self.run_cli('login', 'ubuntu').returncode)
        self.assertNotEqual(0, self.run_cli('install', 'debian').returncode)
        self.env['SHEVERY_DISTRO_ARCH'] = 'i686'
        self.assertNotEqual(0, self.run_cli('install', 'ubuntu').returncode)


class LauncherTests(unittest.TestCase):
    def test_no_bridge_is_not_success(self):
        with tempfile.TemporaryDirectory() as d:
            binary = Path(d) / 'distro'
            subprocess.run(['cc', '-std=c11', '-Wall', '-Wextra', '-Werror', '-O2',
                            str(SOURCE), '-o', str(binary)], check=True)
            env = dict(os.environ)
            env.pop('SHEVERY_DISTRO_SOCKET', None)
            self.assertNotEqual(0, subprocess.run([str(binary), 'login'], env=env,
                                                  capture_output=True).returncode)

    def test_sibling_launch_and_return_status(self):
        try:
            with socket.socket(socket.AF_UNIX):
                pass
        except PermissionError:
            self.skipTest('This execution environment blocks Unix sockets')
        with tempfile.TemporaryDirectory() as d:
            d = Path(d)
            binary = d / 'distro'
            subprocess.run(['cc', '-std=c11', '-Wall', '-Wextra', '-Werror',
                            str(SOURCE), '-o', str(binary)], check=True)
            # Simulate PRoot: outer process launches a request, inner logs its
            # arguments and exits. Neither uses the actual privileged service.
            fake = d / 'proot'
            fake.write_text('''#!/bin/sh
if [ "$1" = outer ]; then
  "$DISTRO" login
  exit $?
fi
printf '%s\\n' "$@"
exit 23
''')
            fake.chmod(0o755)
            import uuid
            env = dict(os.environ, SHEVERY_DISTRO_SOCKET='test-' + str(uuid.uuid4()), DISTRO=str(binary))
            p = subprocess.run([str(binary), 'supervise', str(d), str(fake), 'outer'],
                               env=env, text=True, capture_output=True, timeout=10, start_new_session=True)
            self.assertEqual(23, p.returncode, p.stderr)
            self.assertIn('/bin/bash', p.stdout)
            self.assertIn('--link2symlink', p.stdout)
            self.assertIn(str(d), p.stdout)


if __name__ == '__main__':
    unittest.main(verbosity=2)
