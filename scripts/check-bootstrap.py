"""Exercise the packaged application in separate JVMs without a database."""
import os
from pathlib import Path
import subprocess

ROOT = Path(__file__).resolve().parents[1]
RUN_ID = "81ad9c14-d6d7-41b4-aa2e-bcd464e92278"


def check(module, role):
    jar, = (ROOT / module / "target").glob(f"{module}-*.jar")
    env = {key: value for key, value in os.environ.items() if not key.startswith("DART_")}
    for value, args, code in [
        (RUN_ID, [], 0),
        (RUN_ID, [], 0),
        ("invalid-marker", [], 2),
        (RUN_ID, ["--password=invalid-marker"], 2),
    ]:
        result = subprocess.run(
            ["java", "-jar", str(jar), *args],
            env={**env, "DART_RUN_ID": value},
            capture_output=True, timeout=40,
        )
        expected = f"role={role} " + (
            f"runId={RUN_ID} code=CHECK_COMPLETED" if code == 0 else "code=INVALID_CONFIG"
        )
        if (result.returncode != code or result.stdout.strip() != expected.encode()
                or b"invalid-marker" in result.stderr):
            raise RuntimeError(f"{role} launch check failed (exit {result.returncode})")
    print(f"{role}: repeated launch and rejected inputs passed")


if __name__ == "__main__":
    check("api-collector", "COLLECTOR")
