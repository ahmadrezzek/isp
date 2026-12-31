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
    tutorial = Path('opt/isp/data/videos/test.mp4')
    (base/tutorial).parent.mkdir()
    (base/tutorial).write_bytes(b'tutorial')
    db = sqlite3.connect(base/m.DB)
    db.execute('pragma journal_mode=wal')
    for i in range(53):
        db.execute(f'create table t{i}(id)')
    db.execute("insert into t0 values (123)")
    db.commit()
    arc = root/'test.gpg'
    pw = 'test password for dummy data'
    target = root/'preview'
    m.run('backup',arc,pw,base=base)
    m.run('verify',arc,pw)
    m.run('restore',arc,pw,target)
    assert (target/tutorial).read_bytes()==b'tutorial'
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
