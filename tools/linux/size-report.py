"""Measure the checked-in XYJ benchmark corpus using the installed CLI."""
import csv
import hashlib
from pathlib import Path
import subprocess
import sys
from tempfile import TemporaryDirectory


root = Path(__file__).resolve().parents[2]
vm = root / "build/install/vmp/bin/vmp"
report = csv.writer(sys.stdout, lineterminator="\n")
report.writerow(["file", "sha256", "level", "instructions", "header", "body", "total", "deltaFromO0",
                 "runtimeBodyBytes", "indexBytes", "storageBytes"])
totals = [0, 0]
counts = [0, 0]
indices = [0, 0]
storage = [0, 0]
inputs = sorted((root / "tools/bench").glob("*.xyj"))
if not inputs:
    raise SystemExit("Missing benchmark inputs")
with TemporaryDirectory() as work:
    for source in inputs:
        digest = hashlib.sha256(source.read_bytes()).hexdigest()
        baseline = None
        for i, level in enumerate(("-O0", "-O1")):
            target = Path(work) / (source.stem + level + ".vmp")
            subprocess.run([vm, "compile", level, source, target], check=True, stdout=subprocess.DEVNULL)
            result = subprocess.check_output([vm, "inspect", "--storage", target], text=True)
            fields = dict(pair.split("=") for line in result.splitlines()[:3] for pair in line.split())
            header, body, count = (int(fields[k]) for k in ("headerBytes", "bodyBytes", "instructions"))
            packed, index, payload = (int(fields[k]) for k in ("runtimeBodyBytes", "indexBytes", "storageBytes"))
            if packed != body or index != count + 4 * ((count + 31) // 32) or payload != packed + index:
                raise SystemExit(f"Inconsistent v3 storage: {target}")
            size = target.stat().st_size
            if size != header + body or size != int(fields["fileBytes"]) or count <= 0:
                raise SystemExit(f"Inconsistent inspection: {target}")
            if baseline is None:
                baseline = size
            totals[i] += size
            counts[i] += count
            indices[i] += index
            storage[i] += payload
            report.writerow([source.name, digest, level, count, header, body, size, size - baseline, packed, index, payload])
for i in range(2):
    print(f"-O{i}: {len(inputs)} files, {counts[i]} instructions, {totals[i]} file bytes, "
          f"{indices[i]} index bytes, {storage[i]} storage bytes", file=sys.stderr)
