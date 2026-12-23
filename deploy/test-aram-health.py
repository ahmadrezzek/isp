from pathlib import Path
import runpy
import tempfile
import time
import os
from types import SimpleNamespace
from unittest.mock import patch
h=runpy.run_path(str(Path(__file__).with_name('aram-health.py')))
g=h['tick'].__globals__
with tempfile.TemporaryDirectory(dir='.') as tmp:
    base=Path(tmp).resolve()
    g['STATE']=base
    bad=[]
    alerts=[]
    g['check']=lambda:bad
    g['notify']=lambda msg:alerts.append(msg) or True
    for result in [['RAM'],[],['API_DB'],['API_DB'],['API_DB'],['API_DB'],[],[]]:
        bad=result
        h['tick']()
    assert alerts==['ALERT: API_DB','RECOVERED: API_DB']
    f=base/'backup'
    f.write_bytes(b'backup')
    now=time.time()
    assert h['fresh'](base,'backup',now)
    assert not h['fresh'](base,'backup',now+28*3600)
    f.unlink()
    f.symlink_to(base/'status.json')
    assert not h['fresh'](base,'backup',now)
    def fake(*args):
        if 'curl' in args[0]:
            return '{"status":"ok","database":"ok"}\n200'
        if 'systemctl' in args[0]:
            return 'active' if args[1]=='is-active' else 'success'
        return '[{"flags":["UP"],"addr_info":[{"local":"10.99.0.1","prefixlen":16}]}]'
    with patch.dict(g,output=fake,owner=lambda:SimpleNamespace(pw_dir=str(base)),
                    memory=lambda:True,disk=lambda path:True,fresh=lambda *a:True):
        assert h['check']()==[]
        with patch.dict(g,disk=lambda path:path!='/opt/isp/backups'):
            assert h['check']()==['BACKUP_DISK']
        with patch.dict(g,disk=lambda path:path!='/opt/isp/data'):
            assert h['check']()==['DATA_DISK']
        g['output']=lambda *a:'{"status":"ok","database":"error"}\n200'
        assert not h['probe'](True)
        g['output']=lambda *a: (_ for _ in ()).throw(OSError())
        assert len(h['check']())==11
print('PASS')
