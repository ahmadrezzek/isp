import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:https';
import { X509Certificate } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { RouterOsAdapter } from '../src/wg.js';

test('RouterOS TLS pin is enforced before sending HTTP credentials, even for self-signed certificates', async t=>{
  const dir=mkdtempSync(join(tmpdir(),'wg-tls-'));
  t.after(()=>rmSync(dir,{recursive:true,force:true}));
  execFileSync('openssl',['req','-x509','-newkey','rsa:2048','-nodes','-days','1','-subj','/CN=private-test','-keyout',join(dir,'key.pem'),'-out',join(dir,'cert.pem')],{stdio:'ignore'});
  const cert=readFileSync(join(dir,'cert.pem')), key=readFileSync(join(dir,'key.pem'));
  const pin=new X509Certificate(cert).fingerprint256;
  let mode='ok'; const requests=[];
  const server=createServer({cert,key},(req,res)=>{
    requests.push(req.headers.authorization);
    if(mode==='invalid'){res.end('not JSON');return;}
    if(mode==='large') {res.end(Buffer.alloc(17*1024*1024,65));return;}
    res.end('[]');
  });
  await new Promise(resolve=>server.listen(0,'127.0.0.1',resolve));
  t.after(()=>new Promise(resolve=>server.close(resolve)));
  const cfg={wgRouterosUrl:`https://127.0.0.1:${server.address().port}`,wgRouterosUser:'test',wgRouterosPassword:'fake-password',wgRouterosFingerprint:pin};
  const query=adapter=>adapter.removePeer({publicKey:'fake-public-key'});
  await assert.rejects(query(new RouterOsAdapter({...cfg,wgRouterosFingerprint:'00'.repeat(32)})),/fingerprint mismatch/);
  assert.equal(requests.length,0,'invalid pin must never receive HTTP authorization');
  await assert.rejects(query(new RouterOsAdapter({...cfg,wgRouterosFingerprint:''})),/self-signed|certificate/i);
  assert.equal(requests.length,0,'without a pin the self-signed certificate is not trusted');
  const good=new RouterOsAdapter(cfg);
  await query(good);
  assert.deepEqual(requests,[`Basic ${Buffer.from('test:fake-password').toString('base64')}`]);
  mode='invalid';await assert.rejects(query(good),/invalid JSON/);
  mode='large';await assert.rejects(query(good),/too large/);
});

test('cleartext hub REST and malformed pins are refused by default',()=>{
  const cfg={wgRouterosUrl:'http://127.0.0.1:8080',wgRouterosFingerprint:''};
  assert.throws(()=>new RouterOsAdapter(cfg),/explicit permission/);
  assert.throws(()=>new RouterOsAdapter({...cfg,wgRouterosUrl:'http://8.8.8.8',wgRouterosAllowHttp:true}),/private IPv4/);
  assert.doesNotThrow(()=>new RouterOsAdapter({...cfg,wgRouterosAllowHttp:true}));
  assert.throws(()=>new RouterOsAdapter({...cfg,wgRouterosUrl:'https://127.0.0.1',wgRouterosFingerprint:'not-a-pin'}),/Invalid.*fingerprint/);
});
