import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest
import zipfile

from release_manifest import R8_MAPPING


MANIFEST = Path(__file__).with_name("release_manifest.py").resolve()


class PublicationManifestTest(unittest.TestCase):
    def test_annotated_tag_binds_candidate_bytes_and_source(self):
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)

            def git(*args):
                return subprocess.check_output(["git", *args], cwd=repo, text=True).strip()

            git("init", "-q")
            git("config", "user.email", "release-test@example.invalid")
            git("config", "user.name", "Release test")
            (repo / "apk").write_bytes(b"apk")
            (repo / "mapping").write_bytes(b"mapping")
            with zipfile.ZipFile(repo / "aab", "w") as bundle:
                bundle.writestr(R8_MAPPING, b"mapping")
            git("add", ".")
            git("commit", "-qm", "Candidate")
            common = ["--apk", "apk", "--version", "2.4.2", "--version-code", "38",
                      "--certificate", "a" * 64]

            def command(mode, *extra):
                return subprocess.run([sys.executable, str(MANIFEST), mode, *common, *extra],
                                      cwd=repo, capture_output=True, text=True)

            result = command("create", "--aab", "aab", "--mapping", "mapping")
            self.assertEqual(result.returncode, 0, result.stderr)
            manifest = json.loads(result.stdout)
            self.assertEqual(manifest["source_commit"], git("rev-parse", "HEAD"))
            git("tag", "v2.4.2")
            self.assertNotEqual(command("verify-tag").returncode, 0)
            git("tag", "-d", "v2.4.2")
            git("tag", "-a", "v2.4.2", "-m", result.stdout.strip())
            verified = command("verify-tag")
            self.assertEqual(verified.returncode, 0, verified.stderr)
            self.assertEqual(verified.stdout.strip(), manifest["artifacts"]["apk"]["sha256"])
            (repo / "apk").write_bytes(b"bad")
            self.assertIn("SHA-256 differs", command("verify-tag").stderr)
            self.assertNotEqual(command("create", "--aab", "aab", "--mapping", "mapping").returncode, 0)
            git("commit", "-qam", "Different candidate")
            self.assertIn("annotated tag for this checkout", command("verify-tag").stderr)
            (repo / "mapping").write_bytes(b"wrong mapping")
            git("commit", "-qam", "Mismatched mapping fixture")
            mismatched = command("create", "--aab", "aab", "--mapping", "mapping")
            self.assertIn("Mapping differs", mismatched.stderr)


class ApkVerifierTest(unittest.TestCase):
    def test_rejects_changed_package_sdk_permissions_and_cert(self):
        bash = shutil.which("bash")
        if os.name == "nt":
            git = shutil.which("git")
            if git:
                git_bash = Path(git).resolve().parent.parent / "bin" / "bash.exe"
                if git_bash.is_file():
                    bash = str(git_bash)
        if not bash:
            self.skipTest("bash unavailable")
        verify = MANIFEST.parent.parent / ".github/scripts/verify-release-apk.sh"
        with tempfile.TemporaryDirectory() as temp:
            repo = Path(temp)
            tools = repo / "build-tools" / "37.0.0"
            tools.mkdir(parents=True)
            (repo / "app.apk").write_bytes(b"apk fixture")
            certificate = "a" * 64
            signer = tools / "apksigner"
            signer.write_text(
                "#!/usr/bin/env bash\nprintf '%s\\n' 'Verifies' "
                "'Verified using v3 scheme (APK Signature Scheme v3): true' "
                "'Signer #1 certificate DN: CN=TrainChat' "
                f"'Signer #1 certificate SHA-256 digest: {certificate}'\n", encoding="utf-8")
            aapt = tools / "aapt2"
            aapt.write_text(
                '#!/usr/bin/env bash\ncase "$2" in\n'
                "badging) printf '%s\\n' \"package: name='${APP_ID:-dev.trainchat}' versionCode='38' versionName='2.4.2'\" "
                "\"minSdkVersion:'31'\" \"targetSdkVersion:'${SDK:-36}'\" ;;\n"
                "xmltree) echo 'android:allowBackup(0x01010280)=false' ;;\n"
                "permissions) sed \"s/INTERNET/${PERMISSION:-INTERNET}/\" permissions.txt ;;\nesac\n",
                encoding="utf-8")
            signer.chmod(0o755)
            aapt.chmod(0o755)
            # Production and fixture lists are independent so changes to the contract are visible.
            names = ("ACCESS_COARSE_LOCATION ACCESS_FINE_LOCATION ACCESS_NETWORK_STATE ACCESS_WIFI_STATE "
                     "CAMERA CHANGE_NETWORK_STATE CHANGE_WIFI_STATE FOREGROUND_SERVICE "
                     "FOREGROUND_SERVICE_MEDIA_PLAYBACK FOREGROUND_SERVICE_SPECIAL_USE INTERNET "
                     "NEARBY_WIFI_DEVICES POST_NOTIFICATIONS READ_EXTERNAL_STORAGE READ_MEDIA_VIDEO "
                     "READ_MEDIA_VISUAL_USER_SELECTED")
            permissions = [f"android.permission.{name}" for name in names.split()]
            permissions.append("dev.trainchat.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION")
            (repo / "permissions.txt").write_bytes(
                "".join(f"uses-permission: name='{name}'\n" for name in permissions).encode("ascii"))

            def run(cert=certificate, **overrides):
                return subprocess.run([bash, verify.as_posix(), "app.apk", "--version-code", "38",
                                       "--version-name", "2.4.2", "--cert-sha256", cert],
                                      cwd=repo, env=dict(os.environ, ANDROID_HOME=repo.as_posix(), **overrides),
                                      capture_output=True, text=True, encoding="utf-8")

            result = run()
            self.assertEqual(result.returncode, 0, result.stderr)
            for bad, reason in (({"APP_ID": "dev.other"}, "applicationId"),
                                ({"SDK": "35"}, "targetSdkVersion"),
                                ({"PERMISSION": "WAKE_LOCK"}, "Разрешения"),
                                ({"cert": "b" * 64}, "SHA-256 сертификата")):
                with self.subTest(bad=bad):
                    result = run(**bad)
                    self.assertNotEqual(result.returncode, 0)
                    self.assertIn(reason, result.stderr)
