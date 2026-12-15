"""Unprivileged end-to-end IPC test with simulated kernel devices."""
from pathlib import Path
import multiprocessing
import subprocess
import tempfile
import time
import unittest
import hub

def simulate(path):
    hub.SOCK=path
    state={}
    def command(*args,**kw):
        if args[0]==hub.WG:
            if args[1]=='show':
                return 'server' if args[-1]=='public-key' else '\n'.join(k+'\t'+v for k,v in state.items())
            if args[-1]=='remove':
                state.pop(args[4])
            else:
                state[args[4]]=args[-1]
        elif args[0].endswith('-restore'):
            Path(path+'.rules').write_text(kw['data'])
        return ''
    hub.run=command
    hub.main()

class SocketTest(unittest.TestCase):
    def test_sync(self):
        with tempfile.TemporaryDirectory() as d:
            path=d+'/control'
            proc=multiprocessing.Process(target=simulate,args=(path,))
            proc.start()
            try:
                for _ in range(100):
                    if Path(path).exists(): break
                    time.sleep(.02)
                src=Path('../server/src/ubuntu.js').read_text().replace('/run/aram-wg/control',path)
                js=src+"""
                const key=n=>Buffer.alloc(32,n).toString('base64');
                await send([{role:'router',owner:1,ip:'10.99.0.2',pub:key(1)},
                            {role:'phone',owner:1,ip:'10.99.200.2',pub:key(2)}]);
                """
                subprocess.run(['node','--input-type=module','-e',js],check=True,timeout=6)
                self.assertIn('-s 10.99.200.2 -d 10.99.0.2 -j ACCEPT',Path(path+'.rules').read_text())
                subprocess.run(['node','--input-type=module','-e',src+'\nawait send([]);'],check=True,timeout=6)
                self.assertNotIn('10.99.200.2',Path(path+'.rules').read_text())
            finally:
                proc.terminate()
                proc.join()
if __name__=='__main__': unittest.main()
