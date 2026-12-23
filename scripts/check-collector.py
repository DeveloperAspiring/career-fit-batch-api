"""Run the packaged collector in isolated, synthetic-only JVM processes."""
import io
import json
import os
from pathlib import Path
import subprocess
import tempfile
from zipfile import ZipFile

ROOT = Path(__file__).resolve().parents[1]
RUN = "5a71c6d3-12ac-43ad-ad5a-84cd3d6340b6"
OTHER = "4db627cf-884b-4322-8bb8-ea7c0d6f10f0"
CORP = "00000001"
R1, R2 = "20260101000001", "20260102000002"


def archive(name, text):
    data = io.BytesIO()
    with ZipFile(data, "w") as z:
        z.writestr(name, text.encode())
    return data.getvalue()


def check(ok, message):
    if not ok:
        raise RuntimeError(message)


def main(root):
    jar, = (ROOT / "api-collector" / "target").glob("api-collector-*.jar")
    fixtures = root / "fixtures"
    fixtures.mkdir()
    storage = root / "store"
    base = {key: value for key, value in os.environ.items() if not key.startswith("DART_")}
    base.update(DART_COLLECTION_MODE="fixture", DART_FIXTURES=str(fixtures),
                DART_STORAGE=str(storage), DART_CORP_CODE=CORP,
                DART_FROM="2026-01-01", DART_TO="2026-01-31")
    registry = f"<result><list><corp_code>{CORP}</corp_code><corp_name>예시법인</corp_name></list></result>"
    (fixtures / "corpCode.zip").write_bytes(archive("CORPCODE.xml", registry))
    rows = [dict(corp_code=CORP, rcept_no=r, rcept_dt=r[:8], report_nm="사업보고서", rm="") for r in (R1, R2)]
    (fixtures / "page-1.json").write_text(json.dumps(dict(
        status="000", page_no=1, page_count=100, total_count=2, total_page=1, list=rows)), encoding="utf8")
    first = fixtures / (R1 + ".zip")
    first.write_bytes(archive(R1 + ".xml", "<DOCUMENT>private-marker</DOCUMENT>"))
    state = storage / "fixture" / "state.json"

    def launch(run_id, expected):
        proc = subprocess.run(["java", "-jar", str(jar)], env={**base, "DART_RUN_ID": run_id},
                              timeout=60, capture_output=True)
        check(proc.returncode == expected, f"unexpected exit {proc.returncode}, expected {expected}")
        check(b"private-marker" not in proc.stdout + proc.stderr, "raw payload in output")
        check((b"JOB_COMPLETED" if expected == 0 else b"JOB_FAILED") in proc.stdout, "job status mismatch")
        return json.loads(state.read_bytes())

    initial = launch(RUN, 1)["batches"][RUN]
    check(initial["state"] == "PARTIAL", "missing document not detected")
    check(initial["items"][R2]["acquiredAt"] is None, "false acquisition")
    first.unlink()
    (fixtures / (R2 + ".zip")).write_bytes(archive(R2 + ".xml", "<DOCUMENT>second</DOCUMENT>"))
    done = launch(RUN, 0)
    check(done["batches"][RUN]["state"] == "COMPLETE", "failed to resume")
    check(len(done["batches"][RUN]["items"][R1]["attempts"]) == 1, "re-downloaded first receipt")
    check(launch(RUN, 0) == done, "completed request mutated")
    first.write_bytes(archive(R1 + ".xml", "<DOCUMENT>modified</DOCUMENT>"))
    updated = launch(OTHER, 0)
    check(len(updated["reports"][R1]["versions"]) == 2, "changed XML not versioned")
    check(len(updated["reports"][R2]["versions"]) == 1, "duplicate XML version")
    print("collector: partial, resume, idempotent replay, new version passed")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory() as directory:
        main(Path(directory))
