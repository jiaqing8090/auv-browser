#!/usr/bin/env python3
"""Push a set of local files to jiaqing8090/auv-browser main via GitHub Git Data API.
Usage: push.py "commit message" path1 path2 ...
Paths are repo-relative (relative to repo root)."""
import os, sys, json, urllib.request

REPO = "jiaqing8090/auv-browser"
TOKEN = os.environ["GITHUB_TOKEN"]
ROOT = os.path.dirname(os.path.abspath(__file__))
MSG = sys.argv[1]
FILES = sys.argv[2:]
API = "https://api.github.com/repos/" + REPO
H = {"Authorization": "Bearer " + TOKEN, "Accept": "application/vnd.github+json",
     "Content-Type": "application/json"}


def call(path, method="GET", body=None):
    req = urllib.request.Request(API + path, headers=H, method=method,
                                 data=json.dumps(body).encode() if body is not None else None)
    return json.load(urllib.request.urlopen(req))


parent = call("/git/ref/heads/main")["object"]["sha"]
base_tree = call("/git/commits/" + parent)["tree"]["sha"]
entries = []
for rel in FILES:
    with open(os.path.join(ROOT, rel), "rb") as f:
        data = f.read()
    blob = call("/git/blobs", "POST", {"content": data.decode("utf-8"), "encoding": "utf-8"})["sha"]
    entries.append({"path": rel, "mode": "100644", "type": "blob", "sha": blob})
tree = call("/git/trees", "POST", {"base_tree": base_tree, "tree": entries})["sha"]
commit = call("/git/commits", "POST", {"message": MSG, "tree": tree, "parents": [parent]})
call("/git/refs/heads/main", "PATCH", {"sha": commit["sha"]})
print(commit["sha"])
print(commit["html_url"])
