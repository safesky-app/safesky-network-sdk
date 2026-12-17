#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
# Copyright 2026 SafeSky SRL
#
# Installs each built distribution of the Python library (the wheel and the sdist) in an empty
# virtual environment, the way a developer does, and checks that it imports, reports its version,
# carries its licence files and metadata, and that a client opens and closes.
#
#   python tools/smoke-python.py <version> <distribution> [<distribution> ...]
#
# <version> is the semantic version of the sources (1.0.0-rc.1). __version__ and the User-Agent
# carry it as it is; the metadata carries its PEP 440 form (1.0.0rc1), which the build writes.
#   python tools/smoke-python.py --pep440 <version>      prints that form
#
# Installing the sdist builds it, so it needs setuptools from the package index.

import os
import re
import subprocess
import sys
import tempfile
import venv

CHECK = r"""
import importlib.metadata as md, sys
import safesky_network
from safesky_network import Client, Position

version = sys.argv[1]
if safesky_network.__version__ != version:
    raise SystemExit("__version__ " + safesky_network.__version__)
from safesky_network.client import USER_AGENT
if USER_AGENT != "safesky-network-python/" + version:
    raise SystemExit("USER_AGENT " + USER_AGENT)
if safesky_network.__file__.startswith(sys.argv[2]):
    raise SystemExit("imported from the source tree, not from the installed package")
meta = md.metadata("safesky-network")
if meta["Version"] != sys.argv[3]:
    raise SystemExit("metadata Version " + meta["Version"])
if meta["License-Expression"] != "Apache-2.0":
    raise SystemExit("metadata License-Expression " + str(meta["License-Expression"]))
if meta["Requires-Python"] != ">=3.9":
    raise SystemExit("metadata Requires-Python " + str(meta["Requires-Python"]))
files = {f.name for f in md.files("safesky-network") or []}
for name in ("LICENSE", "NOTICE"):
    if name not in files:
        raise SystemExit(name + " missing from the installed package")
if md.requires("safesky-network"):
    raise SystemExit("unexpected dependencies " + str(md.requires("safesky-network")))
client = Client("ssn_test_unittest0000000000000000000000000000000000")
if not callable(client.send_position) or not callable(client.get_traffic):
    raise SystemExit("calls missing")
client.close()
Position(id="smoke", latitude=50.69, longitude=4.39, altitude=450, ground_speed=42, course=90,
         aircraft_type="MOTORPLANE")
print("import ok: " + USER_AGENT)
"""


def pep440(version):
    """The PEP 440 form of a semantic version: 1.0.0 stays, 1.0.0-rc.1 becomes 1.0.0rc1."""
    match = re.fullmatch(r"(\d+\.\d+\.\d+)(?:-(alpha|beta|rc)\.(\d+))?", version)
    if not match:
        raise SystemExit(f"{version}: PEP 440 has alpha.N, beta.N and rc.N prereleases only")
    release, kind, number = match.groups()
    return release + ({"alpha": "a", "beta": "b", "rc": "rc"}[kind] + number if kind else "")


def main(argv):
    if len(argv) == 2 and argv[0] == "--pep440":
        print(pep440(argv[1]))
        return 0
    if len(argv) < 2 or not all(os.path.isfile(d) for d in argv[1:]):
        print("usage: smoke-python.py <version> <distribution> [<distribution> ...]", file=sys.stderr)
        return 2
    version, dists = argv[0], [os.path.abspath(d) for d in argv[1:]]
    source = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
    for dist in dists:
        with tempfile.TemporaryDirectory(prefix="safesky-network-smoke-") as home:
            env_dir = os.path.join(home, "venv")
            venv.create(env_dir, with_pip=True)
            python = os.path.join(env_dir, "Scripts" if os.name == "nt" else "bin", "python")
            quiet = ["--quiet", "--disable-pip-version-check", "--no-input"]
            subprocess.run([python, "-m", "pip", "install", *quiet, dist], check=True)
            # Run from the empty folder, without PYTHONPATH, so only the installed package can be found.
            env = {k: v for k, v in os.environ.items() if k != "PYTHONPATH"}
            if subprocess.run([python, "-I", "-c", CHECK, version, source, pep440(version)], cwd=home, env=env).returncode:
                print(f"{os.path.basename(dist)}: the installed package fails its check", file=sys.stderr)
                return 1
            print(f"{os.path.basename(dist)}: installed and checked")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
