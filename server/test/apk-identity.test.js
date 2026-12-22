import test from 'node:test';
import assert from 'node:assert/strict';
import {verifyApkIdentity} from '../src/apk-identity.js';

const meta={versionName:'1.0.10',code:112};
const cfg={apkSignerSha256:'ab'.repeat(32),androidToolsDir:'/usr/bin'};
const signer='Verified using v2 scheme (APK Signature Scheme v2): true\nSigner #1 certificate SHA-256 digest: '+cfg.apkSignerSha256;
const manifest="package: name='com.ispmanager.app' versionCode='112' versionName='1.0.10' platformBuildVersionCode='35'";
const verify=(signed=signer,info=manifest,settings=cfg)=>verifyApkIdentity('sample.apk',meta,settings,
  async (_,tool)=>tool==='apksigner'?signed:info);
test('accepts matching release metadata and pinned signer',async()=>{await verify()});
test('missing signer configuration blocks publishing',async()=>{
  await assert.rejects(verify(signer,manifest,{}),{status:503});
});
test('rejects unexpected signer, extra signer and missing v2',async()=>{
  for(const signed of [signer.replaceAll('ab','cd'),signer+'\n'+signer.replace('ab','cd'),signer+'\nNumber of signers: 2',signer.replace('true','false')])
    await assert.rejects(verify(signed),{status:422});
});
test('rejects incorrect package, version, code, debug and unparseable manifest',async()=>{
  for(const info of [manifest.replace('ispmanager','other'),manifest.replace('112','110'),
    manifest.replace('1.0.10','1.0.1'),manifest+'\napplication-debuggable',''])
    await assert.rejects(verify(signer,info),{status:422});
});
