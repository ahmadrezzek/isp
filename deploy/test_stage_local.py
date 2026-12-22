import migration as m
import tempfile, os, sqlite3, subprocess
from pathlib import Path
os.umask(0o077)
with tempfile.TemporaryDirectory(dir='.') as d:
    root = Path(d).resolve()
    base = root/'fixture'
    for name in m.DIRS:
        (base/name).mkdir(parents=True)
    for name in m.FILES:
        p = base/name
        p.parent.mkdir(exist_ok=True,parents=True)
        p.write_text('sample')
    (base/'opt/isp/server/src').mkdir()
    for f in ('index.js','backup.js'):
        (base/'opt/isp/server/src'/f).write_text('fixture')
    # Cover both the original cloud-init server and NetworkManager Desktop.
    desktop = os.getenv("ARAM_DESKTOP_FIXTURE") == "1"
    netplan = base/'etc/netplan'/('90-NM-test.yaml' if desktop else '50-cloud-init.yaml')
    netplan.write_text('network: {version: 2}')
    if desktop:
        for name in m.DESKTOP+[m.UNITS+'caddy.service.d/90-aram-recovery.conf','etc/aram-local/backup.cred']:
            path=base/name
            path.parent.mkdir(exist_ok=True,parents=True)
            path.write_text("sample")
    import runpy
    engine = runpy.run_path(str(Path(__file__).with_name('local-backup.py')))['engine']
    generator = engine(Path(__file__).with_name('migration.py')) if desktop else m
    db = sqlite3.connect(base/m.DB)
    db.execute('pragma journal_mode=wal')
    for i in range(53):
        db.execute(f'create table t{i}(id)')
    db.execute("insert into t0 values (123)")
    db.commit()
    arc = root/'test.gpg'
    pw = 'test password for dummy data'
    target = root/'preview'
    generator.run('backup',arc,pw,base=base)
    m.run('verify',arc,pw)
    m.run('restore',arc,pw,target)
    if desktop:
        for name in m.DESKTOP+[m.UNITS+'caddy.service.d/90-aram-recovery.conf']:
            assert (target/name).read_text()=="sample"
        assert not (target/'etc/aram-local/backup.cred').exists()
    assert (target/netplan.relative_to(base)).read_bytes()==netplan.read_bytes()
    stage = runpy.run_path(str(Path(__file__).with_name('stage-migration.py')))['stage']
    accounts = dict.fromkeys(('root','isp','caddy'), (os.getuid(),os.getgid()))
    stage(target,accounts)
    ready = root/'preview-ready'
    assert (ready/'usr/local/lib/aram-wg/stop.sh').stat().st_mode & 0o777 == 0o700
    assert not (ready/'etc/netplan').exists()
    assert (ready/'opt/isp/data/server.db').stat().st_mode & 0o777 == 0o600
    try: stage(target,accounts)
    except FileExistsError: pass
    else: raise AssertionError('overwrite')
    assert sqlite3.connect(target/m.DB).execute('select * from t0').fetchall()==[(123,)]
    for args,error in [(('restore',arc,pw,target),FileExistsError),(('backup',arc,pw),FileExistsError),(('verify',arc,'wrong'),subprocess.CalledProcessError)]:
        try: m.run(*args)
        except error: pass
        else: raise AssertionError(args[0])
    arc.write_bytes(arc.read_bytes()[:-12])
    try: m.run('verify',arc,pw)
    except subprocess.CalledProcessError: pass
    else: raise AssertionError('truncated')
    (base/m.FILES[1]).unlink()
    try: m.run('backup',root/'new.gpg',pw,base=base)
    except FileNotFoundError: pass
    else: raise AssertionError('missing Firebase')
    db.close()
    print('PASS')
