"""Check the version in a plugin distribution against the checkout and release."""

import argparse
import re
from io import BytesIO
from pathlib import Path, PurePosixPath
from xml.etree import ElementTree
from zipfile import ZipFile


def check_version(expected_version, archive_path):
    properties = Path("gradle.properties").read_text(encoding="utf-8")
    versions = re.findall(r"(?m)^[ \t]*version[ \t]*=[ \t]*(\S+)[ \t]*$", properties)
    if versions != [expected_version]:
        raise SystemExit(f"Expected version {expected_version!r}; gradle.properties has {versions!r}.")

    # The distribution stores the descriptor inside the plugin JAR.
    descriptor_path = "META-INF/plugin.xml"
    descriptors = []
    with ZipFile(archive_path) as archive:
        for name in archive.namelist():
            if PurePosixPath(name).match("*/lib/*.jar"):
                with ZipFile(BytesIO(archive.read(name))) as jar:
                    if descriptor_path in jar.namelist():
                        descriptors.append(ElementTree.fromstring(jar.read(descriptor_path)))

    if len(descriptors) != 1 or descriptors[0].findtext("id") != "com.homeruntech.boundary":
        raise SystemExit("Expected exactly one Boundary plugin descriptor in the distribution.")
    actual_version = descriptors[0].findtext("version")
    if actual_version != expected_version:
        raise SystemExit(f"Expected version {expected_version!r}; the ZIP descriptor has {actual_version!r}.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("version")
    parser.add_argument("archive", type=Path)
    args = parser.parse_args()
    check_version(args.version, args.archive)
