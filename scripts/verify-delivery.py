"""Exercise APK delivery policy and the CLI with an interrupted transfer."""
import base64
import contextlib
import hashlib
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "python"))
from henyo import cli


def verify_cli(folder):
    apk = folder / "sample.apk"
    data = bytes(range(256)) * 5001
    apk.write_bytes(data)
    received = bytearray()

    def request(method, path, body, timeout):
        assert path == "/v1/delivery"
        if method == "GET":
            return b'{"ok":true,"state":"review"}'
        assert len(json.dumps(body)) < 1024 * 1024
        assert body["size"] == len(data)
        assert body["sha256"] == hashlib.sha256(data).hexdigest()
        if body["action"] == "chunk":
            assert body["offset"] == len(received)
            received.extend(base64.b64decode(body["data"], validate=True))
            if len(received) == 512 * 1024:
                raise ConnectionError("lost acknowledgement")
        if body["action"] == "finish":
            assert received == data
            return b'{"ok":true,"state":"review"}'
        return json.dumps(dict(ok=True, state="receiving", offset=len(received)))

    with patch.object(cli, "http_request", request), contextlib.redirect_stdout(io.StringIO()):
        assert cli.main(["deliver", str(apk)]) == 1
        assert cli.main(["deliver", str(apk)]) == 0
        assert received == data
        assert cli.main(["deliver", "--status"]) == 0
    with patch.object(cli, "http_request", return_value=b'{"ok":false,"error":"denied"}'):
        with contextlib.redirect_stdout(io.StringIO()):
            assert cli.main(["deliver", str(apk)]) == 1


with tempfile.TemporaryDirectory() as temp:
    main = ROOT / "src/main/java/link/liaru/henyo"
    subprocess.run(["javac", "--release", "11", "-d", temp, main / "DeliveryPolicy.java",
                    main / "BearerAuthPolicy.java",
                    ROOT / "src/test/java/link/liaru/henyo/DeliveryPolicyTest.java"], check=True)
    subprocess.run(["java", "-ea", "-cp", temp, "link.liaru.henyo.DeliveryPolicyTest", temp], check=True)
    verify_cli(Path(temp))
print("APK delivery checks passed")
