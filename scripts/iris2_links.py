"""Repair internal Markdown links using the import manifest, never the source vault."""
import argparse
import collections
import hashlib
import json
import os
from pathlib import Path
import re
import subprocess
from urllib.parse import quote,unquote


def repair(root,apply=False):
    paths=json.loads((root/'import.json').read_text())['files']
    mapped={path.split('/import/',1)[1]:path for path in paths}
    if len(mapped)!=len(paths):
        raise ValueError("Ambiguous import")
    stats=collections.Counter()
    for old,name in mapped.items():
        path=root/'memory'/name
        if not path.is_file() or path.is_symlink():
            stats['moved']+=1
            continue
        data=path.read_bytes()
        def rewrite(m):
            href=unquote(m[1])
            if ':' in href or href.startswith('/'):
                return m[0]
            target=mapped.get(os.path.normpath(os.path.join(os.path.dirname(old),href)))
            if (path.parent/href).is_file():
                stats['valid']+=1
                return m[0]
            if not target or not (root/'memory'/target).is_file():
                stats['unresolved']+=1
                return m[0]
            stats['rewritten']+=1
            rel=os.path.relpath(target,os.path.dirname(name))
            return ']('+quote(rel,safe='/.-_')
        content=data.decode()
        revised=re.sub(r'\]\(([^ )#\n]+)',rewrite,content)
        if revised!=content:
            if hashlib.sha256(data).hexdigest()!=paths[name]:
                stats['manual']+=1
            elif apply:
                jar=os.environ.get("IRIS_JAR",str(Path.home()/".local/bin/iris.jar"))
                subprocess.run(["java","-cp",jar,"clojure.main","-m","agent.workspace.local",str(root)],
                               input=json.dumps(dict(action="write",path=name,content=revised)),text=True,
                               stdout=subprocess.DEVNULL,check=True,timeout=60)
                stats['saved']+=1
    return dict(stats)


if __name__=='__main__':
    os.umask(0o077)
    cli=argparse.ArgumentParser(description=__doc__)
    cli.add_argument('workspace',type=Path)
    cli.add_argument('--apply',action='store_true')
    args=cli.parse_args()
    print(repair(args.workspace.resolve(),args.apply))
