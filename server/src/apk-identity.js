import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { resolve, isAbsolute } from 'node:path';

const run = promisify(execFile);
export class ApkCheckError extends Error {
  constructor(message, status=422) { super(message); this.status=status; }
}

async function androidTool(dir, name, args) {
  try {
    const {stdout}=await run(resolve(dir,name),args,{
      timeout:30000,killSignal:'SIGKILL',maxBuffer:4*1024*1024,
      env:{PATH:'/usr/bin:/bin',LANG:'C.UTF-8',LC_ALL:'C.UTF-8'}
    });
    return stdout;
  } catch (err) {
    if (typeof err.code !== 'number' || err.killed || err.code===127)
      throw new ApkCheckError('APK verification tool unavailable: '+name,503);
    throw new ApkCheckError('APK rejected by '+name);
  }
}

export async function verifyApkIdentity(path, meta, cfg, tool=androidTool) {
  const pin=(cfg.apkSignerSha256||'').trim().replaceAll(':','').toLowerCase();
  const dir=cfg.androidToolsDir;
  if (!/^[a-f0-9]{64}$/.test(pin) || !dir || !isAbsolute(dir))
    throw new ApkCheckError('Configure APK_SIGNER_SHA256 and ANDROID_TOOLS_DIR before publishing',503);
  const file=resolve(path);
  const signed=await tool(dir,'apksigner',['verify','--verbose','--print-certs',file]);
  const fingerprints=[...signed.matchAll(/^(?:Signer #\d+|V\d+(?:\.\d+)? Signer:) certificate SHA-256 digest: *([a-f0-9]{64})\r?$/gmi)];
  if (!/^Verified using v2 scheme .*: true\r?$/m.test(signed) ||
      fingerprints.length===0 || fingerprints.some(m=>m[1].toLowerCase()!==pin) ||
      (signed.match(/^Number of signers:.*$/gm)||[]).length!==1 ||
      !/^Number of signers: 1[ \t]*\r?$/m.test(signed))
    throw new ApkCheckError('APK signing certificate or signature scheme mismatch');
  const manifest=await tool(dir,'aapt',['dump','badging',file]);
  const pkg=/^package: name='([^']+)' versionCode='([0-9]+)' versionName='([^']*)'(?: |\r?$)/m.exec(manifest);
  if (!pkg || pkg[1]!=='com.ispmanager.app') throw new ApkCheckError('Wrong Android application ID');
  if (Number(pkg[2])!==meta.code || pkg[3]!==meta.versionName)
    throw new ApkCheckError('Version name or code does not match AndroidManifest.xml');
  if (/^application-debuggable/m.test(manifest)) throw new ApkCheckError('Debug APK rejected');
}
