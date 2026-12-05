#!/usr/bin/env python3
"""Fabrique une vue 3D AUTONOME (un seul fichier HTML, hors ligne, sans Java) contenant
Three.js et les replays de results/replays/*.json.
Usage : python3 scripts/build_standalone.py  ->  docs/SolarClean-3D-replay.html"""
import base64, glob, json, os, re
ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
WEB = os.path.join(ROOT, 'src', 'main', 'resources', 'web')
read = lambda *p: open(os.path.join(*p), encoding='utf-8').read()
b64 = lambda s: 'data:text/javascript;base64,' + base64.b64encode(s.encode('utf-8')).decode()

html = read(WEB, 'index.html')
importmap = {"imports": {"three": b64(read(WEB, 'lib', 'three.module.min.js')),
                         "three/addons/OrbitControls.js": b64(read(WEB, 'lib', 'OrbitControls.js'))}}
html = re.sub(r'<script type="importmap">.*?</script>',
              lambda m: '<script type="importmap">' + json.dumps(importmap) + '</script>', html, flags=re.S)
html = html.replace('<link rel="stylesheet" href="./style.css">', lambda_css := '<style>' + read(WEB, 'style.css') + '</style>')
replays = {}
for f in sorted(glob.glob(os.path.join(ROOT, 'results', 'replays', 'replay_*.json'))):
    key = os.path.basename(f)[7:-5]
    replays[key] = json.load(open(f, encoding='utf-8'))
data = '<script>window.DEFAULT_REPLAY="CSP";window.REPLAYS=' + json.dumps(replays, separators=(',', ':')).replace('</', '<\\/') + ';</script>'
html = html.replace('<script type="module" src="./app.js"></script>', data + '<script type="module">' + read(WEB, 'app.js') + '</script>')
out = os.path.join(ROOT, 'docs', 'SolarClean-3D-replay.html')
os.makedirs(os.path.dirname(out), exist_ok=True)
open(out, 'w', encoding='utf-8').write(html)
print(out, round(os.path.getsize(out) / 1e6, 1), 'Mo,', len(replays), 'replays')
