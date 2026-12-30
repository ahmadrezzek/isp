// Content-addressed APK storage. Validate the opened inode, not a second lookup
// of the pathname. A cache entry is tied to file identity and nanosecond stamps.
import {constants} from 'node:fs';
import {open} from 'node:fs/promises';
import {createHash} from 'node:crypto';
import {join} from 'node:path';

export class ApkStorageError extends Error {}
const stamp=s=>[s.dev,s.ino,s.size,s.mtimeNs,s.ctimeNs].join(':');

export async function openVerifiedApk(dir,row,cache=null){
  if(!/^[a-f0-9]{64}$/.test(row?.sha256??'')||!Number.isSafeInteger(row.size)||row.size<=0)
    throw new ApkStorageError('Invalid APK index metadata');
  let file;
  try{
    file=await open(join(dir,row.sha256+'.apk'),constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
    const first=await file.stat({bigint:true});
    if(!first.isFile()||first.size!==BigInt(row.size))throw new ApkStorageError('APK size or file type mismatch');
    const key=stamp(first);
    const verify=async()=>{
      const hash=createHash('sha256');
      for await(const chunk of file.createReadStream({start:0,autoClose:false}))hash.update(chunk);
      if(hash.digest('hex')!==row.sha256||stamp(await file.stat({bigint:true}))!==key)
        throw new ApkStorageError('APK checksum mismatch');
    };
    if(cache){
      let entry=cache.get(row.sha256);
      if(!entry||entry.key!==key){
        entry={key,verified:verify()};
        cache.set(row.sha256,entry);
        while(cache.size>8)cache.delete(cache.keys().next().value);
      }
      try{await entry.verified;}
      catch(e){if(cache.get(row.sha256)===entry)cache.delete(row.sha256);throw e;}
    }else await verify();
    if(stamp(await file.stat({bigint:true}))!==key)throw new ApkStorageError('APK changed during verification');
    return file;
  }catch(e){
    if(file)await file.close().catch(()=>{});
    if(e instanceof ApkStorageError)throw e;
    throw new ApkStorageError('APK unavailable');
  }
}
