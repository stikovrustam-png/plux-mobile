#!/usr/bin/env python3
"""Список файлов игры. Запускать после любых изменений в папке cache/."""
import hashlib, json, os
os.chdir(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'cache'))
files = []
for root, _, names in os.walk('.'):
    for n in names:
        p = os.path.join(root, n)[2:]
        if p == 'manifest.json': continue
        data = open(p, 'rb').read()
        files.append({'path': p, 'size': len(data), 'md5': hashlib.md5(data).hexdigest()})
files.sort(key=lambda f: f['path'])
version = hashlib.md5(json.dumps(files).encode()).hexdigest()
base = 'https://raw.githubusercontent.com/stikovrustam-png/plux-mobile/main/cache/'
json.dump({'version': version, 'base': base, 'files': files}, open('manifest.json', 'w'), indent=1)
print(len(files), 'файлов,', round(sum(f['size'] for f in files) / 1048576, 2), 'МБ')
