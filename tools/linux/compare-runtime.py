"""Alternate two unpacked VMP distributions. Run on Linux with JDK 17 on PATH."""
import csv
import os
from pathlib import Path
import subprocess
import sys
import tempfile


def run(command, destination):
    with destination.open("w") as stream:
        with subprocess.Popen(command, stdout=stream) as process:
            _, status, usage = os.wait4(process.pid, 0)
            process.returncode = os.waitstatus_to_exitcode(status)
            if process.returncode:
                raise subprocess.CalledProcessError(process.returncode, command)
    return destination.read_text().splitlines(), usage.ru_maxrss


def compare(old, new):
    source = Path(__file__).resolve().parents[1] / "benchJava/RuntimeBench.java"
    report = csv.writer(sys.stdout, lineterminator="\n")
    report.writerow(["round", "version", "case", "result", "steps", "us", "allocatedBytes", "processPeakKiB"])
    expected = {}
    with tempfile.TemporaryDirectory() as tmp:
        subprocess.run(["javac", "-cp", str(old / "lib/*"), "-d", tmp, source], check=True)
        versions = [("baseline", old), ("candidate", new)]
        for index in range(5):
            for name, root in versions:
                command = ["java", "-Xbatch", "-Xms128m", "-Xmx128m", "-cp",
                           os.pathsep.join([tmp, str(root / "lib/*")]), "RuntimeBench"]
                lines, rss = run(command, Path(tmp) / "output")
                seen = set()
                for line in lines:
                    case, *pairs = line.split()
                    fields = dict(item.split("=") for item in pairs)
                    key = fields["result"], fields["steps"]
                    if expected.setdefault(case, key) != key or case in seen:
                        raise SystemExit(f"Runtime mismatch: {line}")
                    seen.add(case)
                    report.writerow([index + 1, name, case, *key, fields["us"], fields["bytes"], rss])
                if seen != {"mix", "frame", "gc", "staged", "empty", "guarded", "retained"}:
                    raise SystemExit("Incomplete runtime benchmark")
            versions.reverse()


if __name__ == "__main__":
    if len(sys.argv) != 3:
        raise SystemExit("Usage: compare-runtime.py BASELINE_DIR CANDIDATE_DIR")
    compare(Path(sys.argv[1]), Path(sys.argv[2]))
