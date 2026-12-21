#!/usr/bin/env python3
"""CI only. Run under unshare --net, with a private loopback transport."""
from concurrent.futures import ThreadPoolExecutor
import os
from pathlib import Path
import subprocess as sp
import time
import hub

if os.getuid() != 0 or os.stat('/proc/self/ns/net') == os.stat('/proc/1/ns/net'):
    raise SystemExit('Requires an isolated network namespace')
if sp.check_output(['ip','-o','link','show'],text=True).count('\n') != 1:
    raise SystemExit('Expected an empty namespace')

def run(*args, data=None):
    return sp.run(args, input=data, text=True, stdout=sp.PIPE, check=True, timeout=10).stdout.strip()

def key(interface):
    private = run('wg','genkey')
    run('wg','set',interface,'private-key','/dev/stdin',data=private+'\n')
    return run('wg','show',interface,'public-key')

def ping(ns, dst, expected=True):
    result = sp.run([*ns,'ping','-n','-c','1','-W','1',dst],stdout=sp.DEVNULL,timeout=5)
    if result.returncode != (0 if expected else 1):
        raise RuntimeError(f'Unexpected ping result {result.returncode} for {dst}, expected reachability={expected}')

run('ip','link','set','lo','up')
run('ip','link','add',hub.IF,'type','wireguard')
identity=key(hub.IF)
run('wg','set',hub.IF,'listen-port','51820')
run('ip','addr','add','10.99.0.1/16','dev',hub.IF)
run('ip','link','set',hub.IF,'up')
Path('/proc/sys/net/ipv4/ip_forward').write_text('1\n')
children=[]
rows=[]
nodes=[]
try:
    for i,(role,owner,addr) in enumerate([
        ('router',1,'10.99.0.2'),('router',2,'10.99.0.3'),
        ('phone',1,'10.99.200.2'),('phone',2,'10.99.200.3')]):
        proc=sp.Popen(['unshare','--net','sleep','120'])
        children.append(proc)
        pid=str(proc.pid)
        for _ in range(100):
            if os.stat('/proc/'+pid+'/ns/net') != os.stat('/proc/self/ns/net'):
                break
            time.sleep(.02)
        else:
            raise RuntimeError('namespace creation timed out')
        ns=['nsenter','-t',pid,'-n','--']
        nodes.append(ns)
        name='test'+str(i)
        # WireGuard UDP sockets stay in the original loopback-only namespace.
        run('ip','link','add',name,'type','wireguard')
        rows.append(dict(role=role,owner=owner,ip=addr,pub=key(name)))
        run('wg','set',name,'peer',identity,'allowed-ips','10.99.0.0/16','endpoint','127.0.0.1:51820')
        run('ip','link','set',name,'netns',pid)
        run(*ns,'ip','addr','add',addr+'/16','dev',name)
        run(*ns,'ip','link','set',name,'up')
    def check():
        for node in nodes:
            ping(node,'10.99.0.1')
        for i in range(2):
            ping(nodes[i+2],rows[i]['ip'])
            ping(nodes[i+2],rows[1-i]['ip'],False)
    hub.apply(rows)
    check()
    print('Two isolated account paths verified',flush=True)
    # Simulate a router getting a new UDP mapping on WAN recovery.
    # The other customer's tunnel must remain usable throughout.
    def endpoint():
        return dict(line.split('\t',1) for line in
                    run('wg','show',hub.IF,'endpoints').splitlines())[rows[0]['pub']]
    old=endpoint()
    # Use an available port different from all active peers in this isolated namespace.
    used={int(run(*ns,'wg','show','test'+str(i),'listen-port')) for i,ns in enumerate(nodes)}
    port=next(n for n in range(29000,29010) if n not in used)
    run(*nodes[0],'wg','set','test0','listen-port',str(port))
    ping(nodes[3],rows[1]['ip'])
    ping(nodes[0],'10.99.0.1')
    hub.apply(rows)
    if endpoint()==old or not endpoint().endswith(':'+str(port)):
        raise RuntimeError('Hub failed to retain the new router endpoint')
    check()
    print('Router UDP endpoint change and account isolation verified',flush=True)
    hub.apply([])
    if hub.live():
        raise RuntimeError('stale peers after controller timeout cleanup')
    ping(nodes[2],rows[0]['ip'],False)
    hub.previous=hub.last_filter=None
    hub.apply(rows)
    # Clients still hold their old sessions. Keep sending traffic without
    # restarting interfaces or touching their keys while they renegotiate.
    started=time.monotonic()
    def recover(node):
        while time.monotonic()-started < 45:
            reply=sp.run([*node,'ping','-n','-c','1','-W','1','10.99.0.1'],
                         stdout=sp.DEVNULL,timeout=5)
            if reply.returncode == 0:
                return round(time.monotonic()-started,2)
            if reply.returncode != 1:
                raise RuntimeError('ping execution failed')
        raise RuntimeError('client did not reconnect within 45 seconds')
    with ThreadPoolExecutor(max_workers=4) as pool:
        print('Seconds to first reply:', list(pool.map(recover,nodes)),flush=True)
    check()
    print('Reconnected after removal of all hub peers',flush=True)
finally:
    for proc in children:
        proc.terminate()
        proc.wait(timeout=5)
