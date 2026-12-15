"""Dedicated wg-isp only. No commands, network prefixes or port numbers supplied by callers."""
import base64
import ipaddress
import json
import os
import socket
import subprocess
import time
from pathlib import Path

WG='/usr/bin/wg'
IF='wg-isp'
SOCK='/run/aram-wg/control'
NET=ipaddress.ip_network('10.99.0.0/16')
PHONES=ipaddress.ip_network('10.99.200.0/24')

def run(*args, data=None):
    return subprocess.run(args,input=data,text=True,stdout=subprocess.PIPE,
                          check=True,timeout=6).stdout.strip()

def validate(rows, hub):
    if not isinstance(rows,list) or len(rows)>4096:
        raise ValueError('invalid list')
    ips=set()
    peers={}
    for r in rows:
        key=r['pub']
        raw=base64.b64decode(key,validate=True)
        ip=ipaddress.IPv4Address(r['ip'])
        if (str(ip)!=r['ip'] or ip not in NET or int(ip)-int(NET.network_address) not in range(2,65535)
            or r['role'] not in ('router','phone') or (ip in PHONES)!=(r['role']=='phone')
            or type(r['owner']) is not int or r['owner']<1 or len(raw)!=32 or not any(raw)
            or key!=base64.b64encode(raw).decode() or key==hub or key in peers or ip in ips):
            raise ValueError('invalid or duplicate peer')
        ips.add(ip)
        peers[key]=str(ip)+'/32'
    return peers

def rules(rows):
    routers={}
    for r in rows:
        if r['role']=='router':
            routers.setdefault(r['owner'],[]).append(r['ip'])
    f=['-A ARAM_FWD -m conntrack --ctstate INVALID -j DROP']
    i=['-A ARAM_IN -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT',
       '-A ARAM_IN -d 10.99.0.1 -p icmp --icmp-type echo-request -j ACCEPT']
    for r in rows:
        ip=r['ip']
        if r['role']=='router':
            i.append(f'-A ARAM_IN -s {ip} -d 10.99.0.1 -p tcp --dport 8080 -j ACCEPT')
        else:
            for dst in routers.get(r['owner'],[]):
                f.append(f'-A ARAM_FWD -o wg-isp -s {ip} -d {dst} -j ACCEPT')
                f.append(f'-A ARAM_FWD -o wg-isp -s {dst} -d {ip} -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT')
    return f+['-A ARAM_FWD -j DROP']+i+['-A ARAM_IN -j DROP']

last_filter=None

def firewall(rows):
    global last_filter
    state=run('/usr/sbin/iptables','-w','3','-S').splitlines()
    # Detect UFW reloads and manual edits without rewriting chains every five seconds.
    relevant=[line for line in state if 'ARAM_' in line or line.startswith(('-A INPUT ','-A FORWARD '))]
    if last_filter==(rows,relevant):
        return
    tx=['*filter']
    for base,chain in [('INPUT','ARAM_IN'),('FORWARD','ARAM_FWD')]:
        if '-N '+chain not in state:
            tx.append('-N '+chain)
        tx.append('-F '+chain)
        jump=f'{base} -i wg-isp -j {chain}'
        tx+=['-D '+jump]*state.count('-A '+jump)
        tx.append('-I '+base+' 1 -i wg-isp -j '+chain)
    run('/usr/sbin/iptables-restore','-w','3','--noflush',data='\n'.join(tx+rules(rows)+['COMMIT','']))

    state=run('/usr/sbin/iptables','-w','3','-S').splitlines()
    last_filter=(rows,[line for line in state if 'ARAM_' in line or line.startswith(('-A INPUT ','-A FORWARD '))])

def live():
    return dict(line.split('\t',1) for line in run(WG,'show',IF,'allowed-ips').splitlines())

previous=None
def apply(rows):
    global previous
    own=run(WG,'show',IF,'public-key')
    if own in ('','(none)'):
        raise ValueError('missing hub identity')
    wanted=validate(rows,own)
    current=live()
    if previous!=rows or current!=wanted:
        # Deny forwarding before address reassignment. Never reload private key or reset unchanged endpoints.
        firewall([])
        previous=None
        for key,ip in current.items():
            if wanted.get(key)!=ip:
                run(WG,'set',IF,'peer',key,'remove')
        for key,ip in wanted.items():
            if current.get(key)!=ip:
                run(WG,'set',IF,'peer',key,'allowed-ips',ip)
        if live()!=wanted:
            raise RuntimeError('peer verification failed')
    firewall(rows)
    previous=rows

def main():
    os.umask(0o007)
    Path(SOCK).unlink(missing_ok=True)
    with socket.socket(socket.AF_UNIX) as server:
        server.bind(SOCK)
        server.listen(16)
        server.settimeout(2)
        deadline=time.monotonic()+25
        while True:
            if time.monotonic()>deadline:
                apply([])
                deadline=time.monotonic()+25
            try:
                conn,_=server.accept()
            except socket.timeout:
                continue
            with conn:
                conn.settimeout(3)
                try:
                    with conn.makefile('rb') as stream:
                        line=stream.readline(1048576)
                    if not line.endswith(b'\n'):
                        raise ValueError('short request')
                    apply(json.loads(line))
                    deadline=time.monotonic()+25
                    conn.sendall(b'ok\n')
                except Exception as exc:
                    print('sync rejected:',type(exc).__name__,flush=True)
                    try:
                        conn.sendall(b'error\n')
                    except OSError:
                        pass

if __name__=='__main__':
    main()
