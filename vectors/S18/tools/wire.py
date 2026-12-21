# Usage: wire.py <repo> [--hidden]. Sends heads/lookup/known/branchmap/listkeys over the ssh1 protocol to a server process and prints the replies.
import subprocess, sys, os
repo = sys.argv[1]; hidden = '--hidden' in sys.argv[2:]
nodes = dict(l.split() for l in open(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'nodes.txt')))
def cmd(name, **args):
    out = (name + '\n').encode()
    if name == 'known': out += b'* 0\n'
    for k, v in args.items():
        v = v.encode(); out += ('%s %d\n' % (k, len(v))).encode() + v
    return out
def run(label, name, **args):
    argv = ['/usr/bin/hg'] + (['--hidden'] if hidden else []) + ['-R', repo, 'serve', '--stdio']
    p = subprocess.run(argv, input=cmd(name, **args), capture_output=True, timeout=30)
    res = p.stdout.decode('latin1').replace('\n', '\\n')
    print('## %s | rc=%d | %s' % (label, p.returncode, res[:1500]))
    if p.stderr: print('   stderr: ' + p.stderr.decode('latin1').strip()[:300])
n = nodes
if hidden:
    run('W-hidden-flag-rejected', 'heads'); sys.exit()
run('W-heads', 'heads')
run('W-lookup-visible-tip32', 'lookup', key=n['32'])
run('W-lookup-hidden-node2', 'lookup', key=n['2'])
run('W-lookup-hidden-pfx', 'lookup', key=n['2'][:12])
run('W-lookup-number2', 'lookup', key='2')
run('W-lookup-secret18', 'lookup', key=n['18'])
run('W-known-visible-hidden-secret', 'known', nodes=' '.join([n['3'], n['2'], n['18'], n['0']]))
run('W-branchmap', 'branchmap')
run('W-listkeys-bookmarks', 'listkeys', namespace='bookmarks')
run('W-listkeys-phases', 'listkeys', namespace='phases')
run('W-listkeys-namespaces', 'listkeys', namespace='namespaces')
run('W-listkeys-obsolete', 'listkeys', namespace='obsolete')
