"""Recorder invoked by the shell hooks. Arguments: <work folder> <hg used for observation>."""
import json, os, subprocess, sys

work, hg = sys.argv[1], sys.argv[2]
name = os.environ.get('HG_HOOKNAME', '?')
cwd = os.getcwd()
rec = {'hook': name, 'env': {k: v for k, v in os.environ.items() if k.startswith('HG_')},
       'plain': os.environ.get('HGPLAIN'), 'cwd': cwd,
       'locks': [n for n, p in (('wlock', '.hg/wlock'), ('store', '.hg/store/lock')) if os.path.lexists(p)]}
repo = os.environ.get('S03_REPO', cwd)
p = subprocess.run([hg, '-R', repo, 'log', '--hidden', '-r', 'all()', '-T', '{rev}:{phase}:{bookmarks};'],
                   capture_output=True,
                   env=dict({k: v for k, v in os.environ.items() if k not in ('PYTHONPATH', 'HGMODULEPOLICY')}, HGRCPATH='', HGPLAIN='1'))
rec['view'] = p.stdout.decode()
with open(os.path.join(work, 'hooks.log'), 'a') as f:
    f.write(json.dumps(rec) + '\n')
sys.stdout.write('out:%s\n' % name)
sys.stdout.flush()
sys.stderr.write('err:%s\n' % name)
sys.stderr.flush()
status = 0
try:
    for line in open(os.path.join(work, 'fail')):
        n, s = line.split()
        if n == name:
            status = int(s)
except FileNotFoundError:
    pass
if status < 0:
    os.kill(os.getpid(), -status)
sys.exit(status)
