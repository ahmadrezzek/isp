"""Exercise the actual release input gate using disposable environment files.
No signing credentials, production endpoints, Gradle builds or host changes.
"""
import os
from pathlib import Path
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parent.parent
WORKFLOW = (ROOT / '.github/workflows/release-apk.yml').read_text()


def run_script(name):
    lines = WORKFLOW.splitlines()
    i = lines.index('      - name: ' + name)
    i = lines.index('        run: |', i) + 1
    result = []
    while i < len(lines) and (not lines[i] or lines[i].startswith('          ')):
        result.append(lines[i][10:])
        i += 1
    return '\n'.join(result)


class ReleaseWorkflowTest(unittest.TestCase):
    def gate(self, *, ref='refs/heads/main', version='1.0.10', code=''):
        with tempfile.TemporaryDirectory() as tmp:
            env_file = Path(tmp) / 'github-env'
            env = dict(os.environ, GITHUB_REF=ref, VERSION_NAME=version,
                       REQUESTED_CODE=code, GITHUB_RUN_NUMBER='200', GITHUB_ENV=str(env_file))
            proc = subprocess.run(['bash', '-c', run_script('Check the inputs')],
                                  env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
            return proc.returncode, env_file.read_text() if env_file.exists() else ''

    def test_default_and_custom_code(self):
        self.assertEqual(self.gate(), (0, 'VERSION_CODE=300\n'))
        self.assertEqual(self.gate(code='1001'), (0, 'VERSION_CODE=1001\n'))

    def test_invalid_inputs_do_not_write_environment(self):
        for kwargs in [
            {'ref': 'refs/heads/hardening/test'}, {'ref': 'refs/tags/v1.0.10'},
            {'version': 'valid\nAPK_NAME=other'}, {'version': '../escape'},
            {'code': '0'}, {'code': '01'}, {'code': '2100000001'},
            {'code': '100\nOTHER=evil'}, {'code': 'x'}
        ]:
            with self.subTest(kwargs=kwargs):
                status, output = self.gate(**kwargs)
                self.assertNotEqual(status, 0)
                self.assertEqual(output, '')

    def test_secrets_are_scoped_to_signing_step(self):
        secret_step = run_script('Build the release APK using the existing official key')
        self.assertNotIn('GITHUB_ENV', secret_step)
        self.assertIn('trap', secret_step)
        self.assertIn('--no-daemon', secret_step)
        self.assertLess(WORKFLOW.index('Test Android and unsigned packaging'), WORKFLOW.index('S_FILE:'))
        self.assertIn('verifyApkIdentity', run_script('Verify the signature'))

    def test_legacy_partial_deployments_refuse_before_touching_host(self):
        for name in ['install.sh', 'update-traffic.sh', 'update-site.sh', 'update-multi.sh', 'update-removal.sh']:
            with self.subTest(name=name):
                p = subprocess.run(['bash', str(ROOT / 'deploy' / name), '--check'],
                                   stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True)
                self.assertEqual(p.returncode, 64)
                self.assertIn('Legacy partial deployment retired', p.stderr)


if __name__ == '__main__':
    unittest.main()
