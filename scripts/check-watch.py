"""Run WatchJobTest against a disposable Windows MySQL using a trusted sibling master checkout."""
import os
from pathlib import Path
import runpy
import subprocess
import tempfile

ROOT = Path(__file__).resolve().parents[1]
MASTER = ROOT.parent / "career-fit-master"


def verify(database, port, password):
    env = dict(os.environ, WATCH_TRIAL_NAME=database, WATCH_TRIAL_PORT=str(port),
               WATCH_TRIAL_PASSWORD=password)
    for name in ("DART_API_KEY", "DART_DB_PASSWORD", "DART_RUN_ID"):
        env.pop(name, None)
    subprocess.run([str(ROOT/"mvnw.cmd"), "-o", "-B", "-ntp", "-pl", "api-collector", "-am",
                    "test", "-Dtest=WatchJobTest", "-Dsurefire.failIfNoSpecifiedTests=false"],
                   env=env, cwd=ROOT, check=True, timeout=300)


if __name__ == "__main__":
    trial = runpy.run_path(str(MASTER/"scripts/isolated-mysql.py"))
    with tempfile.TemporaryDirectory() as temp:
        trial["run"](Path(temp), {}, network_trial=verify)
