"""Stage the signed plugin before publication and check the assets served by GitHub."""

import argparse
import hashlib
import json
import re
import subprocess
from pathlib import Path


def gh(*args, body=None):
    return subprocess.run(
        ["gh", *args], input=body, encoding="utf-8", stdout=subprocess.PIPE, check=True
    ).stdout


def check_assets(release, expected):
    for name, digest in expected.items():
        matches = [asset for asset in release["assets"] if asset["name"] == name]
        if (len(matches) != 1 or matches[0]["state"] != "uploaded"
                or matches[0].get("digest") != f"sha256:{digest}"):
            raise SystemExit(f"Missing, incomplete or mismatched release asset: {name}")


def run(repo, version, archive, sha, *, notes=None, commit=None, run_id=None, release_id=None):
    if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[0-9A-Za-z.-]+)?", version):
        raise SystemExit("Expected a plugin version without a leading v.")
    tag = f"v{version}"
    name = f"boundary-jetbrains-plugin-{version}-signed.zip"
    if archive.name != name or hashlib.sha256(archive.read_bytes()).hexdigest() != sha:
        raise SystemExit("Candidate filename or SHA-256 does not match the signed build.")
    checksum = archive.with_name(name + ".sha256")
    checksum_bytes = f"{sha}  {name}\n".encode()
    if checksum.read_bytes() != checksum_bytes:
        raise SystemExit("Invalid candidate checksum file.")
    expected = {name: sha, checksum.name: hashlib.sha256(checksum_bytes).hexdigest()}
    api = f"repos/{repo}"

    if release_id is not None:
        release = json.loads(gh("api", f"{api}/releases/{release_id}"))
        if release["draft"] or release["tag_name"] != tag:
            raise SystemExit("Expected a published release for the candidate version.")
        check_assets(release, expected)
        return

    changes = notes.read_text(encoding="utf-8").strip()
    if not changes or re.search(r"^(Candidate run|SHA-256):", changes, re.MULTILINE):
        raise SystemExit("Expected nonempty version notes without candidate metadata.")
    if not commit or not run_id:
        raise SystemExit("The draft requires the signing run and commit.")
    refs = json.loads(gh("api", f"{api}/git/matching-refs/tags/{tag}"))
    if any(ref["ref"] == f"refs/tags/{tag}" for ref in refs):
        raise SystemExit(f"Tag {tag} already exists. Use sign-only for a signing test.")

    def releases():
        pages = json.loads(gh("api", "--paginate", "--slurp", f"{api}/releases?per_page=100"))
        return [r for page in pages for r in page if r["tag_name"] == tag]

    if releases():
        raise SystemExit(f"Review the existing release or draft for {tag} before retrying.")
    body = (
        f"**Install:** Download [{name}](https://github.com/{repo}/releases/download/{tag}/{name}) "
        "and select **Settings → Plugins → Install Plugin from Disk…**. "
        "Do not extract the ZIP or use GitHub's source archives.\n\n"
        f"{changes}\n\n```\nCandidate run: {run_id}\nSHA-256: {sha}\n```\n"
    )
    gh("release", "create", tag, str(archive), str(checksum), "--repo", repo, "--draft",
       "--target", commit, "--title", version, "--notes-file", "-", body=body)
    drafts = releases()
    if len(drafts) != 1 or not drafts[0]["draft"] or drafts[0]["target_commitish"] != commit:
        raise SystemExit("Expected one draft targeting the signed commit.")
    check_assets(drafts[0], expected)
    print(f"Verified draft: {drafts[0]['html_url']}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("repo")
    parser.add_argument("version")
    parser.add_argument("archive", type=Path)
    parser.add_argument("sha")
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--notes", type=Path)
    mode.add_argument("--release-id", type=int)
    parser.add_argument("--commit")
    parser.add_argument("--run-id", type=int)
    run(**vars(parser.parse_args()))
