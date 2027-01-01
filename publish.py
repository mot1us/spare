"""Publish only signed, version-pinned assets from a temporary delivery branch."""
from datetime import datetime, timezone
import os
from pathlib import Path
import re
import subprocess
import tempfile

from verify_release import verify, require


def run(*args):
    return subprocess.check_output(args, text=True).strip()


def main():
    repo = os.environ["GITHUB_REPOSITORY"]
    ref = os.environ["GITHUB_REF_NAME"]
    sha = os.environ["GITHUB_SHA"]
    require(repo in ("mot1us/spare", "mot1us/spare-downloads"), "Unexpected repository")
    require(os.environ["GITHUB_REPOSITORY_ID"] == "1489258341", "Unexpected repository id")
    require(re.fullmatch(r"delivery/v[0-9]+\.[0-9]+\.[0-9]+", ref), "Invalid delivery branch")
    tag = ref.split("/")[1]
    version = tag[1:]
    require(re.fullmatch(r"[a-f0-9]{40}", sha), "Unexpected commit")
    head = run("git", "rev-parse", "HEAD")
    run("git", "fetch", "--no-tags", "--depth=2", "origin", sha, head)
    base = run("git", "rev-parse", sha + "^1")
    if base != head:
        # An earlier attempt at this release may have updated main before the release itself failed.
        require(run("git", "rev-list", "--parents", "-n1", head).split()[1:] == [base]
                and run("git", "log", "-1", "--format=%s", head) == f"Spare {version} signed downloads"
                and run("git", "diff", "--name-only", base, head).split() == ["CHANGELOG.md", "version.properties"],
                "Delivery must be based on current downloads main")
    files = ("spare.apk", "update.json", "SHA256SUMS", "release-notes.md", "channel")
    expected = {"delivery/" + name for name in files}
    changed = set(run("git", "diff", "--name-only", base, sha).splitlines())
    require(changed == expected, "Unexpected delivery files")
    with tempfile.TemporaryDirectory() as tmp:
        directory = Path(tmp)
        for name in files:
            data = subprocess.check_output(["git", "show", sha + ":delivery/" + name])
            (directory / name).write_bytes(data)
        code = verify(directory, tag)
        channel = (directory / "channel").read_text().strip()
        require(channel in ("stable", "prerelease"), "Invalid release channel")
        notes = (directory / "release-notes.md").read_text().strip()
        require(0 < len(notes) <= 10000, "Invalid release notes")
        require(not run("git", "ls-remote", "--tags", "origin", "refs/tags/" + tag), "Tag exists")
        flags = ["--prerelease"] if channel == "prerelease" else ["--latest"]
        if channel == "stable":
            tracked = Path("version.properties")
            current = dict(line.split("=", 1) for line in tracked.read_text().splitlines())
            # A retry can follow a successful metadata push but a failed asset upload.
            if code != int(current["versionCode"]) or current["versionName"] != version:
                require(code > int(current["versionCode"]), "Refusing a stable downgrade")
                tracked.write_text(f"versionName={version}\nversionCode={code}\nreleaseChannel=stable\n")
                log = Path("CHANGELOG.md")
                title, body = log.read_text().split("\n", 1)
                date = datetime.now(timezone.utc).date().isoformat()
                log.write_text(f"{title}\n\n## {version} — {date}\n\n{notes}\n\n{body.lstrip()}")
                run("git", "add", "--", "version.properties", "CHANGELOG.md")
                run("git", "-c", "user.name=github-actions[bot]", "-c",
                    "user.email=41898282+github-actions[bot]@users.noreply.github.com",
                    "commit", "-m", f"Spare {version} signed downloads")
                run("git", "push", "origin", "HEAD:refs/heads/main")
        run("gh", "release", "create", tag, *(str(directory / file) for file in files[:3]),
            "--repo", repo, "--target", run("git", "rev-parse", "HEAD"), "--title", "Spare " + version,
            "--notes-file", str(directory / "release-notes.md"), *flags)
        print(f"Published {tag} ({code}) on {channel}")
    # Only remove the temporary branch from this run, never a tag or main.
    if run("git", "ls-remote", "origin", "refs/heads/" + ref).split()[0] == sha:
        run("git", "push", "--force-with-lease=refs/heads/" + ref + ":" + sha, "origin", ":refs/heads/" + ref)


if __name__ == "__main__":
    main()
