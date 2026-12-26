"""Portable VMP working-tree snapshot, including the local Git repository."""
import argparse
import hashlib
import os
from pathlib import Path
import stat
import subprocess
import tarfile
import tempfile
from datetime import datetime
import unicodedata

ROOT = Path(__file__).resolve().parents[2]
GIT = ROOT / ".git"
OUTPUT = ROOT / "build" / "pack"
DEVICES = {"CON", "PRN", "AUX", "NUL", "CONIN$", "CONOUT$"} | {
    prefix + number for prefix in ("COM", "LPT") for number in "123456789¹²³"
}


def git(*args):
    return subprocess.check_output(
        ["git", "--no-optional-locks", "-c", "core.fsmonitor=false", *args], cwd=ROOT
    )


def check_path(path):
    info = path.lstat()
    if stat.S_ISLNK(info.st_mode) or getattr(info, "st_file_attributes", 0) & stat.FILE_ATTRIBUTE_REPARSE_POINT:
        raise ValueError(f"Link or reparse point: {path}")
    if not (stat.S_ISREG(info.st_mode) or stat.S_ISDIR(info.st_mode)):
        raise ValueError(f"Special file: {path}")
    return info


def check_name(name):
    if (name.endswith((" ", ".")) or name.split(".")[0].rstrip().upper() in DEVICES
            or any(ord(c) < 32 or c in '<>:"/\\|?*' for c in name)):
        raise ValueError(f"Not a portable filename: {name!r}")


def repository_files(folder):
    for path in sorted(folder.iterdir()):
        if folder == GIT and path.name in {"fsmonitor--daemon", "fsmonitor--daemon.ipc"}:
            continue
        if path.name.endswith(".lock"):
            raise ValueError(f"Git lock present, retry when Git is idle: {path}")
        if stat.S_ISDIR(check_path(path).st_mode):
            yield path
            yield from repository_files(path)
        else:
            yield path


def source_files():
    for record in git("ls-files", "--stage", "-z").split(b"\0"):
        if not record:
            continue
        meta, name = record.split(b"\t", 1)
        mode = meta.split()[0]
        if mode in (b"120000", b"160000"):
            raise ValueError(f"Tracked link or submodule: {name!r}")
        path = ROOT / name.decode()
        if os.path.lexists(path):
            yield path, mode == b"100755"
    for name in git("ls-files", "--others", "--exclude-standard", "-z").split(b"\0"):
        if name:
            path = ROOT / name.decode()
            if path.relative_to(ROOT).parts[0] in {".idea", "build"} or path.suffix.lower() in {".vmp", ".xyjar"}:
                continue
            if name.endswith(b"/"):
                raise ValueError(f"Nested repository: {path}")
            yield path, False


def snapshot_config(destination):
    # Change only the temporary copy. Preserve remotes, branches and other local settings.
    destination.write_bytes((GIT / "config").read_bytes())
    settings = {"core.filemode": "false", "core.fsmonitor": "false", "core.autocrlf": "false"}
    eol = subprocess.run(["git", "config", "--get", "core.autocrlf"], cwd=ROOT,
                         stdout=subprocess.PIPE, check=False)
    if eol.returncode == 0:
        settings["core.autocrlf"] = eol.stdout.decode().strip()
    elif eol.returncode != 1:
        eol.check_returncode()
    for key, value in settings.items():
        git("config", "--file", str(destination), key, value)


def pack(archive, config):
    entries = {}
    names = {}

    def add(path, executable=False):
        name = path.relative_to(ROOT.parent).as_posix()
        if name in entries:
            return
        if path != ROOT:
            add(path.parent)
        info = check_path(path)
        check_name(path.name)
        key = unicodedata.normalize("NFC", name).casefold()
        if names.setdefault(key, name) != name:
            raise ValueError(f"Filename collision: {names[key]} / {name}")
        directory = stat.S_ISDIR(info.st_mode)
        if not directory and GIT not in path.parents and (path.name == "gradlew" or path.suffix == ".sh"):
            executable = True
        if path.parent == GIT / "hooks" and not path.name.endswith(".sample"):
            executable = bool(info.st_mode & stat.S_IXUSR)
        entry = tarfile.TarInfo(name)
        entry.mtime = int(info.st_mtime)
        entry.mode = 0o755 if directory or executable else 0o644
        if path == GIT or GIT in path.parents:
            entry.mode &= 0o700
        if directory:
            entry.type = tarfile.DIRTYPE
            archive.addfile(entry)
        else:
            if path == GIT / "config":
                snapshot_config(config)
                path = config
            with path.open("rb") as stream:
                entry.size = os.fstat(stream.fileno()).st_size
                archive.addfile(entry, stream)
        entries[name] = entry

    for path, executable in source_files():
        add(path, executable)
    for path in repository_files(GIT):
        add(path)
    return entries


def verify(path, expected, manifest):
    with tarfile.open(path, "r|gz") as archive, manifest.open("w", encoding="utf-8", newline="\n") as out:
        for entry in archive:
            original = expected.pop(entry.name)
            if (entry.type, entry.mode, entry.size) != (original.type, original.mode, original.size):
                raise ValueError(f"Archive metadata mismatch: {entry.name}")
            if entry.isfile():
                digest = hashlib.sha256()
                with archive.extractfile(entry) as stream:
                    for block in iter(lambda: stream.read(1024 * 1024), b""):
                        digest.update(block)
                print(f"{digest.hexdigest()}  {entry.name}", file=out)
    if expected:
        raise ValueError("Incomplete archive")


def main():
    argparse.ArgumentParser(description=__doc__).parse_args()
    if not GIT.is_dir():
        raise ValueError("A standalone checkout with a .git directory is required")
    check_path(GIT)
    for folder in (ROOT / "build", OUTPUT):
        folder.mkdir(exist_ok=True)
        check_path(folder)
    for name in ("commondir", "objects/info/alternates", "objects/info/http-alternates"):
        if os.path.lexists(GIT / name):
            raise ValueError(f"External Git storage: .git/{name}")
    if Path(git("rev-parse", "--absolute-git-dir").decode().strip()) != GIT:
        raise ValueError("Unexpected Git directory")
    if Path(git("rev-parse", "--show-toplevel").decode().strip()) != ROOT:
        raise ValueError("Unexpected Git working tree")
    if (GIT / "worktrees").exists() or (GIT / "worktrees").is_symlink():
        raise ValueError("Linked worktrees require a standalone checkout")
    git("fsck", "--full", "--no-dangling")
    stamp = datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    base = f"{ROOT.name}-{stamp}"
    with tempfile.TemporaryDirectory(dir=OUTPUT) as temp:
        archive = Path(temp) / (base + ".tar.gz")
        manifest = Path(temp) / (base + "-MANIFEST.txt")
        with tarfile.open(archive, "w:gz", format=tarfile.PAX_FORMAT) as tar:
            expected = pack(tar, Path(temp) / "config")
        verify(archive, expected, manifest)
        manifest.rename(OUTPUT / manifest.name)
        archive.rename(OUTPUT / archive.name)
        print("Archive:", OUTPUT / archive.name)
        print("SHA-256 manifest:", OUTPUT / manifest.name)
        print("Private snapshot: includes .git history and local configuration.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError, subprocess.CalledProcessError, tarfile.TarError) as error:
        raise SystemExit(f"Packing failed: {error}")
